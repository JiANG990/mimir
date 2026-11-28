package io.github.jiang990.heimdall.mcp

import android.os.SystemClock
import io.github.jiang990.heimdall.log.LogBus
import io.github.jiang990.heimdall.log.LogEntry
import io.github.jiang990.heimdall.log.LogLevel
import io.github.jiang990.heimdall.security.IpWhitelist
import io.github.jiang990.heimdall.security.RateLimiter
import io.github.jiang990.heimdall.security.TokenStore
import io.github.jiang990.heimdall.state.GatewayState
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.ServerSocket

/**
 * Streamable HTTP 传输层（design.md §3）与三层安全中间件（design.md §4）。
 *
 * 请求处理顺序（缺一不可）：
 * 1. 白名单：取 TCP peer address，**绝不读 X-Forwarded-For**；未命中 403 且无响应体；
 * 2. 冷却：连续 5 次 401 的 IP 冷却 10 分钟，期间 403；
 * 3. 限速：每 IP 60 req/min，超出 429；
 * 4. 令牌：Bearer 常量时间比较，失败 401 并累计失败次数。
 *
 * v1 不实现 SSE，工具都是 30s 内的短任务，统一 `Content-Type: application/json`。
 */
class HttpGatewayServer(
    private val host: String,
    private val port: Int,
    private val tokenStore: TokenStore,
    private val whitelistProvider: () -> IpWhitelist,
    private val sessions: SessionStore,
    private val mcp: McpServer,
    private val rateLimiter: RateLimiter = RateLimiter(),
) {

    @Volatile
    private var engine: EmbeddedServer<*, *>? = null

    fun start() {
        // 先停旧 engine：Ktor engine 不可复用，残留的旧 socket 会让新监听「看着成功其实连不上」
        stop()

        // 1) 显式解析监听地址，交给 Ktor 的是 IPv4 字面量（避免 localhost 被解析成 ::1）
        val bindHost = resolveBindHost()

        // 2) 用纯 IPv4 socket 预检端口，确认 8848 没有被别的进程占用
        preflightBind(bindHost)

        val server = embeddedServer(CIO, host = bindHost, port = port) {
            routing {
                // 只做连通性探针，仍受白名单保护（LAN 模式下也便于确认网段是否放行）
                get("/health") { call.handleHealth() }
                post("/mcp") { call.handleMcp() }
            }
        }
        server.start(wait = false)
        engine = server
        GatewayState.httpSelfCheck.value = null

        // 3) Ktor 的 bind 发生在引擎协程里，start() 会立即返回；bind 失败只会抛在别的协程里被吞掉，
        //    所以这里必须自己核对内核监听表，确认 8848 真的 LISTEN 了，否则不能显示绿。
        when (awaitListenerReady(port)) {
            ProbeState.READY -> {
                LogBus.info("HTTP 服务已监听 $bindHost:$port（${familyOf(bindHost)}，已核对内核监听表）")
                runSelfCheck(server, bindHost)
            }

            ProbeState.NOT_FOUND -> failStart(
                server,
                "【绑定失败】内核监听表找不到 $port（尝试绑定 $bindHost:$port）",
            )

            ProbeState.UNREADABLE -> {
                // 读不到表不能当成功：退化为自检判定，但状态里要写明是权限限制
                GatewayState.httpBindInfo.value = "无法读取内核监听表（权限限制），改用自检判定"
                LogBus.warn("无法读取 /proc/net/tcp{,6}（权限限制），改用自检判定 $bindHost:$port")
                runSelfCheck(server, bindHost)
            }
        }
    }

    /** 绑定失败：红色 + 日志，并抛出，让 GatewayService 不要把状态置成「运行中」。 */
    private fun failStart(server: EmbeddedServer<*, *>, message: String) {
        GatewayState.httpSelfCheck.value = message
        GatewayState.httpBindInfo.value = message
        LogBus.error(message)
        engine = null
        runCatching { server.stop(100, 300) }
        throw IllegalStateException(message)
    }

    fun stop() {
        val current = engine ?: return
        // 先置空 engine：正在跑的自检会据此停止，不会把结果写回新启动的实例
        engine = null
        GatewayState.httpSelfCheck.value = null
        runCatching { current.stop(500, 1_500) }
        LogBus.info("HTTP 服务已停止")
    }

    /** 解析监听地址；loopback 必须是 IPv4 字面量（真机上的 v4-mapped 监听曾导致连接超时）。 */
    private fun resolveBindHost(): String {
        val resolved = try {
            InetAddress.getByName(host)
        } catch (t: Throwable) {
            val message = "无法解析监听地址 $host：${t.message ?: t.javaClass.simpleName}"
            GatewayState.httpSelfCheck.value = message
            LogBus.error(message)
            throw IllegalStateException(message, t)
        }
        val literal = resolved.hostAddress ?: host
        if (resolved is Inet6Address) {
            LogBus.warn("监听地址 $host 解析为 IPv6（$literal）；回环应使用 IPv4 字面量")
        }
        return literal
    }

    /**
     * 端口占用/权限预检：用 IPv4 地址显式绑定一次再释放，确认 8848 没被别的进程占着。
     *
     * 说明：Android SDK 没有 NIO.2 的 `ServerSocketChannel.open(ProtocolFamily)` 与
     * `StandardSocketOptions`，无法在这里强制 AF_INET；Ktor 也只用字符串 host 建 socket。
     * 所以这里只能做到「按 IPv4 地址预检 + 启动后自检」，socket 族由系统 NIO 决定。
     */
    private fun preflightBind(bindHost: String) {
        try {
            val address = InetAddress.getByName(bindHost)
            ServerSocket(port, 8, address).use { /* 只验证能否绑定，立即释放 */ }
        } catch (t: Throwable) {
            val message = "【绑定失败】端口 $port 预检失败（可能被其它进程占用或无权限）：" +
                "${t.message ?: t.javaClass.simpleName}"
            GatewayState.httpSelfCheck.value = message
            LogBus.error(message)
            throw IllegalStateException(message, t)
        }
    }

    private fun familyOf(bindHost: String): String =
        if (bindHost.contains(':')) "IPv6" else "IPv4"

    private enum class ProbeState { READY, NOT_FOUND, UNREADABLE }

    /**
     * 轮询内核监听表确认端口真的 LISTEN（最多 5 次、间隔 200ms）。
     * 监听表读不到（SELinux）返回 [ProbeState.UNREADABLE]，与「没绑上」严格区分。
     */
    private fun awaitListenerReady(port: Int): ProbeState {
        val portHex = String.format("%04X", port)
        var anyReadable = false
        repeat(5) { attempt ->
            var foundDesc: String? = null
            for (path in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
                val lines = runCatching { java.io.File(path).readLines() }.getOrNull() ?: continue
                anyReadable = true
                val hit = lines.drop(1).firstOrNull { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    parts.size > 3 && parts[1].endsWith(":$portHex") && parts[3] == "0A"
                } ?: continue
                val local = hit.trim().split(Regex("\\s+"))[1]
                foundDesc = (foundDesc?.plus(", ") ?: "") + "$path=$local"
            }
            if (foundDesc != null) {
                GatewayState.httpBindInfo.value = foundDesc
                LogBus.info("HTTP 实际监听：$foundDesc")
                return ProbeState.READY
            }
            if (attempt < 4) Thread.sleep(200)
        }
        return if (anyReadable) ProbeState.NOT_FOUND else ProbeState.UNREADABLE
    }

    /** 启动后自检：本进程连一次实际监听的 host:port/health，失败则红字提示而不是静默成功。 */
    private fun runSelfCheck(server: EmbeddedServer<*, *>, bindHost: String) {
        // 通配地址不能直接连，回环自检用 127.0.0.1；日志里写的仍是实际配置的 host
        val connectHost = if (bindHost == "0.0.0.0" || bindHost == "::") "127.0.0.1" else bindHost
        Thread({
            val deadline = SystemClock.elapsedRealtime() + 8_000
            var lastError = "尚未建立连接"
            var lastStage = "自检连接失败"
            while (SystemClock.elapsedRealtime() < deadline) {
                if (engine !== server) return@Thread // 已被停止或替换
                val result = runCatching { selfCheckOnce(connectHost) }
                val status = result.getOrNull()
                if (status != null) {
                    when {
                        status == 200 -> {
                            GatewayState.httpSelfCheck.value = null
                            LogBus.info("HTTP 自检通过：本进程已连通 $bindHost:$port/health")
                            return@Thread
                        }

                        status == 403 -> {
                            // 回环白名单被用户关掉时也返回 403，链路本身是通的
                            GatewayState.httpSelfCheck.value = null
                            LogBus.warn("HTTP 自检返回 403：回环未放行，链路可达但不允许访问")
                            return@Thread
                        }

                        else -> {
                            lastStage = "自检 HTTP 异常"
                            lastError = "HTTP $status"
                        }
                    }
                } else {
                    lastStage = "自检连接失败"
                    lastError = result.exceptionOrNull()?.let { t ->
                        t.message ?: t.javaClass.simpleName
                    } ?: "未知错误"
                }
                Thread.sleep(250)
            }
            val message = "【$lastStage】监听已建立但自连接 $connectHost:$port/health 失败：$lastError；" +
                "请检查系统防火墙 / 应用后台限制"
            GatewayState.httpSelfCheck.value = message
            LogBus.error(message)
        }, "heimdall-http-selfcheck").apply { isDaemon = true }.start()
    }

    /** 返回 /health 的 HTTP 状态码；连不上直接抛异常。 */
    private fun selfCheckOnce(connectHost: String): Int {
        val token = tokenStore.current()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName(connectHost), port), 1_500)
            socket.soTimeout = 1_500
            val request = buildString {
                append("GET /health HTTP/1.1\r\n")
                append("Host: $connectHost:$port\r\n")
                if (!token.isNullOrEmpty()) append("Authorization: Bearer $token\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(request.toByteArray())
                flush()
            }
            val statusLine = socket.getInputStream().bufferedReader().readLine() ?: return -1
            return statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        }
    }

    private suspend fun ApplicationCall.handleHealth() {
        val ip = peerIp()
        if (!whitelistProvider().allows(ip)) {
            respond(HttpStatusCode.Forbidden)
            return
        }
        respondText(
            """{"ok":true,"sessions":${sessions.count()}}""",
            ContentType.Application.Json,
        )
    }

    private suspend fun ApplicationCall.handleMcp() {
        val ip = peerIp()
        val now = SystemClock.elapsedRealtime()

        if (!whitelistProvider().allows(ip)) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "来源不在白名单内，返回 403（无 body）",
                )
            )
            respond(HttpStatusCode.Forbidden)
            return
        }

        val cooldownMs = rateLimiter.cooldownRemainingMs(ip, now)
        if (cooldownMs > 0) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.ERROR,
                    sourceIp = ip,
                    summary = "IP 处于失败冷却中，剩余 ${cooldownMs / 1000}s，返回 403",
                    isError = true,
                )
            )
            respond(HttpStatusCode.Forbidden)
            return
        }

        if (!rateLimiter.tryAcquire(ip, now)) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "触发限速（60 req/min），返回 429",
                )
            )
            respond(HttpStatusCode.TooManyRequests)
            return
        }

        val provided = request.bearerToken()
        if (!TokenStore.constantTimeEquals(tokenStore.current(), provided)) {
            val cooldown = rateLimiter.recordAuthFailure(ip, now)
            LogBus.add(
                LogEntry(
                    level = LogLevel.ERROR,
                    sourceIp = ip,
                    summary = if (cooldown > 0) {
                        "连续 5 次令牌错误：该 IP 冷却 10 分钟"
                    } else {
                        "令牌缺失或错误，返回 401"
                    },
                    isError = true,
                )
            )
            response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
            respond(HttpStatusCode.Unauthorized)
            return
        }
        rateLimiter.clearFailures(ip)

        val body = try {
            receiveText()
        } catch (t: Throwable) {
            respondText(
                errorResponse(null, RpcErrorCode.PARSE_ERROR, "无法读取请求体").toString(),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }

        val sessionId = request.headers[JsonRpc.SESSION_HEADER]
        val result = try {
            mcp.handle(body, sessionId, ip)
        } catch (t: Throwable) {
            LogBus.error("MCP 处理异常：${t.message ?: t.javaClass.simpleName}", sourceIp = ip)
            respond(HttpStatusCode.InternalServerError)
            return
        }

        result.newSessionId?.let { response.headers.append(JsonRpc.SESSION_HEADER, it) }
        val status = HttpStatusCode.fromValue(result.status)
        if (result.body != null) {
            respondText(result.body, ContentType.Application.Json, status)
        } else {
            respond(status)
        }
        GatewayState.sessionCount.value = sessions.count()
    }

    /**
     * TCP peer address。任何代理头（X-Forwarded-For / X-Real-IP）都不参与判定，
     * 避免「伪造来源 IP 绕过白名单」。Ktor 的 remoteAddress 来自底层 socket。
     */
    private fun ApplicationCall.peerIp(): String {
        val point = request.origin
        val raw = point.remoteAddress.ifBlank { point.remoteHost }
        return normalizePeerAddress(raw)
    }

    private fun io.ktor.server.request.ApplicationRequest.bearerToken(): String? {
        val raw = headers[HttpHeaders.Authorization]?.trim() ?: return null
        val parts = raw.split(' ', limit = 2)
        if (parts.size != 2) return null
        if (!parts[0].equals("Bearer", ignoreCase = true)) return null
        return parts[1].trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        /** 去掉 IPv6 方括号、`%scope` 与 `ip:port` 里的端口。 */
        internal fun normalizePeerAddress(raw: String): String {
            var text = raw.trim()
            if (text.startsWith("[")) {
                val end = text.indexOf(']')
                if (end > 0) return text.substring(1, end)
            }
            text = text.substringBefore('%')
            val firstColon = text.indexOf(':')
            if (firstColon > 0 && firstColon == text.lastIndexOf(':')) {
                val maybePort = text.substring(firstColon + 1)
                if (maybePort.isNotEmpty() && maybePort.all { it.isDigit() }) {
                    return text.substring(0, firstColon)
                }
            }
            return text
        }
    }
}
