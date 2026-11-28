package io.github.jiang990.mimir.diag

import android.os.Build
import android.os.SystemClock
import io.github.jiang990.mimir.BuildConfig
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.mcp.HttpGatewayServer
import io.github.jiang990.mimir.log.LogLevel
import io.github.jiang990.mimir.shell.ShellRunner
import io.github.jiang990.mimir.tools.ToolRegistry
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 自检报告：Mimir 对自身运行时状态的完整陈述，供 `diagnose` 工具和 `mimir://self` 资源共用。
 *
 * 原则：**自己看自己**，不依赖外部探针。端口在 listen 但没有线程在 accept、白名单为空却
 * 开了局域网、后端失联——这些都能从进程内状态直接判出来，不需要客户端连一次再报错。
 */
object SelfReport {

    /** 从未 accept 且已过这么多秒，视为「accept 没在转」。 */
    private const val NEVER_ACCEPT_ALARM_MS = 60_000L

    /** 距上次 accept 超过这么多秒，视为 accept 可能卡住（且期间有连接失败时才有意义）。 */
    private const val STALE_ACCEPT_MS = 5 * 60_000L

    /** 最近一次「被冻结」超过这么久就算陈旧，不再作为问题上报。 */
    private const val FREEZE_STALE_MS = 10 * 60_000L

    suspend fun build(): JsonObject {
        val app = runCatching { MimirApp.instance }.getOrNull()
        val settings = runCatching { app?.settings?.snapshot() }.getOrNull()
        val tokenConfigured = runCatching { app?.tokenStore?.current() != null }.getOrDefault(false)
        val nowMs = SystemClock.elapsedRealtime()

        val running = GatewayState.running.value
        val listenStartedMs = GatewayState.listenStartedElapsedMs.value
        val lastAcceptMs = GatewayState.lastAcceptElapsedMs.value
        val acceptAlive = GatewayState.acceptThreadAlive.value
        val uptimeSec = if (running && listenStartedMs > 0) (nowMs - listenStartedMs) / 1000 else null
        val lastAcceptAgoSec = if (lastAcceptMs > 0) (nowMs - lastAcceptMs) / 1000 else null

        val problems = mutableListOf<String>()
        // 能力受限 ≠ 故障：读不到内核表这类是 SELinux/权限导致的能力边界，如实上报但不判 degraded
        val limitations = mutableListOf<String>()
        if (!running) problems += "网关未运行"
        if (running && !acceptAlive) problems += "端口在监听但 accept 线程不在，连接会挂到超时"
        if (running && lastAcceptMs <= 0 && (uptimeSec ?: 0) >= NEVER_ACCEPT_ALARM_MS / 1000) {
            problems += "已监听 ${uptimeSec}s 但一次 accept 都没发生"
        }
        if (running && lastAcceptMs > 0 &&
            lastAcceptAgoSec != null && lastAcceptAgoSec * 1000 > STALE_ACCEPT_MS
        ) {
            problems += "距上次 accept 已 ${lastAcceptAgoSec}s"
        }
        if (settings != null && settings.bindLan && settings.subnets.isEmpty() && !settings.allowLoopback) {
            problems += "局域网模式但白名单为空，所有外部连接都会 403"
        }
        if (!tokenConfigured) problems += "令牌未初始化，tools/call 一律 401"
        if (GatewayState.backendLabel.value == "未探测" || GatewayState.backendLabel.value == "受限") {
            problems += "特权后端不可用：${GatewayState.backendLabel.value}"
        }
        // 自检「通过」不是问题，只有失败信息才算
        GatewayState.httpSelfCheck.value
            ?.takeIf { !it.contains("通过") }
            ?.let { problems += "监听自检：$it" }

        val bindInfo = GatewayState.httpBindInfo.value.orEmpty()
        val kernelTableReadable = !bindInfo.contains("无法读取内核监听表")
        if (!kernelTableReadable) {
            limitations += "读不到内核监听表（SELinux 限制，属能力受限而非故障）：监听已用 getsockname 交叉确认"
        }

        val stuckCount = GatewayState.shellStuckCount.value
        if (stuckCount > 0) {
            limitations += "已放弃 $stuckCount 个卡住的 shell 线程（超时后原命令可能仍在设备上运行）；" +
                "网关不再等待它们，后续 shell 调用走新的工作线程"
        }

        val freezeCount = GatewayState.freezeCount.value
        val lastFreezeMs = GatewayState.lastFreezeElapsedMs.value
        val freezeAgoSec = if (lastFreezeMs > 0) (nowMs - lastFreezeMs) / 1000 else null
        val freezeRecent = freezeAgoSec != null && freezeAgoSec * 1000 <= FREEZE_STALE_MS
        if (freezeRecent) {
            val text = "进程被系统冻结过 ${freezeCount} 次（最近 ${GatewayState.lastFreezeGapMs.value / 1000}s），" +
                "冻结期间不会 accept，客户端表现为连接超时"
            val recovered = running && acceptAlive && (lastAcceptAgoSec ?: 99) <= 60
            if (recovered) {
                limitations += "$text；已恢复（现在能 accept），但仍建议在系统设置里允许本应用后台运行"
            } else {
                problems += "$text；当前还没恢复"
            }
        }

        val recentIssues = LogBus.entries.value
            .filter { it.isError || it.level == LogLevel.WARN }
            .take(5)

        return buildJsonObject {
            put("verdict", if (problems.isEmpty()) "ok" else "degraded")
            put("problems", buildJsonArray { problems.forEach { add(JsonPrimitive(it)) } })
            put("limitations", buildJsonArray { limitations.forEach { add(JsonPrimitive(it)) } })
            putJsonObject("limits") {
                putJsonObject("httpConnections") {
                    put("max", HttpGatewayServer.MAX_CONNECTIONS)
                    put("onExceeded", "新连接被直接关闭，不排队、不阻塞已建立的连接")
                }
                putJsonObject("toolCalls") {
                    put("maxConcurrent", HttpGatewayServer.MAX_CONNECTIONS)
                    put("queue", "none")
                    put(
                        "meaning",
                        "最多同时处理 32 个 MCP 请求；不同连接上的工具调用互不等待。这不是 shell 并发数。",
                    )
                }
                putJsonObject("shell") {
                    put("maxConcurrent", ShellRunner.MAX_CONCURRENCY)
                    put("activeNow", GatewayState.shellActiveCount.value)
                    put("acquireTimeoutMs", 3_000)
                    put(
                        "countsWhat",
                        "只统计「正在执行的 shell 命令条数」；任何一个走特权 shell 的工具调用都占一个槽位（shell/shell_ro/su_shell/logcat/net/pkg/settings/ui/env…）",
                    )
                    put("onSaturated", "第 5 个并发 shell 请求在 3s 内拿不到槽位就返回 busy=true，绝不排队")
                    put(
                        "onTimeout",
                        "单条命令超过自己的 timeoutMs 后，该槽位被放弃并换新 worker；原命令可能仍在设备上运行，这是放弃等待不是取消",
                    )
                    put("maxAbandonedWorkers", 8)
                    put("onAbandonLimit", "超过 8 个僵死 worker 后拒绝新的 shell 调用，直到进程重启")
                }
                putJsonObject("toolCall") {
                    put("timeoutMs", ToolRegistry.TOOL_TIMEOUT_MS)
                    put("onTimeout", "返回 isError=true 的超时错误；不会终止仍在设备上运行的命令")
                }
                put(
                    "howToReadThis",
                    "32 是连接/请求并行度，4 是 shell 命令并行度，两者不是同一个数；不要把 32 理解为能同时跑 32 条 shell。",
                )
            }
            putJsonObject("capabilities") {
                put("kernelListenTableReadable", kernelTableReadable)
                put("note", "false 表示读不到内核监听表，监听状态改用 getsockname 与自连接探活确认")
            }
            putJsonObject("gateway") {
                put("running", running)
                put("listenAddress", GatewayState.listenAddress.value ?: "")
                put("acceptThreadAlive", acceptAlive)
                put("uptimeSeconds", uptimeSec ?: -1)
                put("lastAcceptAgoSeconds", lastAcceptAgoSec ?: -1)
                put("connectionCount", GatewayState.connectionCount.value)
                put("internalConnections", GatewayState.internalConnectionCount.value)
                put("shellStuck", GatewayState.shellStuckCount.value)
                put(
                    "lastShellStuckAgoSeconds",
                    GatewayState.lastShellStuckElapsedMs.value.takeIf { it > 0 }
                        ?.let { (nowMs - it) / 1000 } ?: -1,
                )
                put("lastAcceptPeer", if (GatewayState.lastAcceptElapsedMs.value > 0) GatewayState.lastPeer.value ?: "" else "")
                put("lastPeer", GatewayState.lastPeer.value ?: "")
                put("httpSelfCheck", GatewayState.httpSelfCheck.value ?: "")
                put("httpBindInfo", GatewayState.httpBindInfo.value ?: "")
            }
            putJsonObject("backend") {
                put("label", GatewayState.backendLabel.value)
                put("detail", GatewayState.backendDetail.value)
            }
            putJsonObject("counters") {
                put("sessions", GatewayState.sessionCount.value)
                put("toolCalls", GatewayState.callCount.value)
            }
            putJsonObject("security") {
                put("tokenConfigured", tokenConfigured)
                put("bindLan", settings?.bindLan ?: false)
                put("port", settings?.port ?: -1)
                put("subnets", buildJsonArray { settings?.subnets?.forEach { add(JsonPrimitive(it)) } })
                put("allowLoopback", settings?.allowLoopback ?: false)
            }
            putJsonObject("app") {
                put("version", BuildConfig.VERSION_NAME)
                put("packageName", BuildConfig.APPLICATION_ID)
                put("android", Build.VERSION.RELEASE)
                put("sdk", Build.VERSION.SDK_INT)
                put("processPid", android.os.Process.myPid())
            }
            putJsonObject("freeze") {
                put("count", freezeCount)
                put("lastGapMilliseconds", GatewayState.lastFreezeGapMs.value)
                put("lastAgoSeconds", freezeAgoSec ?: -1)
            }
            put("recentIssues", buildJsonArray {
                recentIssues.forEach { entry ->
                    add(
                        buildJsonObject {
                            put("time", entry.time)
                            put("level", entry.level.name)
                            put("summary", entry.summary)
                        },
                    )
                }
            })
        }
    }

    /** 可读文本版，`mimir://self` 与工具返回都用它。 */
    suspend fun text(): String = jsonText(build())

    /** 简单 JSON 缩进，避免为一行日志引入额外序列化配置。 */
    fun jsonText(obj: JsonObject): String = obj.toString()
}
