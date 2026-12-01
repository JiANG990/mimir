package io.github.jiang990.mimir.mcp

import android.os.SystemClock
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.log.LogEntry
import io.github.jiang990.mimir.log.LogLevel
import io.github.jiang990.mimir.security.IpWhitelist
import io.github.jiang990.mimir.security.RateLimiter
import io.github.jiang990.mimir.runtime.FreezeGaps
import io.github.jiang990.mimir.security.TokenStore
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.flow.update

/**
 * Streamable HTTP 传输层（design.md §3）与三层安全中间件（design.md §4）。
 *
 * 监听用 `java.net.ServerSocket`（与彩虹桥 sfa 的 mcp/McpServer.kt 同一套做法）：
 * 它的 `close()` 会走 `IoBridge.closeAndSignalBlockedThreads`，能真正唤醒阻塞中的
 * `accept()`。裸 `Os.socket` + `Os.close` 唤不醒，会出现「监听表正常、客户端握手超时、
 * 重开报 EADDRINUSE」。HTTP/1.1 只实现 `GET /health` + `POST /mcp` + `DELETE /mcp`，
 * 每连接一个请求、`Connection: close`；请求头同时接受 CRLF 与裸 LF，
 * 请求体支持 `Content-Length` 与 `Transfer-Encoding: chunked`，不支持 keep-alive / SSE。
 *
 * 请求处理顺序与旧实现完全一致（缺一不可）：
 * 1. 白名单：取 TCP peer address（Socket.inetAddress），**绝不读 X-Forwarded-For**；未命中 403 且无响应体；
 * 2. 冷却：连续 5 次 401 的 IP 冷却 10 分钟，期间 403；
 * 3. 限速：每 IP 60 req/min，超出 429；
 * 4. 令牌：Bearer 常量时间比较，失败 401 并累计失败次数。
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
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    private var acceptThread: Thread? = null
    private var selfCheckThread: Thread? = null
    private var watchdogThread: Thread? = null

    /** 看门狗代号：重建监听后旧看门狗自行退出，避免叠出多个看门狗线程。 */
    @Volatile
    private var watchdogGeneration = 0

    /**
     * accept 循环代号：每重建一次监听就 +1。
     *
     * 旧 accept 线程只能退出、绝不能继续在新 socket 上 accept——否则一次重建会留下
     * 两个 accept 线程抢同一个 fd，日志出现「刚起来就停止」的假象。
     */
    @Volatile
    private var acceptGeneration = 0

    private class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    /**
     * 请求解析结果：解析失败必须回一条 400 JSON，而不是直接关掉 socket。
     * 以前返回 null 时客户端只看到「Server disconnected without sending a response」。
     */
    private sealed class ReadResult {
        class Ok(val request: HttpRequest) : ReadResult()
        class Bad(val error: String) : ReadResult()
    }

    private enum class ProbeState { READY, NOT_FOUND, UNREADABLE }

    /** 串行化 start/stop：避免两个线程同时 bind 同一个端口（前一个已 bind 未 listen 时会 EADDRINUSE）。 */
    private val socketLock = Any()

    fun start() {
        synchronized(socketLock) { startLocked() }
    }

    private fun startLocked() {
        // 先停旧监听并确保 fd 已 close（幂等）
        stopLocked()

        val bindAddress = resolveBindAddress()
        try {
            val socket = openListeningSocket(bindAddress)
            serverSocket = socket
            running = true

            // 真实绑定地址来自 localSocketAddress，不是回显入参
            val actual = runCatching {
                (socket.localSocketAddress as? InetSocketAddress)?.let { "${it.address?.hostAddress}:${it.port}" }
            }.getOrNull() ?: "${bindAddress.hostAddress}:$port"
            val bindInfo = "实际监听 $actual（ServerSocket）"
            GatewayState.httpBindInfo.value = bindInfo
            LogBus.info("HTTP 服务已监听 $bindInfo")

            // accept 线程必须紧跟 bind 启动：放到后面的跨核对/自检之后，
            // 中间任何一步拖住或抛错，都会变成「端口绑着但没人 accept」——SYN 全丢，
            // 客户端握手超时，状态页却仍显示正常。
            val acceptGen = ++acceptGeneration
            acceptThread = Thread({ acceptLoop(acceptGen) }, "mimir-http-accept").apply {
                isDaemon = true
                start()
            }
            GatewayState.acceptThreadAlive.value = true
            GatewayState.listenStartedElapsedMs.value = SystemClock.elapsedRealtime()
            LogBus.info("accept 线程已启动（端口 $port）")

            // 与内核监听表交叉核对；读不到表（SELinux）只告警，不阻断监听
            when (awaitListenerReady(port)) {
                ProbeState.NOT_FOUND -> failStart("【绑定失败】内核监听表找不到 $port（AF_INET 绑定 $actual）")
                ProbeState.UNREADABLE -> {
                    GatewayState.httpBindInfo.value = "$bindInfo；无法读取内核监听表（权限限制）"
                    LogBus.warn("无法读取内核监听表（权限限制），已用 getsockname 确认 $actual")
                }

                ProbeState.READY -> Unit
            }

            // 成功路径必须覆盖掉任何残留的【绑定失败】红字
            GatewayState.httpSelfCheck.value = "实际监听 $actual"
            startWatchdog()
            runSelfCheck(actual)
        } catch (t: Throwable) {
            // 任何一步失败都不留 fd；注意不要清 httpSelfCheck，否则 failStart 的红字会被抹掉
            releaseSocket()
            throw t
        }
    }

    /**
     * 建立 AF_INET 监听 socket。
     * EADDRINUSE 时先清理本进程可能残留的监听 fd 再重试一次；仍失败才抛给用户。
     */
    private fun openListeningSocket(address: Inet4Address): ServerSocket {
        // 用 java.net.ServerSocket 而不是裸 Os.socket：它的 close() 走
        // IoBridge.closeAndSignalBlockedThreads，能真正唤醒阻塞中的 accept()，
        // 裸 fd 的 Os.close() 唤不醒，监听表看着正常、线程却永远卡住。
        //
        // 与彩虹桥一致用构造器一步 bind（port, backlog, addr）：先 new 再设属性再 bind 的写法
        // 在这台机器上会建出 IPv6 双栈监听（ss 显示 `*:port`），IPv4 客户端走 v4-mapped
        // 子连接，SYN-ACK 发不回去，卡在 SYN_RECV、客户端一直超时。
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                val socket = ServerSocket(port, BACKLOG, address)
                val local = socket.localSocketAddress as? InetSocketAddress
                val family = when (val a = local?.address) {
                    is Inet4Address -> "AF_INET"
                    null -> "未知"
                    else -> "AF_INET6(${a.hostAddress})"
                }
                LogBus.info("bind 成功：${address.hostAddress}:$port（ServerSocket，$family）")
                return socket
            } catch (t: Throwable) {
                lastError = t
                LogBus.error("bind 失败：${address.hostAddress}:$port ${errText(t)}（第 ${attempt + 1} 次）")
                if (attempt == 1) throw t
                // 本进程可能有上一次没关干净的监听 socket：先清掉再重试一次
                LogBus.warn("bind 失败，先清理本进程残留监听 socket 再重试一次")
                runCatching { serverSocket?.close() }
                serverSocket = null
                runCatching { Thread.sleep(50) }
            }
        }
        throw lastError ?: IllegalStateException("bind 失败")
    }

    fun stop() {
        synchronized(socketLock) { stopLocked() }
    }

    /** 幂等停止：可重复调用，不抛异常；listen fd 一定 close。 */
    private fun stopLocked() {
        releaseSocket()
        GatewayState.httpSelfCheck.value = null
    }

    /** 只释放 socket 与线程，不动 UI 状态（供失败路径使用）。 */
    private fun releaseSocket() {
        val socket = serverSocket
        serverSocket = null
        running = false
        // 让旧 accept 线程（即便仍存活）再也看不到本轮监听
        acceptGeneration += 1
        GatewayState.acceptThreadAlive.value = false
        GatewayState.listenStartedElapsedMs.value = -1L
        // 绝不对「当前线程」调用 interrupt：看门狗自己走重建路径时会把自己打断，
        // 中断标志残留会让紧接着的 startLocked() 里任何可中断调用抛
        // InterruptedException——监听刚 bind 成功就被关掉，网关从此永久死掉。
        interruptUnlessSelf(acceptThread)
        acceptThread = null
        interruptUnlessSelf(selfCheckThread)
        selfCheckThread = null
        interruptUnlessSelf(watchdogThread)
        watchdogThread = null
        if (socket != null) {
            // ServerSocket.close() 会唤醒阻塞中的 accept（closeAndSignalBlockedThreads）
            runCatching { socket.close() }
            LogBus.info("HTTP 服务已停止（端口 $port）")
        }
        // 丢弃排队任务并让空闲处理线程退出；正在处理的请求由各自的 socket 超时兜底
        runCatching { connectionPool.purge() }
    }

    /** 只打断别的线程；当前线程调用时清掉自身中断标志，避免污染后续调用。 */
    private fun interruptUnlessSelf(thread: Thread?) {
        if (thread == null) return
        if (thread === Thread.currentThread()) {
            Thread.interrupted()
            return
        }
        thread.interrupt()
    }

    /** 绑定失败：红色 + 日志 + 抛出，让 GatewayService 不要把状态置成「运行中」。 */
    private fun failStart(message: String): Nothing {
        GatewayState.httpSelfCheck.value = message
        GatewayState.httpBindInfo.value = message
        LogBus.error(message)
        throw IllegalStateException(message)
    }

    /**
     * 只接受 IPv4 监听地址（0.0.0.0 / 127.0.0.1）。
     *
     * 彩虹桥（sfa/mcp/McpServer.kt）用 `ServerSocket(port, 16, InetAddress.getByName(host))`
     * 显式绑 IPv4。这里同样必须落到 AF_INET：一旦绑成 IPv6 通配 `::`，
     * 外部 IPv4 客户端会走 v4-mapped 子连接，本机实测 SYN-ACK 被吞（SYN_RECV 卡住），
     * 表现为「端口在听、accept 有日志、客户端却一直超时」。
     */
    private fun resolveBindAddress(): Inet4Address {
        val address = try {
            InetAddress.getByName(host.trim())
        } catch (t: Throwable) {
            failStart("【绑定失败】无法解析监听地址 $host：${errText(t)}")
        }
        return address as? Inet4Address
            ?: failStart("【绑定失败】监听地址 $host 解析为 ${address.hostAddress}（非 IPv4），AF_INET 监听需要 IPv4 地址")
    }

    /** 看门狗：accept 线程若意外退出（线程创建失败/OOM 等），自动重新拉起，避免「监听在但没人 accept」。 */
    private fun startWatchdog() {
        val generation = ++watchdogGeneration
        watchdogThread = Thread({
            var probeFails = 0
            var lastTick = SystemClock.elapsedRealtime()
            var lastProbe = 0L
            val sleepMs = IDLE_TICK_MS
            while (running && generation == watchdogGeneration) {
                runCatching { Thread.sleep(sleepMs) }
                if (!running || generation != watchdogGeneration) return@Thread
                // 看门狗自己就是「进程还在转」的探针：一次睡 2s 却过了很久，
                // 说明整个进程被系统挂起过（ColorOS 的 app_hans_limit_/SIGSTOP 就是这种）。
                val nowTick = SystemClock.elapsedRealtime()
                val gap = nowTick - lastTick - sleepMs
                lastTick = nowTick
                val frozenJustNow = gap > FREEZE_GAP_MS
                if (frozenJustNow) {
                    GatewayState.freezeCount.value += 1
                    GatewayState.lastFreezeGapMs.value = gap
                    GatewayState.lastFreezeElapsedMs.value = nowTick
                    FreezeGaps.record(gap)
                    LogBus.warn("进程疑似被系统冻结 ${gap / 1000}s：期间不 accept，客户端表现为连接超时")
                }
                val current = acceptThread
                if (current == null || !current.isAlive) {
                    LogBus.error("accept 线程已退出，自动重启")
                    val gen = ++acceptGeneration
                    acceptThread = Thread({ acceptLoop(gen) }, "mimir-http-accept").apply {
                        isDaemon = true
                        start()
                    }
                    probeFails = 0
                    continue
                }
                // 线程活着不等于在 accept，但「线程活着 + 端口仍绑定」已经能覆盖绝大多数故障。
                // 以前每 8s 做一次 HTTP 自连接，是 ColorOS 判定「高耗电」的实打实信号，
                // 结果被判 highpower 后整进程被清理——为了检测故障而制造故障，得不偿失。
                // 现在：常规情况 60s 才自连一次；刚经历过冻结才立刻探活（解冻后要马上判断是否重建）。
                val dueProbe = lastProbe == 0L || nowTick - lastProbe >= PROBE_INTERVAL_MS
                if (!frozenJustNow && !dueProbe) continue
                lastProbe = nowTick
                if (probeSelf()) {
                    if (probeFails > 0) LogBus.info("自连接探活已恢复")
                    probeFails = 0
                    continue
                }
                probeFails += 1
                GatewayState.httpSelfCheck.value = "自连接探活失败（连续 $probeFails 次）：127.0.0.1:$port 无响应"
                LogBus.error("自连接探活失败，第 $probeFails 次（127.0.0.1:$port）")
                // 阈值从 2 提到 3：业务线程池短时饱和时，一次误判就拆监听代价太大
                if (probeFails >= 3) {
                    LogBus.error("连续 $probeFails 次探活失败，尝试重建监听 socket")
                    // 进重建前清掉自身中断标志，否则 startLocked() 会被自己打断
                    Thread.interrupted()
                    var rebuilt = false
                    synchronized(socketLock) {
                        if (!running || generation != watchdogGeneration) return@Thread
                        stopLocked()
                        rebuilt = runCatching { startLocked() }.onFailure { t ->
                            GatewayState.httpSelfCheck.value = "重建监听失败：${errText(t)}（下一个周期重试）"
                            LogBus.error("重建监听失败，继续重试：${errText(t)}")
                        }.isSuccess
                    }
                    // 以前这里 return@Thread：重建失败一次就永久没有看门狗，端口从此 000。
                    // 现在无条件继续循环：成功清零，失败保留计数让下一轮再试。
                    probeFails = if (rebuilt) 0 else 2
                    continue
                }
            }
        }, "mimir-http-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 内部探活的「本地端口 → 登记时刻」表。
     *
     * 只靠「来源是回环地址」区分不了自连接：adb forward、同机 Termux 走的也是回环，
     * 那是真正的外部客户端，必须照旧计入 [GatewayState.connectionCount]。
     * 因此由发起方在 connect **之前**把自己 socket 的本地端口登记进来，
     * handleConnection 只在「回环来源 + 端口命中登记 + 登记不超过
     * [INTERNAL_PROBE_TTL_MS]」三条同时成立时才算内部连接，并立刻消费掉登记项。
     */
    private val internalProbePorts = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private fun markInternalProbe(localPort: Int) {
        if (localPort <= 0) return
        val now = SystemClock.elapsedRealtime()
        // 顺手清掉过期的登记项（探活失败时可能没被消费）
        internalProbePorts.entries.removeIf { now - it.value > INTERNAL_PROBE_TTL_MS }
        internalProbePorts[localPort] = now
    }

    /** 这条连接是不是本应用自己发起的探活；命中即消费登记项，一次连接只算一次。 */
    private fun isInternalProbe(client: Socket, peerIp: String): Boolean {
        if (!isLoopbackAddress(peerIp)) return false
        val peerPort = runCatching { client.port }.getOrDefault(-1)
        if (peerPort <= 0) return false
        val claimedAt = internalProbePorts.remove(peerPort) ?: return false
        return SystemClock.elapsedRealtime() - claimedAt <= INTERNAL_PROBE_TTL_MS
    }

    private fun isLoopbackAddress(ip: String): Boolean =
        ip == "::1" || ip == "0:0:0:0:0:0:0:1" || ip.startsWith("127.")

    /** 自连接探活：能完成 TCP 握手才算「真的在 accept」。 */
    private fun probeSelf(): Boolean = runCatching {
        Socket().use {
            // 先 bind 拿到本地端口并登记，再 connect：避免「accept 已派发、登记还没来得及写」的竞态。
            // bind 失败不能影响探活本身，只是这条连接会按外部连接计数（宁可多算，不可误判网关死了）。
            runCatching {
                it.bind(InetSocketAddress(0))
                markInternalProbe(it.localPort)
            }
            it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1_000)
        }
        true
    }.getOrDefault(false)

    /** 被 `DELETE /mcp` 终止的会话 id → 撤销时刻；按会话 TTL 过期回收。 */
    private val revokedSessions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 连接处理线程池：核心 0、上限 MAX_CONNECTIONS、空闲 30s 回收。 */
    private val connectionPool = java.util.concurrent.ThreadPoolExecutor(
        0,
        MAX_CONNECTIONS,
        30L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
        { r -> Thread(r, "mimir-http-conn").apply { isDaemon = true } },
    )

    private fun acceptLoop(generation: Int) {
        LogBus.info("accept 循环开始（${Thread.currentThread().name}，代号 $generation）")
        // 防御性：accept 循环本身绝不能因任何异常退出，否则监听还在但没人 accept，
        // backlog 塞满后客户端表现为「TCP 握手超时」（真机复现过）
        while (running && generation == acceptGeneration) {
            try {
                if (generation != acceptGeneration) return
                val server = serverSocket ?: return
                val accepted = try {
                    server.accept()
                } catch (t: Throwable) {
                    if (!running || generation != acceptGeneration) return
                    // close() 造成的正常中断不算错误
                    val msg = errText(t)
                    if (!msg.contains("Socket closed", ignoreCase = true)) LogBus.warn("accept 失败：$msg")
                    runCatching { Thread.sleep(50) }
                    continue
                }
                runCatching {
                    LogBus.info("accept 成功：${accepted.inetAddress?.hostAddress}:${accepted.port}")
                }
                try {
                    // 有界线程池：连接数超过上限时直接拒绝，避免被大量半开连接拖死（规范要求）。
                    connectionPool.execute { runCatching { handleConnection(accepted) } }
                } catch (t: Throwable) {
                    if (t is java.util.concurrent.RejectedExecutionException) {
                        LogBus.warn("连接数已达上限 $MAX_CONNECTIONS，拒绝新连接：${accepted.inetAddress?.hostAddress}")
                        // 静默 close 会让客户端只看到「连接被重置」，分不清是忙还是坏。
                        // 直接在 accept 线程上写一个 503（1s 内写完，不占业务线程池）。
                        runCatching {
                            accepted.soTimeout = 1_000
                            val body = "{\"code\":\"busy\",\"error\":\"连接数已达上限，请稍后重试\"}"
                            val raw = "HTTP/1.1 503 Service Unavailable\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Retry-After: 1\r\n" +
                                "Content-Length: ${body.toByteArray().size}\r\n" +
                                "Connection: close\r\n\r\n$body"
                            accepted.getOutputStream().apply { write(raw.toByteArray()); flush() }
                        }
                    } else {
                        LogBus.error("派发连接任务失败：${errText(t)}")
                    }
                    runCatching { accepted.close() }
                }
            } catch (t: Throwable) {
                if (!running || generation != acceptGeneration) return
                LogBus.error("accept 循环异常（已恢复）：${errText(t)}")
                runCatching { Thread.sleep(100) }
            }
        }
    }

    private fun handleConnection(client: Socket) {
        try {
            // 读超时，避免空闲连接长期占线程
            runCatching { client.soTimeout = 10_000 }
            // peer IP 一律取自 TCP 层，绝不读代理头
            val peerIp = runCatching { client.inetAddress?.hostAddress }.getOrNull()
            val ip = normalizePeerAddress(peerIp ?: "0.0.0.0")
            // 本应用自己的探活（看门狗 probeSelf / 启动自检）不算外部接入
            val internal = isInternalProbe(client, ip)
            if (internal) {
                GatewayState.internalConnectionCount.value += 1
            } else {
                GatewayState.connectionCount.value += 1
                GatewayState.lastPeer.value = ip
            }
            GatewayState.lastAcceptElapsedMs.value = SystemClock.elapsedRealtime()

            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val request = when (val read = readRequest(input)) {
                is ReadResult.Bad -> {
                    LogBus.warn("请求解析失败（回 400）：${read.error}", sourceIp = ip)
                    respondBadRequest(output, read.error)
                    return
                }

                is ReadResult.Ok -> read.request
            }
            LogBus.info("接入 $ip${if (internal) "（内部探活）" else ""}：${request.method} ${request.path}")
            when {
                request.method == "GET" && request.path == "/health" -> handleHealth(ip, output)
                // 现代 Streamable HTTP：GET/DELETE 到 MCP 端点应回 405（不再提供独立 SSE 流）。
                // 双 era 下带 Mcp-Session-Id 的 DELETE 仍按 legacy 终止会话处理。
                request.method == "GET" && request.path == "/mcp" -> respondMethodNotAllowed(output, "POST")
                request.method == "DELETE" && request.path == "/mcp" &&
                    request.headers[JsonRpc.SESSION_HEADER.lowercase()].isNullOrBlank() ->
                    respondMethodNotAllowed(output, "POST, DELETE")
                request.method == "POST" && request.path == "/mcp" -> handleMcp(ip, request, output)
                request.method == "DELETE" && request.path == "/mcp" -> handleDeleteSession(ip, request, output)
                else -> respondNotFound(output, request.method, request.path)
            }
        } catch (t: Throwable) {
            LogBus.warn("连接处理异常：${errText(t)}")
        } finally {
            runCatching { client.close() }
            // connectionCount / internalConnectionCount 是累计值，不在连接关闭时递减：
            // 状态页曲线与「累计 N 次」都依赖它，归零会把历史抹掉
        }
    }

    /**
     * 解析请求行 + 请求头 + 请求体。
     *
     * - 行分隔同时接受 `\r\n` 与裸 `\n`（某些 CLI 只发 LF；旧实现只认 CRLF，
     *   会一直读到 header 上限后返回 null 并直接关连接，客户端于是报
     *   「Server disconnected without sending a response」）；
     * - 头部的原始字节流一直读到空行结束，body 继续从**同一个** InputStream
     *   按字节读，不能改用 BufferedReader（它会预读并吞掉 body）；
     * - `Transfer-Encoding: chunked` 优先于 `Content-Length`（RFC 7230 §3.3.3）；
     * - 任何非法输入都返回 [ReadResult.Bad]，由调用方回 400 JSON。
     */
    private fun readRequest(input: InputStream): ReadResult {
        val headerBytes = ByteArrayOutputStream()
        var tail = 0
        var terminated = false
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) break
            headerBytes.write(b)
            tail = (tail shl 8) or b
            // CRLFCRLF 与 LF LF 都视为请求头结束（同时覆盖混合换行）
            if (tail == 0x0D0A0D0A || (tail and 0xFFFF) == 0x0A0A) {
                terminated = true
                break
            }
        }
        if (!terminated) {
            return if (headerBytes.size() >= MAX_HEADER_BYTES) {
                ReadResult.Bad("请求头超过上限 $MAX_HEADER_BYTES 字节或缺少空行结束标记")
            } else {
                ReadResult.Bad("连接在请求头读完前关闭")
            }
        }

        val headerText = headerBytes.toString(Charsets.UTF_8.name())
        val crlfEnd = headerText.indexOf("\r\n\r\n")
        val lfEnd = headerText.indexOf("\n\n")
        val headEnd = when {
            crlfEnd >= 0 && (lfEnd < 0 || crlfEnd <= lfEnd) -> crlfEnd
            lfEnd >= 0 -> lfEnd
            else -> return ReadResult.Bad("请求头缺少空行结束标记")
        }
        val lines = headerText.substring(0, headEnd).split(Regex("\r?\n"))
        val requestLineText = lines.firstOrNull { it.isNotBlank() }
            ?: return ReadResult.Bad("请求行缺失")
        val requestLine = requestLineText.trim().split(Regex("\\s+"))
        if (requestLine.size < 2) return ReadResult.Bad("请求行无法解析：$requestLineText")

        val method = requestLine[0].uppercase()
        // 尾斜杠等价：`/mcp/` 与 `/mcp` 视为同一路径（只去掉末尾多余的 '/'）
        val rawPath = requestLine[1].substringBefore('?')
        val path = if (rawPath.length > 1) rawPath.trimEnd('/').ifEmpty { "/" } else rawPath

        val headers = LinkedHashMap<String, String>()
        for (line in lines.dropWhile { it.isBlank() }.drop(1)) {
            if (line.isBlank()) continue
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }

        // chunked 优先于 Content-Length：两者同时出现时按 RFC 忽略 Content-Length
        val transferEncoding = headers["transfer-encoding"]?.lowercase()
        val chunked = transferEncoding?.split(',')?.any { it.trim() == "chunked" } == true
        val body: String = if (chunked) {
            try {
                String(readChunkedBody(input), Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                return ReadResult.Bad(e.message ?: "chunked 请求体解析失败")
            }
        } else {
            val rawLength = headers["content-length"]
            val length = rawLength?.toLongOrNull()
            if (rawLength != null && length == null) return ReadResult.Bad("Content-Length 非法：$rawLength")
            val len = length ?: 0L
            if (len < 0 || len > MAX_BODY_BYTES) return ReadResult.Bad("Content-Length 超出范围：$len")
            if (len > 0L) {
                val buffer = ByteArray(len.toInt())
                var read = 0
                while (read < buffer.size) {
                    val n = input.read(buffer, read, buffer.size - read)
                    if (n <= 0) return ReadResult.Bad("请求体不足：声明 $len 字节，实际只读到 $read 字节")
                    read += n
                }
                String(buffer, Charsets.UTF_8)
            } else {
                ""
            }
        }
        return ReadResult.Ok(HttpRequest(method, path, headers, body))
    }

    /**
     * 按 RFC 7230 §4.1 解 chunked 请求体：反复读 `sizeCRLF data CRLF`，
     * 直到 `0` 号 chunk，再把后面的 trailer 读到空行。
     *
     * 边界：chunk 大小行限长 [MAX_CHUNK_LINE_BYTES]；非法十六进制、负数、
     * 累计超过 [MAX_BODY_BYTES] 一律抛 IllegalArgumentException（上层回 400），
     * 不会读到 OOM；chunk 数据不足或结尾换行缺失同样按非法请求处理。
     */
    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readChunkLine(input)
                ?: throw IllegalArgumentException("chunked 请求体在 chunk 大小行处提前结束")
            val sizeText = sizeLine.substringBefore(';').trim()
            val size = sizeText.toLongOrNull(16)
                ?: throw IllegalArgumentException("chunked chunk 大小非法：$sizeText")
            if (size < 0L) throw IllegalArgumentException("chunked chunk 大小为负")
            if (size == 0L) {
                // trailer 段：允许 0..n 个 trailer 头，读到空行为止；客户端早关则容忍
                while (true) {
                    val trailer = readChunkLine(input) ?: break
                    if (trailer.isBlank()) break
                }
                return out.toByteArray()
            }
            if (out.size().toLong() + size > MAX_BODY_BYTES) {
                throw IllegalArgumentException("chunked 请求体超过上限 $MAX_BODY_BYTES 字节")
            }
            val buffer = ByteArray(size.toInt())
            var read = 0
            while (read < buffer.size) {
                val n = input.read(buffer, read, buffer.size - read)
                if (n <= 0) throw IllegalArgumentException("chunked chunk 数据不足：缺少 ${buffer.size - read} 字节")
                read += n
            }
            out.write(buffer)
            // chunk 数据后面必须紧跟 CRLF（读取时兼容裸 LF）
            val lineEnd = readChunkLine(input)
                ?: throw IllegalArgumentException("chunked chunk 结尾缺少换行")
            if (lineEnd.isNotEmpty()) throw IllegalArgumentException("chunked chunk 结尾格式非法：$lineEnd")
        }
    }

    /** 读一行（到 `\n` 为止），去掉行尾 `\r`；超过 [MAX_CHUNK_LINE_BYTES] 返回 null。 */
    private fun readChunkLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (line.size() <= MAX_CHUNK_LINE_BYTES) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) return String(line.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            line.write(b)
        }
        return null
    }

    private fun handleHealth(ip: String, output: OutputStream) {
        if (!whitelistProvider().allows(ip)) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "/health 来源不在白名单内，返回 403（无 body）",
                )
            )
            respond(output, 403, null)
            return
        }
        respond(output, 200, """{"ok":true,"sessions":${sessions.count()}}""")
    }

    private fun handleMcp(ip: String, request: HttpRequest, output: OutputStream) {
        if (isOriginForbidden(request)) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "Origin 非法（疑似 DNS rebinding），返回 403（无 body）",
                )
            )
            respond(output, 403, null)
            return
        }
        val contentType = request.headers["content-type"]
        if (!contentType.isNullOrBlank() && !contentType.lowercase().contains("application/json")) {
            LogBus.warn("Content-Type 不支持：$contentType（回 415）", sourceIp = ip)
            respond(output, 415, """{"code":"unsupported_media_type","error":"MCP 端点只接受 application/json"}""", contentType = JSON_UTF8)
            return
        }
        val now = SystemClock.elapsedRealtime()

        if (!whitelistProvider().allows(ip)) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "来源不在白名单内，返回 403（无 body）",
                )
            )
            respond(output, 403, null)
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
            respond(output, 403, null)
            return
        }

        if (!rateLimiter.tryAcquire(ip, now)) {
            // 退避时间由限速器自己算：距离窗口内最早一次请求过期还有多久
            val retryMs = rateLimiter.retryAfterMs(ip, now).coerceAtLeast(1L)
            val retryAfterSec = (retryMs + 999) / 1000
            val body = """{"code":"rate_limited","error":"请求过于频繁，已触发限速（60 req/min）","retry_after_ms":$retryMs,"limit":"60 req/min"}"""
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "触发限速（60 req/min），返回 429，Retry-After=${retryAfterSec}s",
                )
            )
            respond(
                output = output,
                status = 429,
                body = body,
                headers = listOf("Retry-After" to retryAfterSec.toString()),
                contentType = "application/json; charset=utf-8",
            )
            return
        }

        val provided = request.headers["authorization"]?.let { bearerToken(it) }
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
            respond(output, 401, null, listOf("WWW-Authenticate" to "Bearer"))
            return
        }
        rateLimiter.clearFailures(ip)

        // 客户端已用 DELETE /mcp 终止的会话：与「会话缺失/失效」同样处理，避免复活
        val requestSessionId = request.headers["mcp-session-id"]?.trim()
        if (requestSessionId != null && isRevokedSession(requestSessionId)) {
            val terminatedBody = """{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"Session terminated by client (DELETE /mcp)"}}"""
            respond(output, 200, terminatedBody)
            return
        }

        val result = try {
            runBlocking { mcp.handle(request.body, request.headers["mcp-session-id"], ip, request.headers) }
        } catch (t: Throwable) {
            LogBus.error("MCP 处理异常：${errText(t)}", sourceIp = ip)
            respond(output, 500, null)
            return
        }

        // 先更新计数再写响应：initialize 建会话后状态页立即可见（respond 内部吞异常）
        GatewayState.sessionCount.value = sessions.count()
        // 缺/失效 session：按 MCP 规范回 200 + JSON-RPC error，避免无 body 的 404 让客户端/状态机异常
        if (result.status == 404 && result.body == null) {
            val errorBody = """{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"Missing or invalid Mcp-Session-Id; call initialize first"}}"""
            respond(output, 200, errorBody)
            return
        }
        val extra = result.newSessionId
            ?.let { listOf(JsonRpc.SESSION_HEADER to it) }
            ?: emptyList()
        if (result.body != null) {
            respond(output, result.status, result.body, extra)
        } else {
            respond(output, result.status, null, extra)
        }
    }

    /**
     * `DELETE /mcp`：按 MCP 2025-06-18 终止指定会话。
     *
     * [SessionStore] 目前只暴露 create/touch/count/clear，没有「删单个 id」的入口；
     * 本类不改其他文件，所以用进程内的撤销表 [revokedSessions] 记录被终止的 id，
     * 后续带同一 `Mcp-Session-Id` 的请求会像失效会话一样被拒绝。
     * 撤销项按会话 TTL（30 分钟）过期回收，避免无限增长。
     */
    private fun handleDeleteSession(ip: String, request: HttpRequest, output: OutputStream) {
        if (!whitelistProvider().allows(ip)) {
            LogBus.add(
                LogEntry(
                    level = LogLevel.WARN,
                    sourceIp = ip,
                    summary = "DELETE /mcp 来源不在白名单内，返回 403（无 body）",
                )
            )
            respond(output, 403, null)
            return
        }
        val provided = request.headers["authorization"]?.let { bearerToken(it) }
        if (!TokenStore.constantTimeEquals(tokenStore.current(), provided)) {
            respond(output, 401, null, listOf("WWW-Authenticate" to "Bearer"))
            return
        }
        val sessionId = request.headers["mcp-session-id"]?.trim()
        if (sessionId.isNullOrEmpty() || !sessions.touch(sessionId)) {
            respond(
                output = output,
                status = 404,
                body = """{"code":"session_not_found","error":${jsonQuote("会话不存在或已过期：${sessionId ?: "缺少 Mcp-Session-Id"}")}}""",
                contentType = JSON_UTF8,
            )
            return
        }
        // 真正从会话表里删掉（以前只写撤销表，/health 的计数在 TTL 内仍含该会话），
        // 撤销表保留作纵深防御：万一同一个 id 又被重建，也不会被旧客户端继续用。
        sessions.remove(sessionId)
        revokeSession(sessionId)
        GatewayState.sessionCount.value = sessions.count()
        LogBus.info("客户端终止会话 ${sessionId.take(8)}…（DELETE /mcp）", sourceIp = ip)
        respond(
            output = output,
            status = 200,
            body = """{"ok":true,"session":${jsonQuote(sessionId)}}""",
            contentType = JSON_UTF8,
        )
    }

    /** Origin 校验（防 DNS rebinding）：只放行无 Origin、同 Host、或 localhost。 */
    private fun isOriginForbidden(request: HttpRequest): Boolean {
        val origin = request.headers["origin"]?.trim() ?: return false
        if (origin == "null") return true
        val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return true
        val originHost = uri.host?.lowercase()?.removeSurrounding("[", "]") ?: return true
        if (originHost in setOf("localhost", "127.0.0.1", "::1")) return false
        val hostHeader = request.headers["host"].orEmpty()
        val hostOnly = if (hostHeader.startsWith("[")) {
            hostHeader.substringBefore(']').removePrefix("[")
        } else {
            hostHeader.substringBefore(':')
        }
        return originHost != hostOnly.trim().lowercase()
    }

    /** 现代 Streamable HTTP 下不允许的 HTTP 方法：405，并给出 Allow。 */
    private fun respondMethodNotAllowed(output: OutputStream, allow: String) {
        respond(
            output = output,
            status = 405,
            body = """{"code":"method_not_allowed","error":"该 HTTP 方法在 MCP Streamable HTTP 传输中不可用"}""",
            headers = listOf("Allow" to allow),
            contentType = JSON_UTF8,
        )
    }

    /** 请求行/请求头/请求体格式非法：必须回 400 + JSON body，不能静默关连接。 */
    private fun respondBadRequest(output: OutputStream, message: String) {
        respond(
            output = output,
            status = 400,
            body = """{"code":"bad_request","error":${jsonQuote(message)}}""",
            contentType = JSON_UTF8,
        )
    }

    /** 未知路径：同样要有非空 JSON body，空 body + application/json 会被客户端当成断连。 */
    private fun respondNotFound(output: OutputStream, method: String, path: String) {
        respond(
            output = output,
            status = 404,
            body = """{"code":"not_found","error":${jsonQuote("未知接口：$method $path")}}""",
            contentType = JSON_UTF8,
        )
    }

    private fun revokeSession(sessionId: String) {
        val now = System.currentTimeMillis()
        revokedSessions.entries.removeIf { now - it.value > SESSION_TTL_MS }
        revokedSessions[sessionId] = now
    }

    private fun isRevokedSession(sessionId: String): Boolean {
        val revokedAt = revokedSessions[sessionId] ?: return false
        return System.currentTimeMillis() - revokedAt <= SESSION_TTL_MS
    }

    /** 最小的 JSON 字符串转义：错误信息里可能带引号、换行或控制字符。 */
    private fun jsonQuote(text: String): String {
        val sb = StringBuilder(text.length + 2)
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun respond(
        output: OutputStream,
        status: Int,
        body: String?,
        headers: List<Pair<String, String>> = emptyList(),
        contentType: String = "application/json",
    ) {
        val payload = body?.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $status ${reasonPhrase(status)}\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${payload?.size ?: 0}\r\n")
            append("Connection: close\r\n")
            headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        runCatching {
            output.write(head.toByteArray(Charsets.UTF_8))
            if (payload != null) output.write(payload)
            output.flush()
        }
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        415 -> "Unsupported Media Type"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        else -> "OK"
    }

    private fun bearerToken(raw: String): String? {
        val parts = raw.trim().split(' ', limit = 2)
        if (parts.size != 2) return null
        if (!parts[0].equals("Bearer", ignoreCase = true)) return null
        return parts[1].trim().takeIf { it.isNotEmpty() }
    }

    /** 轮询内核监听表交叉核对（最多 5 次、间隔 200ms）；读不到表与「没绑上」严格区分。 */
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
                GatewayState.httpBindInfo.value = "$foundDesc（实际 AF_INET 绑定已由 getsockname 确认）"
                return ProbeState.READY
            }
            if (attempt < 4) Thread.sleep(200)
        }
        return if (anyReadable) ProbeState.NOT_FOUND else ProbeState.UNREADABLE
    }

    /** 启动后自检：本进程连一次实际监听的 host:port/health，失败则红字提示而不是静默成功。 */
    private fun runSelfCheck(actual: String) {
        val connectHost = if (host == "0.0.0.0" || host == "::") "127.0.0.1" else host
        selfCheckThread = Thread({
            val deadline = SystemClock.elapsedRealtime() + 8_000
            var lastError = "尚未建立连接"
            var lastStage = "自检连接失败"
            while (running && SystemClock.elapsedRealtime() < deadline) {
                val result = runCatching { selfCheckOnce(connectHost) }
                val status = result.getOrNull()
                if (status != null) {
                    when {
                        status in 200..299 -> {
                            GatewayState.httpSelfCheck.value = "实际监听 $actual（自检通过）"
                            LogBus.info("HTTP 自检通过：$connectHost:$port/health")
                            probeExternalAddresses()
                            return@Thread
                        }

                        status == 403 -> {
                            // 回环白名单被用户关掉时也返回 403，链路本身是通的
                            GatewayState.httpSelfCheck.value = "AF_INET 实际监听 $actual（自检 403：回环未放行）"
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
                    lastError = errText(result.exceptionOrNull())
                }
                runCatching { Thread.sleep(250) }
            }
            if (!running) return@Thread
            val message = "【$lastStage】监听已建立（$host:$port）但自连接 $connectHost:$port/health 失败：$lastError"
            GatewayState.httpSelfCheck.value = message
            LogBus.error(message)
        }, "mimir-http-selfcheck").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 逐个探测本机非回环 IPv4 地址上的 /health。
     * 回环通只说明进程内部能用；外部地址通不通必须自己测，否则只能靠猜外部客户端。
     */
    private fun probeExternalAddresses() {
        val addresses = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .mapNotNull { it.hostAddress }
                .distinct()
        }.getOrDefault(emptyList())
        if (addresses.isEmpty()) {
            LogBus.warn("外部地址自检：没有可用的非回环 IPv4 地址")
            return
        }
        for (addr in addresses) {
            val status = runCatching { selfCheckOnce(addr) }.getOrNull()
            if (status != null) {
                LogBus.info("外部地址自检 $addr:$port → HTTP $status")
            } else {
                LogBus.warn("外部地址自检 $addr:$port → 连接失败（该地址目前到不了本机服务）")
            }
        }
    }

    /** 返回 /health 的 HTTP 状态码；连不上直接抛异常。 */
    private fun selfCheckOnce(connectHost: String): Int {
        val token = tokenStore.current()
        Socket().use { socket ->
            // 自检本身就是本应用的内部探活：先登记本地端口，再连回环
            if (isLoopbackAddress(connectHost)) {
                runCatching {
                    socket.bind(InetSocketAddress(0))
                    markInternalProbe(socket.localPort)
                }
            }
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

    private fun errText(t: Throwable?): String =
        t?.message ?: t?.javaClass?.simpleName ?: "未知错误"

    companion object {
        /** 空闲时看门狗多久醒一次；只为检查 accept 线程存活，不做 HTTP 连接。 */
        private const val IDLE_TICK_MS = 15_000L

        /** HTTP 自连接探活的最小间隔；越稀疏越不像高耗电应用。 */
        private const val PROBE_INTERVAL_MS = 60_000L

        /** 与彩虹桥一致的 accept backlog。 */
        private const val BACKLOG = 64

        /** 同时在处理的连接上限；超出的直接关闭，避免线程与 fd 被耗尽。 */
        const val MAX_CONNECTIONS = 32

        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024

        /** chunked 的 chunk 大小行/trailer 行长度上限，防止恶意超长行。 */
        private const val MAX_CHUNK_LINE_BYTES = 8 * 1024

        /** 会话撤销记录的存活时间，与会话表默认 TTL 一致。 */
        private const val SESSION_TTL_MS = 30 * 60_000L

        private const val JSON_UTF8 = "application/json; charset=utf-8"

        /** 看门狗两次心跳之间超出这个静默量，判定进程被系统挂起过。 */
        private const val FREEZE_GAP_MS = 10_000L

        /** 内部探活登记项的有效期：超过这个时间的本地端口登记不再算内部连接。 */
        private const val INTERNAL_PROBE_TTL_MS = 10_000L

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
