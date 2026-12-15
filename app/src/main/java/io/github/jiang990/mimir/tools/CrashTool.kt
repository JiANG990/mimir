package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `crash`（debug / sensitive）——汇总 dropbox / anr / tombstone 崩溃记录（design.md §0.3）。
 *
 * - `dropbox`：`dumpsys dropbox --print system_app_crash data_app_crash`，shell 用户即可读；
 * - `anr`：`/data/anr/` 下最新文件，仅 root 可读，读不到就明确说明需要 root；
 * - `tombstone`：`/data/tombstones/` 下最新文件，同样仅 root 可读。
 *
 * 服务端裁剪：每个条目只保留时间、异常类/原因、堆栈前 40 行，整段输出控制在 8 KiB 以内，
 * 超出预算的条目丢弃并置 `truncated=true`。绝不把 dumpsys 原文整段回传。
 */
object CrashTool : MimirTool {

    override val name: String = "crash"
    override val description: String =
        "汇总崩溃现场：dropbox（持久化崩溃记录，shell 可读）、anr（/data/anr，需 root）、" +
            "tombstone（/data/tombstones，需 root）。每个条目只回时间、异常/原因与堆栈前 40 行，" +
            "总输出不超过 8 KiB，超出会标记 truncated。"
    override val shortDescription: String = "汇总 dropbox、ANR、tombstone 崩溃现场"
    override val pkg: ToolPackage = ToolPackage.DEBUG
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.CRASH)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put(
                    "description",
                    "last（默认）= 最近一次崩溃/ANR 的合并摘要：logcat FATAL EXCEPTION 段、" +
                        "tombstone signal 与 backtrace 前 30 帧、ANR 摘要、设备上下文；" +
                        "list = 按 source 列出历史条目（原行为）。省略 op 时：带了 source 按 list 处理，否则按 last",
                )
                put("enum", buildJsonArray {
                    add(JsonPrimitive("last"))
                    add(JsonPrimitive("list"))
                })
                put("default", "last")
            }
            putJsonObject("source") {
                put("type", "string")
                put(
                    "description",
                    "仅 op=list 使用：dropbox=持久化崩溃记录（shell 可读），anr=ANR 现场（需 root），" +
                        "tombstone=native 崩溃（需 root），all=全部；显式 op=last 时传 source 会被拒绝",
                )
                put("enum", buildJsonArray {
                    listOf("dropbox", "anr", "tombstone", "all").forEach { add(JsonPrimitive(it)) }
                })
            }
            putJsonObject("package") {
                put("type", "string")
                put("description", "可选：只返回正文包含该包名的条目")
            }
            putJsonObject("limit") {
                put("type", "integer")
                put("description", "每个来源最多返回多少条，默认 20，上限 50")
                put("minimum", 1)
                put("maximum", 50)
                put("default", 20)
            }
        }
    }

    /** op 决定返回形态：last 是合并摘要，list 是历史条目列表。 */
    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        // 省略 op 时保持向后兼容：带 source 视为 list，否则视为 last。
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: if (args["source"] != null) "list" else "last"
        if (op !in setOf("last", "list")) {
            return "invalid_arguments: op 非法：$op（可选 last|list）"
        }
        if (op == "last") {
            if (args["source"] != null) {
                return "invalid_arguments: op=last 不接受 source（source 仅 op=list 使用）"
            }
            if (args["limit"] != null) {
                return "invalid_arguments: op=last 不接受 limit（limit 仅 op=list 使用）"
            }
        }
        if (op == "list") {
            val source = args.stringOrNull("source")?.trim()?.lowercase()
            if (source.isNullOrEmpty()) {
                return "invalid_arguments: op=list 需要参数 source（dropbox|anr|tombstone|all）"
            }
            if (source !in SOURCES) {
                return "invalid_arguments: 参数 source 非法：$source，可选 dropbox|anr|tombstone|all"
            }
        }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: if (args["source"] != null) "list" else "last"
        if (op == "last") {
            val pkg = args.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }
            return@withContext lastSummary(ctx, pkg)
        }
        val source = args.stringOrNull("source")?.trim()?.lowercase()
        if (source.isNullOrEmpty()) {
            return@withContext ToolResult.error("缺少参数 source（dropbox|anr|tombstone|all）")
        }
        if (source !in SOURCES) {
            return@withContext ToolResult.error("参数 source 非法：$source，可选 dropbox|anr|tombstone|all")
        }
        val limit = (args.intOrNull("limit") ?: 20).coerceIn(1, 50)
        val pkg = args.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }

        val collected = mutableListOf<CrashEntry>()
        val notes = mutableListOf<String>()

        if (source == "dropbox" || source == "all") {
            val result = ctx.shell.run(DROPBOX_CMD, 20_000)
            if (result.timedOut) notes.add("dumpsys dropbox 超时（20s），结果可能不完整")
            val entries = parseDropbox(result.stdout, limit, pkg)
            if (entries.isEmpty()) {
                notes.add("dropbox 中没有匹配的崩溃记录")
            }
            collected.addAll(entries)
            if (result.stdout.isBlank() && result.stderr.isNotBlank()) {
                notes.add("dropbox 读取失败：${result.stderr.trim().take(200)}")
            }
        }
        if (source == "anr" || source == "all") {
            val result = ctx.shell.run(READ_ANR_CMD, 10_000)
            if (result.stdout.isBlank()) {
                notes.add("读不到 /data/anr（需要 root；当前后端为 ${ctx.backend.level.label}）")
            } else {
                collected.addAll(parseLatestFile(result.stdout, "anr", "__ANR__:", limit, pkg))
            }
        }
        if (source == "tombstone" || source == "all") {
            val result = ctx.shell.run(READ_TOMBSTONE_CMD, 10_000)
            if (result.stdout.isBlank()) {
                notes.add("读不到 /data/tombstones（需要 root；当前后端为 ${ctx.backend.level.label}）")
            } else {
                collected.addAll(parseLatestFile(result.stdout, "tombstone", "__TOMB__:", limit, pkg))
            }
        }

        // 总量预算：估算每条序列化后的字符数，超预算就丢弃并在结果里标记。
        var used = 0
        val kept = mutableListOf<CrashEntry>()
        for (entry in collected) {
            val size = entry.source.length + entry.time.length + entry.exception.length +
                entry.stack.sumOf { it.length } + 64
            if (used + size > ENTRY_CHAR_BUDGET) break
            kept.add(entry)
            used += size
        }
        val truncated = kept.size < collected.size

        val text = buildJsonObject {
            put("source", source)
            put("count", kept.size)
            put("truncated", truncated)
            put("entries", buildJsonArray {
                kept.forEach { entry ->
                    add(buildJsonObject {
                        put("source", entry.source)
                        put("time", entry.time)
                        put("exception", entry.exception)
                        put("stack", buildJsonArray { entry.stack.forEach { line -> add(JsonPrimitive(line)) } })
                    })
                }
            })
            if (notes.isNotEmpty()) {
                put("notes", buildJsonArray { notes.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()
        ToolResult.ok(text)
    }

    // ---------------------------------------------------------------- op=last

    /**
     * `op=last`：最近一次崩溃/ANR 的合并摘要。
     *
     * 只读：logcat 扫最近 [LOGCAT_SCAN_LINES] 行找最后一段 FATAL EXCEPTION（不再按固定行数截断，
     * 一直补到该 pid 的堆栈结束），tombstone 给 signal + 前 [TOMBSTONE_FRAMES] 帧，anr 给摘要，
     * 另附设备上下文。整段受 [MAX_LAST_BYTES] 字节预算约束，触顶时落盘并标 truncated。
     */
    private suspend fun lastSummary(ctx: ToolContext, pkg: String?): ToolResult {
        val notes = mutableListOf<String>()

        // ① logcat FATAL EXCEPTION 段
        val logcat = ctx.shell.run("logcat -d -t $LOGCAT_SCAN_LINES", timeoutMs = 20_000)
        val block = if (logcat.timedOut || logcat.exitCode != 0) {
            notes.add("logcat 读取失败：${logcat.stderr.trim().take(200)}")
            null
        } else {
            findLastFatalBlock(logcat.stdout, pkg)
        }
        if (block == null && !logcat.timedOut && logcat.exitCode == 0) {
            notes.add(
                "logcat 最近 $LOGCAT_SCAN_LINES 行里没有找到" +
                    (pkg?.let { "包 $it 的" } ?: "") + " FATAL EXCEPTION 段（可能已滚出缓冲区，或这次不是 Java 崩溃）",
            )
        }

        // ② tombstone
        val tombRaw = ctx.shell.run(READ_TOMBSTONE_CMD, timeoutMs = 10_000).stdout
        val tombFile = Regex("""__TOMB__:(\S+)""").find(tombRaw)?.groupValues?.getOrNull(1) ?: ""
        if (tombRaw.isBlank()) {
            notes.add("读不到 /data/tombstones（需要 root；当前后端为 ${ctx.backend.level.label}），native 崩溃段不可用")
        }

        // ③ ANR
        val anrRaw = ctx.shell.run(READ_ANR_CMD, timeoutMs = 10_000).stdout
        val anrFile = Regex("""__ANR__:(\S+)""").find(anrRaw)?.groupValues?.getOrNull(1) ?: ""
        if (anrRaw.isBlank()) {
            notes.add("读不到 /data/anr（需要 root；当前后端为 ${ctx.backend.level.label}），ANR 段不可用")
        }

        // ④ 设备/版本/时间上下文
        val contextJson = deviceContext(ctx)

        fun render(lines: List<String>?, truncated: Boolean, path: String?): String {
            val renderedBlock = block?.let { b -> b.copy(lines = lines ?: b.lines) }
            return buildLastJson(
                pkg = pkg,
                block = renderedBlock,
                tombRaw = tombRaw,
                tombFile = tombFile,
                anrRaw = anrRaw,
                anrFile = anrFile,
                contextJson = contextJson,
                notes = notes,
                truncated = truncated,
                path = path,
            )
        }

        val full = render(null, truncated = false, path = null)
        val overBudget = full.length > MAX_LAST_BYTES
        var finalLines = block?.lines
        if (overBudget && block != null) {
            finalLines = takeLinesWithinBudget(block.lines, MAX_LAST_BYTES / 2)
        }
        val path = if (overBudget) spill(ctx, full) else null
        if (overBudget) {
            notes.add("合并摘要超过 ${MAX_LAST_BYTES / 1024} KiB，logcat 堆栈已截断；完整内容见 full_output_path")
        }
        return ToolResult.ok(render(finalLines, truncated = overBudget, path = path))
    }

    private fun buildLastJson(
        pkg: String?,
        block: FatalBlock?,
        tombRaw: String,
        tombFile: String,
        anrRaw: String,
        anrFile: String,
        contextJson: JsonObject,
        notes: List<String>,
        truncated: Boolean,
        path: String?,
    ): String = buildJsonObject {
        put("op", "last")
        if (pkg != null) put("package", pkg)
        putJsonObject("logcat_fatal") {
            put("available", block != null)
            put("source", "logcat -d -t $LOGCAT_SCAN_LINES")
            if (block != null) {
                if (block.pid.isNotEmpty()) put("pid", block.pid)
                put("lines", buildJsonArray { block.lines.forEach { add(JsonPrimitive(it)) } })
            } else {
                put("lines", buildJsonArray { })
            }
        }
        putJsonObject("tombstone") {
            val available = tombRaw.isNotBlank()
            put("available", available)
            put("source", "/data/tombstones（需要 root）")
            if (tombFile.isNotBlank()) put("file", tombFile)
            val signal = signalLineOf(tombRaw)
            if (signal != null) put("signal", signal) else put("signal", kotlinx.serialization.json.JsonNull)
            put("backtrace_frames", buildJsonArray {
                backtraceFrames(tombRaw).forEach { add(JsonPrimitive(it)) }
            })
        }
        putJsonObject("anr") {
            val available = anrRaw.isNotBlank()
            put("available", available)
            put("source", "/data/anr（需要 root）")
            if (anrFile.isNotBlank()) put("file", anrFile)
            put("time", anrTimeOf(anrRaw))
            put("summary", anrSummaryOf(anrRaw).take(600))
        }
        put("context", contextJson)
        put("truncated", truncated)
        put(
            "full_output_path",
            path?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull,
        )
        if (notes.isNotEmpty()) {
            put("notes", buildJsonArray { notes.forEach { add(JsonPrimitive(it)) } })
        }
    }.toString()

    private data class FatalBlock(val pid: String, val lines: List<String>)

    /** logcat 的 threadtime 行：`MM-DD HH:MM:SS.mmm PID TID L TAG: msg`。 */
    private fun pidOfLogLine(line: String): String? {
        if (line.length < 19) return null
        return line.substring(18).trimStart().substringBefore(' ').toIntOrNull()?.toString()
    }

    /**
     * 找最后一段 FATAL EXCEPTION，并按 pid 向上补 `Process:`/`Caused by:`、向下补齐堆栈。
     * 堆栈行不做固定行数截断，长度只受上层字节预算约束。
     */
    private fun findLastFatalBlock(raw: String, pkg: String?): FatalBlock? {
        val lines = raw.lines()
        val candidates = lines.indices.filter { lines[it].contains("FATAL EXCEPTION") }
        for (index in candidates.asReversed()) {
            val pid = pidOfLogLine(lines[index]) ?: ""
            var start = index
            for (back in 1..20) {
                val prevIndex = index - back
                if (prevIndex < 0) break
                val prev = lines[prevIndex]
                if (prev.isBlank()) break
                start = prevIndex
                if (prev.contains("Process:")) break
            }
            var end = index
            while (end + 1 < lines.size) {
                val next = lines[end + 1]
                if (next.isBlank()) break
                val nextPid = pidOfLogLine(next)
                val trimmed = next.trimStart()
                val looksStack = trimmed.startsWith("at ") || trimmed.startsWith("Caused by") ||
                    trimmed.startsWith("... ") || trimmed.startsWith("Suppressed:") ||
                    trimmed.startsWith("| ") || (pid.isNotEmpty() && nextPid == pid)
                if (!looksStack) break
                end++
            }
            val blockLines = lines.subList(start, end + 1)
            val blockText = blockLines.joinToString("\n")
            if (pkg != null && !blockText.contains(pkg)) continue
            return FatalBlock(pid, blockLines)
        }
        return null
    }

    private fun takeLinesWithinBudget(lines: List<String>, budget: Int): List<String> {
        val out = mutableListOf<String>()
        var used = 0
        for (line in lines) {
            val clipped = line.take(MAX_STACK_LINE_CHARS)
            if (used + clipped.length > budget) break
            out.add(clipped)
            used += clipped.length
        }
        return if (out.isEmpty() && lines.isNotEmpty()) listOf(lines.first().take(MAX_STACK_LINE_CHARS)) else out
    }

    private val SIGNAL_PATTERN = Regex("""^signal \d+ .*""")
    private val FRAME_PATTERN = Regex("""^\s*#\d+ .*""")

    private fun signalLineOf(raw: String): String? =
        raw.lines().map { it.trim() }.firstOrNull { SIGNAL_PATTERN.matches(it) }?.take(300)

    private fun backtraceFrames(raw: String): List<String> =
        raw.lines().map { it.trim() }.filter { FRAME_PATTERN.matches(it) }
            .take(TOMBSTONE_FRAMES).map { it.take(MAX_STACK_LINE_CHARS) }

    private fun anrTimeOf(raw: String): String =
        ANR_TIME.find(raw)?.groupValues?.getOrNull(1) ?: ""

    private fun anrSummaryOf(raw: String): String {
        val wanted = listOf("Subject:", "Reason:", "ANR in ", "Abort message:")
        val parts = raw.lines().map { it.trim() }
            .filter { line -> wanted.any { line.contains(it) } }
            .take(6)
        return if (parts.isEmpty()) "" else parts.joinToString("；")
    }

    private suspend fun deviceContext(ctx: ToolContext): JsonObject {
        val props = ctx.shell.run(DEVICE_CONTEXT_CMD, timeoutMs = 8_000).stdout.lines()
        fun propOrNull(index: Int): String? = props.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }
        return buildJsonObject {
            put("model", propOrNull(0) ?: "")
            put("android_version", propOrNull(1) ?: "")
            put("sdk", propOrNull(2) ?: "")
            put("fingerprint", propOrNull(3) ?: "")
            put("collected_at_ms", System.currentTimeMillis())
        }
    }

    private fun spill(ctx: ToolContext, text: String): String? = try {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.US)
            .format(java.util.Date())
        val file = java.io.File(ctx.appContext.cacheDir, "crash-last-$stamp.json")
        file.writeText(text)
        file.absolutePath
    } catch (t: Throwable) {
        null
    }

    private data class CrashEntry(
        val source: String,
        val time: String,
        val exception: String,
        val stack: List<String>,
    )

    /** dumpsys dropbox 的条目头：`2024-05-01 10:00:00 system_app_crash (text, 1234 bytes)`。 */
    private val TIMESTAMP = Regex("""^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}""")

    /** 用来挑「异常类 / 原因」那一行；anr 的 Subject:/Reason: 与 tombstone 的 signal 都覆盖。 */
    private val EXCEPTION_HINT =
        Regex("""(Exception|Error|FATAL EXCEPTION|ANR in|Subject:|Reason:|Abort message:|signal \d+)""")

    private val ANR_TIME = Regex("""at (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})""")
    private val TOMBSTONE_TIME = Regex("""Timestamp: (\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})""")

    /** 逐条切 dropbox 输出；没有时间戳头的旧格式整体当一条。 */
    private fun parseDropbox(raw: String, limit: Int, pkg: String?): List<CrashEntry> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.lines()
        val entries = mutableListOf<CrashEntry>()
        var i = 0
        while (i < lines.size && entries.size < limit) {
            val header = lines[i].trim()
            val match = TIMESTAMP.find(header)
            if (match == null) {
                i++
                continue
            }
            val time = match.value.replace('T', ' ')
            val tag = header.removePrefix(match.value).trim().substringBefore(' ').ifBlank { "crash" }
            i++
            val body = mutableListOf<String>()
            while (i < lines.size && TIMESTAMP.find(lines[i].trim()) == null) {
                body.add(lines[i])
                i++
            }
            if (pkg != null && !body.joinToString("\n").contains(pkg) && !header.contains(pkg)) continue
            entries.add(buildEntry("dropbox", "$tag@$time", body))
        }
        if (entries.isEmpty() && pkg == null) {
            entries.add(buildEntry("dropbox", "", lines))
        }
        return entries
    }

    /** ANR / tombstone：shell 侧已用 marker 标出文件名，正文整体当一条。 */
    private fun parseLatestFile(raw: String, source: String, marker: String, limit: Int, pkg: String?): List<CrashEntry> {
        if (raw.isBlank() || limit < 1) return emptyList()
        val fileName = Regex("""${Regex.escape(marker)}(\S+)""").find(raw)?.groupValues?.getOrNull(1) ?: ""
        if (pkg != null && !raw.contains(pkg)) return emptyList()
        val time = if (source == "anr") {
            ANR_TIME.find(raw)?.groupValues?.getOrNull(1) ?: ""
        } else {
            TOMBSTONE_TIME.find(raw)?.groupValues?.getOrNull(1) ?: ""
        }
        val label = if (fileName.isNotBlank()) "$source:$fileName" else source
        return listOf(buildEntry(source, "$label@$time", raw.lines()))
    }

    /** 从条目正文里抽异常/原因 + 堆栈前 40 行（单条堆栈另有字符预算）。 */
    private fun buildEntry(source: String, time: String, body: List<String>): CrashEntry {
        val trimmed = body.map { it.trim() }.filter { it.isNotEmpty() }
        val exception = trimmed.firstOrNull { EXCEPTION_HINT.containsMatchIn(it) }
            ?: trimmed.firstOrNull() ?: ""
        val stack = mutableListOf<String>()
        var chars = 0
        for (line in trimmed) {
            val looksLikeFrame = line.startsWith("at ") || line.startsWith("Caused by") ||
                line.startsWith("#") || line.startsWith("... ") ||
                line.contains("Exception") || line.contains("Error")
            if (!looksLikeFrame) continue
            val clipped = line.take(MAX_STACK_LINE_CHARS)
            if (chars + clipped.length > STACK_CHAR_BUDGET) break
            stack.add(clipped)
            chars += clipped.length
            if (stack.size >= MAX_STACK_LINES) break
        }
        return CrashEntry(source, time, exception.take(300), stack)
    }

    private val SOURCES = setOf("dropbox", "anr", "tombstone", "all")

    /** 整段输出的安全上限（JSON 文本预算，留出结构开销）。 */
    private const val ENTRY_CHAR_BUDGET = 6_500
    private const val MAX_STACK_LINES = 40
    private const val MAX_STACK_LINE_CHARS = 240

    /** 单条堆栈的字符上限：40 行 × 240 字符会超过 8 KiB，这里再压一道。 */
    private const val STACK_CHAR_BUDGET = 1_200

    /** op=last：logcat 扫描窗口、tombstone 帧数、整段字节预算。 */
    private const val LOGCAT_SCAN_LINES = 4000
    private const val TOMBSTONE_FRAMES = 30
    private const val MAX_LAST_BYTES = 7_000

    private const val DEVICE_CONTEXT_CMD =
        "getprop ro.product.model; getprop ro.build.version.release; " +
            "getprop ro.build.version.sdk; getprop ro.build.fingerprint"

    private const val DROPBOX_CMD =
        "dumpsys dropbox --print system_app_crash data_app_crash 2>/dev/null | head -c 131072"

    private const val READ_ANR_CMD =
        "f=\$(ls -t /data/anr 2>/dev/null | head -1); " +
            "if [ -n \"\$f\" ]; then echo \"__ANR__:\$f\"; head -c 65536 \"/data/anr/\$f\"; fi"

    private const val READ_TOMBSTONE_CMD =
        "f=\$(ls -t /data/tombstones 2>/dev/null | head -1); " +
            "if [ -n \"\$f\" ]; then echo \"__TOMB__:\$f\"; head -c 65536 \"/data/tombstones/\$f\"; fi"
}
