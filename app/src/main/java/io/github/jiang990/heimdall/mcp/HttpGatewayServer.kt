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

    private var engine: EmbeddedServer<*, *>? = null

    fun start() {
        val server = embeddedServer(CIO, host = host, port = port) {
            routing {
                // 只做连通性探针，仍受白名单保护（LAN 模式下也便于确认网段是否放行）
                get("/health") { call.handleHealth() }
                post("/mcp") { call.handleMcp() }
            }
        }
        server.start(wait = false)
        engine = server
        LogBus.info("HTTP 服务已监听 $host:$port")
    }

    fun stop() {
        val current = engine ?: return
        engine = null
        runCatching { current.stop(500, 1_500) }
        LogBus.info("HTTP 服务已停止")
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
