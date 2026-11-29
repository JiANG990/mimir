package io.github.jiang990.mimir.tools

import android.os.SystemClock
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `wait`（apps / safe）——轮询等待端口 / 包 / 日志条件成立，以及网关 accept 恢复（design.md §0.4）。
 *
 * 轮询在 Kotlin 侧做循环：每轮只跑一条短命令（`ss -ltn` / `pm list packages` /
 * `logcat -d -t 200`），命中即返回；单条命令的超时与 [io.github.jiang990.mimir.shell.ShellRunner]
 * 的上限无关，因为循环本身在协程里。
 *
 * `gateway_alive` 是唯一不走 shell 的判据：直接读 [GatewayState] 的 running /
 * acceptThreadAlive / lastAcceptElapsedMs。它的适用范围必须诚实说明（见 description）。
 *
 * 注意：网关对单次工具调用有 30s 总超时（见 ToolRegistry），所以即便允许传更大的
 * `timeout_ms`，实际等待也会被压到 [MAX_EFFECTIVE_WAIT_MS]，结果里会注明。
 */
object WaitTool : MimirTool {

    override val name: String = "wait"
    override val description: String =
        "轮询等待条件成立：port:<端口>（ss -ltn 监听表）、package:<包名>（pm list packages）、" +
            "log:<正则>（logcat -d -t 200）、gateway_alive（读服务端 GatewayState：running 且 accept 线程存活，" +
            "且最近 ${GATEWAY_ALIVE_WINDOW_MS / 1000}s 内有过 accept）。每 500ms 轮询一次，命中即返回 " +
            "{matched,elapsed_ms,detail}，超时返回 error。受网关单次调用 30s 上限约束，实际最长等待约 25s。" +
            "重要限制：本工具由 MCP 服务端执行，所以 gateway_alive 只在「服务端仍能处理本次请求、而网关状态刚恢复」" +
            "时才有用；客户端自己已被系统冻结/断链时根本发不出这个请求，此时只能由客户端重试。它不能解决所有连不上问题。"
    override val pkg: ToolPackage = ToolPackage.APPS
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.WAIT)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("until") {
                put("type", "string")
                put("description",
                    "等待条件：port:18100（端口进入 LISTEN）、package:com.x.y（包已安装）、" +
                        "log:正则（最近 200 行 logcat 命中）、gateway_alive（网关 accept 线程存活且 10s 内有 accept；" +
                        "由服务端执行，客户端被冻结时无效）")
                put("minLength", 1)
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "超时毫秒，默认 60000，上限 120000；实际等待受网关 30s 调用上限约束（约 25s）")
                put("minimum", 500)
                put("maximum", 120_000)
                put("default", 60_000)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("until")) })
    }

    /**
     * 参数校验放在签发令牌之前（本工具只读，不会签令牌，但仍统一走这一层）：
     * 错误码与 input/forward/undo 一致用 `invalid_arguments`，不再混进 `tool_error`。
     */
    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val until = args.stringOrNull("until")?.trim()
        if (until.isNullOrEmpty()) {
            return "invalid_arguments: 缺少参数 until（port:18100 | package:com.x | log:PATTERN | gateway_alive）"
        }
        when {
            until == "gateway_alive" -> Unit
            until.startsWith("port:") -> {
                val value = until.removePrefix("port:").trim()
                val parsed = value.toIntOrNull()
                if (parsed == null || parsed !in 1..65535) {
                    return "invalid_arguments: until 的端口非法：$value（应为 1–65535）"
                }
            }
            until.startsWith("package:") -> {
                val value = until.removePrefix("package:").trim()
                if (value.isEmpty()) return "invalid_arguments: until 缺少包名：$until"
                if (PackageNames.validate(value) != null) return "invalid_arguments: until 的包名非法：$value"
            }
            until.startsWith("log:") -> {
                val value = until.removePrefix("log:")
                if (value.isBlank()) return "invalid_arguments: until 缺少日志匹配串：$until"
                try {
                    Regex(value)
                } catch (e: IllegalArgumentException) {
                    return "invalid_arguments: until 的日志正则非法：${e.message ?: "无法编译"}"
                }
            }
            else -> return "invalid_arguments: until 格式非法：$until（应为 port:… / package:… / log:… / gateway_alive）"
        }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val until = args.stringOrNull("until")?.trim()
        if (until.isNullOrEmpty()) {
            return@withContext invalidArgument("缺少参数 until（port:18100 | package:com.x | log:PATTERN | gateway_alive）")
        }
        val requestedTimeout = (args.intOrNull("timeout_ms") ?: 60_000).coerceIn(500, 120_000)
        val effectiveTimeout = requestedTimeout.coerceAtMost(MAX_EFFECTIVE_WAIT_MS)

        val kind: String
        val value: String
        var port = 0
        var pattern: Regex? = null
        when {
            until == "gateway_alive" -> {
                kind = "gateway_alive"
                value = ""
            }
            until.startsWith("port:") -> {
                kind = "port"
                value = until.removePrefix("port:").trim()
                val parsed = value.toIntOrNull()
                if (parsed == null || parsed !in 1..65535) {
                    return@withContext invalidArgument("until 的端口非法：$value（应为 1–65535）")
                }
                port = parsed
            }
            until.startsWith("package:") -> {
                kind = "package"
                value = until.removePrefix("package:").trim()
                if (value.isEmpty()) return@withContext invalidArgument("until 缺少包名：$until")
                if (PackageNames.validate(value) != null) {
                    if (PackageNames.validate(value) != null) {
                        return@withContext invalidArgument("until 的包名非法：$value")
                    }
                }
            }
            until.startsWith("log:") -> {
                kind = "log"
                value = until.removePrefix("log:")
                if (value.isBlank()) return@withContext invalidArgument("until 缺少日志匹配串：$until")
                pattern = try {
                    Regex(value)
                } catch (e: IllegalArgumentException) {
                    return@withContext invalidArgument("until 的日志正则非法：${e.message ?: "无法编译"}")
                }
            }
            else -> return@withContext invalidArgument(
                "until 格式非法：$until（应为 port:… / package:… / log:… / gateway_alive）",
            )
        }

        val startedAt = System.currentTimeMillis()
        while (true) {
            val detail = when (kind) {
                "port" -> checkPort(ctx, port)
                "package" -> checkPackage(ctx, value)
                "gateway_alive" -> checkGatewayAlive()
                else -> checkLog(ctx, pattern!!)
            }
            if (detail != null) {
                return@withContext ToolResult.ok(
                    buildJsonObject {
                        put("matched", true)
                        put("until", until)
                        put("elapsed_ms", System.currentTimeMillis() - startedAt)
                        put("detail", detail.take(400))
                    }.toString(),
                )
            }
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed >= effectiveTimeout) {
                return@withContext ToolResult.error(
                    buildJsonObject {
                        put("matched", false)
                        put("until", until)
                        put("elapsed_ms", elapsed)
                        put("requested_timeout_ms", requestedTimeout)
                        put("effective_timeout_ms", effectiveTimeout)
                        put("detail", "等待超时")
                        if (kind == "gateway_alive") {
                            put("last_state", gatewayStateSnapshot())
                        }
                        if (requestedTimeout > effectiveTimeout) {
                            put(
                                "note",
                                "网关单次调用超时上限是 ${ToolRegistry.TOOL_TIMEOUT_MS}ms，实际等待被压缩到 ${effectiveTimeout}ms；" +
                                    "需要更长等待请缩短轮询粒度后重试",
                            )
                        }
                    }.toString(),
                )
            }
            delay(POLL_INTERVAL_MS)
        }
        // while (true) 理论上不可达；显式返回让 withContext 的返回类型确定下来
        @Suppress("UNREACHABLE_CODE")
        return@withContext ToolResult.error("等待循环异常结束")
    }

    /**
     * 网关是否真的在 accept（直接读 [GatewayState]，不走 shell）：
     * running + accept 线程存活 + 最近 [GATEWAY_ALIVE_WINDOW_MS] 内有过 accept。
     *
     * lastAcceptElapsedMs 由每条被 accept 的连接刷新（含内部探活），
     * 因此它反映的是「accept 循环还在转」；内部探活每 4s 一次，足够让这个窗口保持有效。
     */
    private fun checkGatewayAlive(): String? {
        if (!GatewayState.running.value) return null
        if (!GatewayState.acceptThreadAlive.value) return null
        val lastAccept = GatewayState.lastAcceptElapsedMs.value
        if (lastAccept < 0) return null
        val ageMs = SystemClock.elapsedRealtime() - lastAccept
        if (ageMs < 0 || ageMs > GATEWAY_ALIVE_WINDOW_MS) return null
        return "网关在 accept，最近 ${ageMs / 1000}s 内有连接" +
            "（accept 线程存活，累计外部连接 ${GatewayState.connectionCount.value} 次，" +
            "内部探活 ${GatewayState.internalConnectionCount.value} 次）"
    }

    private fun gatewayStateSnapshot(): String =
        "running=${GatewayState.running.value}，" +
            "acceptThreadAlive=${GatewayState.acceptThreadAlive.value}，" +
            "lastAcceptAgoMs=${lastAcceptAgoText()}"

    private fun lastAcceptAgoText(): String {
        val last = GatewayState.lastAcceptElapsedMs.value
        if (last < 0) return "从未"
        val age = SystemClock.elapsedRealtime() - last
        return if (age < 0) "时钟异常" else "${age}ms"
    }

    /** 端口是否在 LISTEN：先 `ss -ltn`，ss 缺失时回退 /proc/net/tcp 查 state=0A。 */
    private suspend fun checkPort(ctx: ToolContext, port: Int): String? {
        val result = ctx.shell.run("ss -ltn", 5_000)
        if (result.stdout.isNotBlank()) {
            val match = result.stdout.lines().firstOrNull { line ->
                Regex(""":$port\b""").containsMatchIn(line)
            }
            if (match != null) return "监听端口 $port：${match.trim().take(200)}"
        }
        val hexPort = String.format("%04X", port)
        val proc = ctx.shell.run("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null", 5_000)
        val hit = proc.stdout.lines().firstOrNull { line ->
            line.contains(":$hexPort ") && line.trim().split(Regex("""\s+""")).getOrNull(3) == "0A"
        }
        return hit?.let { "监听端口 $port（/proc/net/tcp）：${it.trim().take(200)}" }
    }

    private suspend fun checkPackage(ctx: ToolContext, pkgName: String): String? {
        val result = ctx.shell.run("pm list packages", 8_000)
        if (result.stdout.isBlank()) return null
        val target = "package:$pkgName"
        val hit = result.stdout.lines().firstOrNull { it.trim() == target }
        return hit?.let { "已安装：$pkgName" }
    }

    private suspend fun checkLog(ctx: ToolContext, pattern: Regex): String? {
        val result = ctx.shell.run("logcat -d -t 200", 8_000)
        if (result.stdout.isBlank()) return null
        val hit = result.stdout.lines().firstOrNull { pattern.containsMatchIn(it) }
        return hit?.let { "日志命中：${it.trim().take(300)}" }
    }

    /**
     * call() 内的纵深防御：正常情况下 validate 层会先拒绝（见 [MimirTool.validate]），
     * 这里再拦一次，返回与 validate 相同的结构化错误码。
     *
     * wait 是只读工具、不签发批准令牌，所以 note 写「参数校验未通过，未执行」，
     * 不能沿用可写工具的「未签发批准令牌」文案。
     */
    private fun invalidArgument(message: String): ToolResult = ToolResult.error(
        buildJsonObject {
            put("code", "invalid_arguments")
            put("error", message)
            put("note", "参数校验未通过，未执行")
        }.toString(),
    )

    private val PACKAGE_PATTERN = Regex("""[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+""")

    private const val POLL_INTERVAL_MS = 500L

    /** 网关单次工具调用 30s，这里留 5s 余量，避免上层先报超时。 */
    private const val MAX_EFFECTIVE_WAIT_MS = 25_000

    /** 「最近有 accept」的判定窗口：内部探活每 4s 一次，10s 足够覆盖一次漏拍。 */
    private const val GATEWAY_ALIVE_WINDOW_MS = 10_000L
}
