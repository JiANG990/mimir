package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.round

/**
 * `perf`（debug / sensitive）——mem / gfx / cpu / threads 性能摘要（design.md §0.3）。
 *
 * - `mem`：`dumpsys meminfo <pkg>`，只回 PSS / Java / Native / Graphics 几个关键数字；
 * - `gfx`：`dumpsys gfxinfo <pkg>`，只回 Total frames / Janky frames 两行（framestats 太重，不用）；
 * - `cpu`：采样两次 `/proc/<pid>/stat`（utime+stime）由 Kotlin 侧算增量，不依赖 top 输出格式；
 * - `threads`：读 `/proc/<pid>/task/<tid>/comm` 列线程名（不用 kill -3，避免往 logcat 灌线程栈）。
 *
 * 所有输出服务端裁剪，总长度控制在 8 KiB 以内。
 */
object PerfTool : MimirTool {

    override val name: String = "perf"
    override val description: String =
        "性能采样：mem=PSS/Java/Native/Graphics 关键数字，gfx=总帧数/掉帧数与掉帧率，" +
            "cpu=两次 /proc/<pid>/stat 增量算出的占用率与线程数，threads=线程名列表。" +
            "全部服务端裁剪，输出不超过 8 KiB。"
    override val shortDescription: String = "采样内存、帧率、CPU 占用与线程信息"
    override val pkg: ToolPackage = ToolPackage.DEBUG
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.PERF)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("target") {
                put("type", "string")
                put("description", "采样目标：mem=内存摘要，gfx=掉帧统计，cpu=CPU 占用，threads=线程列表")
                put("enum", buildJsonArray {
                    listOf("mem", "gfx", "cpu", "threads").forEach { add(JsonPrimitive(it)) }
                })
            }
            putJsonObject("package") {
                put("type", "string")
                put("description", "目标应用包名（必填）")
            }
            putJsonObject("duration_ms") {
                put("type", "integer")
                put("description", "cpu 采样的两次读取间隔，默认 3000，范围 200–8000")
                put("minimum", 200)
                put("maximum", 8000)
                put("default", 3000)
            }
        }
        put("required", buildJsonArray {
            add(JsonPrimitive("target"))
            add(JsonPrimitive("package"))
        })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val target = args.stringOrNull("target")?.trim()?.lowercase()
        if (target.isNullOrEmpty()) {
            return@withContext ToolResult.error("缺少参数 target（mem|gfx|cpu|threads）")
        }
        if (target !in TARGETS) {
            return@withContext ToolResult.error("参数 target 非法：$target，可选 mem|gfx|cpu|threads")
        }
        val pkgName = args.stringOrNull("package")?.trim()
        if (pkgName.isNullOrEmpty()) return@withContext ToolResult.error("缺少参数 package")
        if (!PACKAGE_PATTERN.matches(pkgName)) {
            return@withContext ToolResult.error("参数 package 非法：$pkgName")
        }
        val durationMs = (args.intOrNull("duration_ms") ?: 3_000).coerceIn(200, 8_000)

        when (target) {
            "mem" -> memInfo(ctx, pkgName)
            "gfx" -> gfxInfo(ctx, pkgName)
            "cpu" -> cpuUsage(ctx, pkgName, durationMs)
            else -> threadList(ctx, pkgName)
        }
    }

    // ---- mem ----

    private suspend fun memInfo(ctx: ToolContext, pkgName: String): ToolResult {
        val result = ctx.shell.run("dumpsys meminfo $pkgName", 15_000)
        if (result.timedOut) return ToolResult.error("dumpsys meminfo 超时（15s）")
        if (result.stdout.isBlank()) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "dumpsys meminfo 无输出")
                    put("stderr", result.stderr.trim().take(300))
                }.toString(),
            )
        }
        val lines = result.stdout.lines()
        val pid = Regex("""\*\* MEMINFO in pid (\d+)""").find(result.stdout)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val total = lines.firstOrNull { it.trim().startsWith("TOTAL:") }?.let { intAfter(it, "TOTAL:") }
        val java = lines.firstOrNull { it.contains("Java Heap:") }?.let { intAfter(it, "Java Heap:") }
        val native = lines.firstOrNull { it.contains("Native Heap:") }?.let { intAfter(it, "Native Heap:") }
        val graphics = lines.firstOrNull { it.contains("Graphics:") || it.contains("GL mtrack") }
            ?.let { intAfter(it, if (it.contains("Graphics:")) "Graphics:" else "GL mtrack") }

        val text = buildJsonObject {
            put("target", "mem")
            put("package", pkgName)
            if (pid != null) put("pid", pid)
            putJsonObject("kb") {
                if (total != null) put("pss", total)
                if (java != null) put("java", java)
                if (native != null) put("native", native)
                if (graphics != null) put("graphics", graphics)
            }
            put("note", "数值单位 KB，取自 dumpsys meminfo 汇总行；缺字段表示当前系统版本没有该行")
        }.toString()
        return ToolResult.ok(text)
    }

    /** 取标签之后第一个独立数字（dumpsys 的行内数字都按列对齐）。 */
    private fun intAfter(line: String, label: String): Int? {
        val idx = line.indexOf(label)
        if (idx < 0) return null
        return Regex("""\d+""").find(line.substring(idx + label.length))?.value?.toIntOrNull()
    }

    // ---- gfx ----

    private suspend fun gfxInfo(ctx: ToolContext, pkgName: String): ToolResult {
        val result = ctx.shell.run("dumpsys gfxinfo $pkgName", 15_000)
        if (result.timedOut) return ToolResult.error("dumpsys gfxinfo 超时（15s）")
        if (result.stdout.isBlank()) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "dumpsys gfxinfo 无输出（应用可能从未绘制过）")
                    put("stderr", result.stderr.trim().take(300))
                }.toString(),
            )
        }
        val totalFrames = Regex("""Total frames rendered:\s*(\d+)""")
            .find(result.stdout)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val jankyMatch = Regex("""Janky frames(?: \(legacy\))?:\s*(\d+)\s*\((\d+(?:\.\d+)?)%\)""")
            .find(result.stdout)
        val jankyFrames = jankyMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val jankyPercent = jankyMatch?.groupValues?.getOrNull(2)?.toDoubleOrNull()

        val text = buildJsonObject {
            put("target", "gfx")
            put("package", pkgName)
            if (totalFrames != null) put("total_frames", totalFrames)
            if (jankyFrames != null) put("janky_frames", jankyFrames)
            if (jankyPercent != null) put("janky_percent", jankyPercent)
            put("note", "只取 dumpsys gfxinfo 的汇总两行；用 framestats 会输出几 MB，不在此工具范围内")
        }.toString()
        return ToolResult.ok(text)
    }

    // ---- cpu ----

    private suspend fun cpuUsage(ctx: ToolContext, pkgName: String, durationMs: Int): ToolResult {
        val pid = resolvePid(ctx, pkgName)
            ?: return ToolResult.error("找不到包 $pkgName 的运行进程（pidof 无结果，应用可能未启动）")
        val first = readStat(ctx, pid)
            ?: return ToolResult.error("读不到 /proc/$pid/stat（进程可能已退出或权限不足）")
        delay(durationMs.toLong())
        val second = readStat(ctx, pid)
            ?: return ToolResult.error("进程 $pid 在采样期间退出")

        val tickDelta = (second.utime - first.utime) + (second.stime - first.stime)
        val seconds = durationMs / 1000.0
        // USER_HZ 在 Android 上固定为 100。
        val cpuPercent = tickDelta / 100.0 / seconds * 100.0

        val text = buildJsonObject {
            put("target", "cpu")
            put("package", pkgName)
            put("pid", pid)
            put("duration_ms", durationMs)
            put("cpu_pct", round(cpuPercent * 10) / 10)
            put("threads", second.threads)
            put("utime_ticks", second.utime)
            put("stime_ticks", second.stime)
            put("note", "cpu_pct 为单核占比（100=占满一个核），由两次 /proc/<pid>/stat 的 utime+stime 增量算出")
        }.toString()
        return ToolResult.ok(text)
    }

    private suspend fun resolvePid(ctx: ToolContext, pkgName: String): Int? {
        val result = ctx.shell.run("pidof $pkgName", 5_000)
        return result.stdout.trim().split(Regex("""\s+""")).firstOrNull()?.toIntOrNull()
    }

    private data class StatSample(val utime: Long, val stime: Long, val threads: Int)

    private suspend fun readStat(ctx: ToolContext, pid: Int): StatSample? {
        val result = ctx.shell.run("cat /proc/$pid/stat", 5_000)
        return parseStat(result.stdout)
    }

    /** `/proc/<pid>/stat`：comm 里可能有空格和括号，先截到最后一个 `)` 再按字段取。 */
    private fun parseStat(raw: String): StatSample? {
        val close = raw.lastIndexOf(')')
        if (close < 0) return null
        val rest = raw.substring(close + 1).trim().split(Regex("""\s+"""))
        // rest[0] 对应 stat 的第 3 个字段 state，故第 14/15 个字段分别是 rest[11]/rest[12]。
        val utime = rest.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = rest.getOrNull(12)?.toLongOrNull() ?: return null
        val threads = rest.getOrNull(17)?.toIntOrNull() ?: 0
        return StatSample(utime, stime, threads)
    }

    // ---- threads ----

    private suspend fun threadList(ctx: ToolContext, pkgName: String): ToolResult {
        val pid = resolvePid(ctx, pkgName)
            ?: return ToolResult.error("找不到包 $pkgName 的运行进程（pidof 无结果，应用可能未启动）")
        val result = ctx.shell.run("grep -H . /proc/$pid/task/*/comm 2>/dev/null | head -120", 8_000)
        if (result.stdout.isBlank()) {
            return ToolResult.error("读不到 /proc/$pid/task/*/comm（进程可能已退出或权限不足）")
        }
        val threads = result.stdout.lines().mapNotNull { parseThreadLine(it) }
        val clipped = mutableListOf<Pair<Int, String>>()
        var used = 0
        for (thread in threads) {
            val size = 12 + thread.second.length
            if (used + size > THREAD_CHAR_BUDGET) break
            clipped.add(thread)
            used += size
        }
        val text = buildJsonObject {
            put("target", "threads")
            put("package", pkgName)
            put("pid", pid)
            put("count", clipped.size)
            put("truncated", clipped.size < threads.size)
            put("threads", buildJsonArray {
                clipped.forEach { (tid, name) ->
                    add(buildJsonObject {
                        put("tid", tid)
                        put("name", name)
                    })
                }
            })
        }.toString()
        return ToolResult.ok(text)
    }

    /** grep 输出形如 `/proc/123/task/456/comm:线程名`。 */
    private fun parseThreadLine(line: String): Pair<Int, String>? {
        val idx = line.indexOf(':')
        if (idx <= 0) return null
        val path = line.substring(0, idx)
        val name = line.substring(idx + 1).trim().take(40)
        val tid = path.substringAfterLast("/task/").substringBefore('/').toIntOrNull() ?: return null
        return tid to name.ifBlank { "?" }
    }

    private val TARGETS = setOf("mem", "gfx", "cpu", "threads")
    private val PACKAGE_PATTERN = Regex("""[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+""")
    private const val THREAD_CHAR_BUDGET = 6_500
}
