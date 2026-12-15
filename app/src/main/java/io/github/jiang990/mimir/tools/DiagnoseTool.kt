package io.github.jiang990.mimir.tools

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import io.github.jiang990.mimir.diag.SelfReport
import io.github.jiang990.mimir.mcp.stringOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest

/**
 * `diagnose`：让 Mimir 陈述自己的运行时状态（监听、accept 线程、计数器、白名单、最近错误）。
 *
 * 不依赖特权后端和外部探针——它就是进程内的一次快照，所以后端挂了也照样能答，
 * 这正是「一个 MCP 服务器自己看不见自己」时最需要的那只眼睛。
 *
 * 可选 `package`：额外给一段外部应用的运行快照（pid/运行时长/线程/RSS/fd/最近告警/ANR/版本）。
 * 全部是只读观测；进程不存在时 `app.present=false` 并说明原因，不把缺数据报成 0。
 */
object DiagnoseTool : MimirTool {
    override val name = "diagnose"
    override val description =
        "读取 Mimir 自身的运行状态：监听地址、accept 线程是否在转、最近一次接入、累计连接/调用、" +
            "后端、白名单与令牌配置、最近错误、进程终止原因（am_kill 归类与冻结记录），" +
            "并给出 ok/degraded 结论与问题列表。可选参数 package：额外观测某个外部应用" +
            "（pid、运行时长、线程数、RSS、fd、最近 WARN/ERROR 日志、ANR 记录、APK 版本与签名）。不需要外部探针。"
    override val shortDescription: String = "查看网关自身运行状态与进程终止原因"
    override val pkg = ToolPackage.CORE
    override val risk = RiskLevel.SAFE
    override val requiredCaps = emptySet<io.github.jiang990.mimir.privilege.Cap>()

    /** 单个观测子项的 shell 超时：任一项超时只影响该项，不拖垮整次快照。 */
    private const val STEP_TIMEOUT_MS = 8_000

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", "不传参数：返回 Mimir 自身状态快照；传 package：额外返回该外部应用的运行快照")
        putJsonObject("properties") {
            putJsonObject("package") {
                put("type", "string")
                put("description", "可选：要观测的外部应用包名（如 com.example.app）；不传则只报 Mimir 自身")
            }
        }
    }

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        if (!args.containsKey("package")) return null
        val raw = args.stringOrNull("package")
            ?: return "invalid_arguments: package 需为字符串"
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "invalid_arguments: package 不能为空白"
        // 包名会拼进只读 shell 命令（pidof/logcat --pid 等），先过统一字符集校验。
        PackageNames.validate(trimmed)?.let { return "invalid_arguments: $it" }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        // 把「进程生命周期」并进自述报告：被厂商电量策略杀掉时没有 crash 日志，
        // run_history 是唯一能区分「进程没了」与「网关卡住」的证据
        val base = kotlinx.serialization.json.Json
            .parseToJsonElement(SelfReport.jsonText(SelfReport.build()))
            .jsonObject
        val packageName = args.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }
        val merged = buildJsonObject {
            base.entries.forEach { entry -> put(entry.key, entry.value) }
            put("run_history", io.github.jiang990.mimir.runtime.RunHistory.summary(ctx.appContext))
            // 「上一次是谁杀的」：freezer 冻结不产生 am_kill，FastClear/o-kill 才有
            put("process_death", ProcessDeathProbe.collect(ctx.shell, ctx.appContext))
            if (packageName != null) put("app", appSnapshot(ctx, packageName))
        }
        return ToolResult.ok(merged.toString())
    }

    // ---- 外部应用快照 ----

    /** 一次只读观测：所有指标都注明来源，缺数据的字段给 null 而不是 0。 */
    private suspend fun appSnapshot(ctx: ToolContext, pkg: String): JsonObject {
        val pidOut = ctx.shell.run("pidof ${quote(pkg)}", STEP_TIMEOUT_MS)
        val pid = pidOut.stdout.trim().lineSequence()
            .map { it.trim() }
            .firstOrNull { it.toIntOrNull() != null }
            ?.toIntOrNull()

        if (pid == null) {
            val reason = when {
                pidOut.timedOut -> "pid_probe_timeout"
                pidOut.exitCode != 0 || pidOut.stderr.isNotBlank() -> "pid_probe_failed"
                else -> "not_running"
            }
            val note = when (reason) {
                "pid_probe_timeout" -> "pidof 超时（${STEP_TIMEOUT_MS}ms），无法确认进程是否存在"
                "pid_probe_failed" ->
                    "pidof 失败：${pidOut.stderr.trim().ifBlank { "exit=${pidOut.exitCode}" }}"
                else -> "未找到该包的运行进程（pidof 无输出）；运行期指标不可用"
            }
            return buildJsonObject {
                put("package", pkg)
                put("present", false)
                put("reason", reason)
                put("pid", JsonNull)
                put("process_elapsed", JsonNull)
                put("thread_count", JsonNull)
                put("rss_kb", JsonNull)
                put("fd_count", JsonNull)
                put("recent_events", JsonNull)
                put("anr", JsonNull)
                put("apk", JsonNull)
                put("note", note)
            }
        }

        val timedOut = mutableListOf<String>()

        // 运行时长：ps -o etime=（elapsed 格式，如 01:23:45）
        val etime = runStep(ctx, "ps -o etime= -p $pid", STEP_TIMEOUT_MS, timedOut, "process_elapsed")
            ?.stdout?.trim()?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()

        // 线程数：/proc/<pid>/task 目录条目数
        val threadCount = runStep(ctx, "ls /proc/$pid/task 2>/dev/null | wc -l", STEP_TIMEOUT_MS, timedOut, "thread_count")
            ?.stdout?.trim()?.toIntOrNull()

        // RSS：/proc/<pid>/status 的 VmRSS（不是 PSS，单位 kB）
        val rssKb = runStep(ctx, "grep VmRSS /proc/$pid/status 2>/dev/null", STEP_TIMEOUT_MS, timedOut, "rss")
            ?.stdout?.let { out ->
                Regex("VmRSS:\\s+(\\d+)\\s+kB").find(out)?.groupValues?.get(1)?.toLongOrNull()
            }

        // fd 数：/proc/<pid>/fd 目录条目数
        val fdCount = runStep(ctx, "ls /proc/$pid/fd 2>/dev/null | wc -l", STEP_TIMEOUT_MS, timedOut, "fd_count")
            ?.stdout?.trim()?.toIntOrNull()

        // 最近 10 条 WARN/ERROR：先按 pid 取尾部 2000 行，再按级别字符过滤、去重、取最后 10 条
        val logcat = runStep(ctx, "logcat -d --pid=$pid -t 2000 2>/dev/null", STEP_TIMEOUT_MS, timedOut, "recent_events")
        val recentEvents = logcat?.stdout?.lineSequence()
            ?.filter { Regex("\\s[WE]\\s").containsMatchIn(it) }
            ?.toList()
            ?.distinct()
            ?.takeLast(10)
            ?.toList()

        // ANR：/data/anr 下是否有引用该包的记录；目录不可读/不存在如实标注
        val anrOut = runStep(
            ctx,
            buildString {
                append("if [ -d /data/anr ]; then ")
                append("if ls /data/anr >/dev/null 2>&1; then echo __READABLE__; ")
                append("grep -ls 'Cmd line: ${pkg}' /data/anr/* 2>/dev/null | head -3; ")
                append("else echo __UNREADABLE__; fi; else echo __NO_DIR__; fi")
            },
            STEP_TIMEOUT_MS,
            timedOut,
            "anr",
        )
        val anr = buildJsonObject {
            val out = anrOut?.stdout.orEmpty()
            when {
                anrOut == null || anrOut.timedOut -> {
                    put("checked", false)
                    put("present", JsonNull)
                    put("note", "ANR 目录检查超时（${STEP_TIMEOUT_MS}ms）")
                }
                out.contains("__NO_DIR__") -> {
                    put("checked", false)
                    put("present", JsonNull)
                    put("note", "/data/anr 不存在或不可访问")
                }
                out.contains("__UNREADABLE__") -> {
                    put("checked", false)
                    put("present", JsonNull)
                    put("note", "/data/anr 目录不可读（当前身份权限不足）")
                }
                else -> {
                    val files = out.lines().map { it.trim() }
                        .filter { it.isNotBlank() && !it.startsWith("__") }
                    put("checked", true)
                    put("present", files.isNotEmpty())
                    putJsonObject("matched_files") {
                        put("source", "/data/anr（grep 'Cmd line: $pkg'）")
                        put("files", buildJsonArray { files.forEach { add(JsonPrimitive(it)) } })
                    }
                }
            }
            put("source", "/data/anr")
        }

        // APK 版本与签名：与 app_info 同源（PackageManager），不依赖 shell，也不改包
        val apk = apkInfo(ctx, pkg)

        return buildJsonObject {
            put("package", pkg)
            put("present", true)
            put("pid", pid)
            if (etime != null) put("process_elapsed", etime) else put("process_elapsed", JsonNull)
            put("process_elapsed_source", "ps -o etime= -p $pid")
            if (threadCount != null) put("thread_count", threadCount) else put("thread_count", JsonNull)
            put("thread_count_source", "/proc/$pid/task 条目数")
            if (rssKb != null) put("rss_kb", rssKb) else put("rss_kb", JsonNull)
            put("rss_source", "/proc/$pid/status 的 VmRSS（kB，不是 PSS）")
            if (fdCount != null) put("fd_count", fdCount) else put("fd_count", JsonNull)
            put("fd_source", "/proc/$pid/fd 条目数")
            if (recentEvents != null) {
                put("recent_events", buildJsonArray { recentEvents.forEach { add(JsonPrimitive(it)) } })
            } else {
                put("recent_events", JsonNull)
            }
            put("recent_events_source", "logcat -d --pid=$pid -t 2000，按 WARN/ERROR 过滤去重后取最后 10 条")
            put("anr", anr)
            put("apk", apk)
            put("timed_out", timedOut.isNotEmpty())
            if (timedOut.isNotEmpty()) {
                put("timed_out_items", buildJsonArray { timedOut.distinct().forEach { add(JsonPrimitive(it)) } })
                put("note", "以下子项超时（${STEP_TIMEOUT_MS}ms），对应字段为 null：${timedOut.distinct().joinToString(",")}")
            }
        }
    }

    /** 执行单个观测子项；超时记录到 [timedOut]，返回 null（字段置 null），不影响其它子项。 */
    private suspend fun runStep(
        ctx: ToolContext,
        cmd: String,
        timeoutMs: Int,
        timedOut: MutableList<String>,
        name: String,
    ) = ctx.shell.run(cmd, timeoutMs).also { if (it.timedOut) timedOut += name }

    @Suppress("DEPRECATION")
    private fun apkInfo(ctx: ToolContext, pkg: String): JsonObject = try {
        val pm = ctx.appContext.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info: PackageInfo = pm.getPackageInfo(pkg, flags)
        buildJsonObject {
            if (info.versionName != null) put("version_name", info.versionName) else put("version_name", JsonNull)
            put(
                "version_code",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    info.versionCode.toLong()
                },
            )
            val sourceDir = info.applicationInfo?.sourceDir
            if (sourceDir != null) put("apk_path", sourceDir) else put("apk_path", JsonNull)
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners ?: emptyArray()
            } else {
                info.signatures ?: emptyArray()
            }
            putJsonObject("signature_sha256") {
                put("source", "PackageManager 签名证书 SHA-256（与 app_info 同源）")
                put("values", buildJsonArray {
                    signatures.forEach { sig ->
                        val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                        add(JsonPrimitive(digest.joinToString(":") { "%02x".format(it) }))
                    }
                })
            }
        }
    } catch (t: Throwable) {
        buildJsonObject {
            put("error", "读取包信息失败：${t.message ?: t.javaClass.simpleName}")
            put("source", "PackageManager")
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
