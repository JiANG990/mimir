package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.runtime.FreezeGaps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.jiang990.mimir.mcp.stringOrNull

/**
 * `logcat`（core / safe）——读取设备日志（design.md §6.8）。
 *
 * 命令：`logcat -d -t <lines>`，可选 `--pid`。`filter` 在服务端做子串过滤，
 * 避免把整个缓冲区回传给客户端。
 *
 * `lines` 的精确语义：`logcat -t N` 是**按 buffer** 取尾部，默认 buffer 集
 * （main / system / crash）会各自贡献记录，再加上 `--------- beginning of <buffer>`
 * 这类分隔行，所以 `-t N` 的输出物理行数经常大于 N。这里在返回前统一处理：
 * 分隔行从响应里去掉（它们不是日志记录），只保留最后 N 条记录，物理行数保证 <= `lines`；
 * 只要发生过任何裁切（行数裁切、字节预算截断）就置 `truncated:true`。
 *
 * 时间锚点：`since_ms`（epoch 毫秒）或 `since="now"`（本次调用时刻），两者二选一。
 * 优先把时间换算成 logcat 的 `-T` 让设备侧过滤；不同版本对 `-T` 的时间格式支持不同，
 * 依次尝试本地时间串、epoch 秒，仍失败则退化为「读最近 N 行 + 服务端按时间戳过滤」，
 * 全部失败返回 `since_unsupported`，绝不静默忽略锚点。
 */
object LogcatTool : MimirTool {

    override val name: String = "logcat"
    override val description: String = "读取最近 logcat 日志；支持关键字过滤与按 pid 过滤，安全工具"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.SHELL, Cap.LOGCAT)

    /** 单次返回的最大行数（`logcat -t` 能接受的量级，也是 schema 的上限）。 */
    private const val MAX_LINES = 5000
    private const val DEFAULT_LINES = 200

    /** epoch 毫秒上限（2100-01-01），防止传入离谱值把 SimpleDateFormat 撑爆。 */
    private const val MAX_SINCE_MS = 4_102_444_800_000L

    /** 设备不支持 -T 时，服务端按时间戳过滤所读取的有界窗口。 */
    private const val FALLBACK_WINDOW_LINES = 5000

    /** 没有 since 锚点时，用最近 10 分钟作为 frozen_gaps 的重叠窗口。 */
    private const val FROZEN_WINDOW_MS = 10 * 60 * 1000L

    /**
     * `lines` 若出现必须是整数且落在 1..[MAX_LINES]：非法值直接 invalid_arguments。
     *
     * 以前 call 里对 0/-1 走下限、对字符串走默认值，同样是非法输入却得到完全不同的
     * 行数，调用方无法预期；现在统一在签批准令牌之前拒绝，缺省时才用默认值。
     */
    override fun validate(args: JsonObject): String? {
        // 未知参数兜底：本工具 override 了 validate，默认实现不会自动生效。
        rejectUnknownArguments(args)?.let { return it }
        val raw = args["lines"] ?: return null
        val primitive = raw as? JsonPrimitive
            ?: return "lines 需为整数（当前为非标量 JSON 值）"
        if (primitive.isString) {
            return "lines 需为整数（当前为字符串 \"${primitive.content}\"）"
        }
        val lines = primitive.contentOrNull?.toIntOrNull()
            ?: return "lines 需为整数（当前为 ${primitive.content}）"
        if (lines !in 1..MAX_LINES) return "lines 需在 1..$MAX_LINES 之间（当前 $lines）"

        // 时间锚点：since 与 since_ms 互斥；两个都不传就是原来的「读尾部 N 行」。
        val sinceRaw = args["since"]
        if (sinceRaw != null) {
            val primitive = sinceRaw as? JsonPrimitive
                ?: return "invalid_arguments: since 需为字符串 \"now\"（当前为非标量 JSON 值）"
            if (!primitive.isString) return "invalid_arguments: since 需为字符串 \"now\""
            if (primitive.content.trim().lowercase() != "now") {
                return "invalid_arguments: since 只接受 \"now\"（当前为 \"${primitive.content}\"）"
            }
        }
        val sinceMsRaw = args["since_ms"]
        if (sinceMsRaw != null) {
            val primitive = sinceMsRaw as? JsonPrimitive
                ?: return "invalid_arguments: since_ms 需为整数毫秒（当前为非标量 JSON 值）"
            if (primitive.isString) {
                return "invalid_arguments: since_ms 需为整数毫秒（当前为字符串 \"${primitive.content}\"）"
            }
            val ms = primitive.contentOrNull?.toLongOrNull()
                ?: return "invalid_arguments: since_ms 需为整数毫秒（当前为 ${primitive.content}）"
            if (ms !in 0L..MAX_SINCE_MS) {
                return "invalid_arguments: since_ms 需在 0..$MAX_SINCE_MS 之间（epoch 毫秒，当前 $ms）"
            }
        }
        if (sinceRaw != null && sinceMsRaw != null) {
            return "invalid_arguments: since 与 since_ms 只能二选一"
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("lines") {
                put("type", "integer")
                put("description", "返回最近多少行，默认 $DEFAULT_LINES，最大 $MAX_LINES")
                put("minimum", 1)
                put("maximum", MAX_LINES)
                put("default", DEFAULT_LINES)
            }
            putJsonObject("filter") {
                put("type", "string")
                put("description", "可选：只保留包含该子串的行（不区分大小写）")
            }
            putJsonObject("since") {
                put("type", "string")
                put("description",
                    "可选：\"now\" = 只返回本次调用时刻之后写入的日志（最多返回其中最后 lines 条）。内部优先换算成 logcat -T 时间锚点" +
                        "（本地时间串 → epoch 秒 → 服务端按时间戳过滤三级兜底）；与 since_ms 二选一")
                put("enum", buildJsonArray { add(JsonPrimitive("now")) })
            }
            putJsonObject("since_ms") {
                put("type", "integer")
                put("description",
                    "可选：epoch 毫秒（设备时钟的绝对时间，不是相对时长），只返回该时间点之后写入的日志（最多返回其中最后 lines 条）。" +
                        "与 since 二选一；设备不支持 -T 时会读最近 $FALLBACK_WINDOW_LINES 行并在服务端按时间戳过滤")
                put("minimum", 0)
                put("maximum", MAX_SINCE_MS)
            }
            putJsonObject("pid") {
                put("type", "integer")
                put("description", "可选：只读取指定进程的日志，0 表示不限")
                put("minimum", 0)
                put("maximum", 4_194_304)
                put("default", 0)
            }
        }
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val nowMs = System.currentTimeMillis()
        val lines = (args.intOrNull("lines") ?: DEFAULT_LINES).coerceIn(1, MAX_LINES)
        val pid = (args.intOrNull("pid") ?: 0).coerceAtLeast(0)
        val filter = args.stringOrNull("filter")?.trim()?.takeIf { it.isNotEmpty() }

        // frozen_gaps 只取与本次读取窗口重叠的区间；没有 since 时按最近 10 分钟算。
        val sinceRaw = args.stringOrNull("since")?.trim()?.lowercase()
        val sinceMsRaw = args.longOrNull("since_ms")
        if (sinceRaw != null && sinceMsRaw != null) {
            return invalidArguments("since 与 since_ms 只能二选一")
        }
        // since="now"：在进入命令之前取当前 epoch 毫秒，锚定的就是「本次调用时刻」。
        val sinceMs = when {
            sinceRaw == "now" -> System.currentTimeMillis()
            sinceMsRaw != null -> sinceMsRaw
            else -> null
        }
        val pidPart = if (pid > 0) " --pid=$pid" else ""
        var sinceMode = "none"

        var result = if (sinceMs == null) {
            ctx.shell.run("logcat -d -t $lines$pidPart", timeoutMs = 20_000)
        } else {
            // 优先让设备侧的 -T 过滤：不同 Android 版本接受的时间格式不一致，
            // 依次尝试「本地时间串」「epoch 秒」，都失败再退回服务端按时间戳过滤。
            val formatted = formatLogcatTime(sinceMs)
            val primary = ctx.shell.run("logcat -d -T ${quote(formatted)} -t $lines$pidPart", timeoutMs = 20_000)
            sinceMode = "device_T"
            if (!primary.timedOut && primary.exitCode == 0) {
                primary
            } else {
                val epoch = ctx.shell.run("logcat -d -T ${sinceMs / 1000} -t $lines$pidPart", timeoutMs = 20_000)
                if (!epoch.timedOut && epoch.exitCode == 0) {
                    sinceMode = "device_T_epoch"
                    epoch
                } else {
                    val fallback = ctx.shell.run(
                        "logcat -d -t $FALLBACK_WINDOW_LINES$pidPart",
                        timeoutMs = 20_000,
                    )
                    if (fallback.timedOut || fallback.exitCode != 0) {
                        return ToolResult.error(
                            buildJsonObject {
                                put("code", "since_unsupported")
                                put("error", "该设备的 logcat 不接受 -T 时间锚点，服务端过滤兜底也失败")
                                put("stderr", primary.stderr.trim().take(300))
                                put("hint", "去掉 since/since_ms，改用 lines 读取尾部日志")
                                put("since_ms", sinceMs)
                            }.toString(),
                        )
                    }
                    sinceMode = "client_side_filter"
                    fallback
                }
            }
        }

        if (result.timedOut || result.exitCode != 0) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "logcat 执行失败")
                    put("stderr", result.stderr.ifBlank { "exit_code=${result.exitCode}" })
                }.toString(),
            )
        }

        val frozenFrom = sinceMs ?: (nowMs - FROZEN_WINDOW_MS)
        val frozenGaps = FreezeGaps.overlapping(frozenFrom, nowMs)
        var filtered = if (filter == null) {
            result.stdout
        } else {
            result.stdout.lineSequence()
                .filter { it.contains(filter, ignoreCase = true) }
                .joinToString("\n")
        }
        // -T 的两种写法都没被接受时，才在服务端按时间戳过滤；设备侧已过滤时不重复处理。
        if (sinceMs != null && sinceMode == "client_side_filter") {
            filtered = filterSince(filtered, sinceMs)
        }
        if (filtered.isBlank()) {
            return ToolResult.ok(
                buildJsonObject {
                    put("lines_returned", 0)
                    put("truncated", false)
                    put("frozen_gaps", buildJsonArray {
                        frozenGaps.forEach { gap ->
                            add(buildJsonObject {
                                put("from", gap.from)
                                put("to", gap.to)
                                put("gap_ms", gap.gapMs)
                            })
                        }
                    })
                    put(
                        "frozen_note",
                        "frozen_gaps 为本次读取窗口内 watchdog 检出的冻结区间（无重叠时为空数组）；" +
                            "冻结期间内核仍采集日志，但本服务看不到这段时间的实时状态",
                    )
                    if (sinceMs != null) {
                        put("since_ms", sinceMs)
                        put("since_mode", sinceMode)
                        if (sinceRaw == "now") put("since", "now")
                    }
                    put(
                        "log",
                        when {
                            sinceMs != null -> "（该时间点之后没有日志）"
                            filter == null -> "（logcat 无输出）"
                            else -> "（没有匹配 `$filter` 的日志行）"
                        },
                    )
                }.toString(),
            )
        }

        // `-t N` 是按 buffer 取尾部：默认 main/system/crash 三个 buffer 各贡献一段，
        // 段与段之间还有 `--------- beginning of ...` 分隔行。先去掉尾部空行、
        // 识别分隔行，再只保留最后 N 条真正的日志记录，保证 lines_returned <= lines。
        val rawLines = filtered.lines().dropLastWhile { it.isEmpty() }
        val separatorCount = rawLines.count { isBufferSeparator(it) }
        val allLines = rawLines.filterNot { isBufferSeparator(it) }
        val lineCut = allLines.size > lines
        val selected = if (lineCut) allLines.takeLast(lines) else allLines

        if (selected.isEmpty()) {
            return ToolResult.ok(
                buildJsonObject {
                    put("lines_returned", 0)
                    put("scanned_lines", 0)
                    put("truncated", false)
                    if (separatorCount > 0) put("separators_dropped", separatorCount)
                    if (sinceMs != null) {
                        put("since_ms", sinceMs)
                        put("since_mode", sinceMode)
                        if (sinceRaw == "now") put("since", "now")
                    }
                    put(
                        "note",
                        "scanned_lines 是本次读取窗口内实际数到的记录数，不是设备日志总量；" +
                            "缓冲区分隔行不计入 lines",
                    )
                    put("log", "（只有缓冲区分隔行，没有日志记录）")
                }.toString(),
            )
        }

        // 字节预算在行裁切之后再做一层：大响应仍然落盘，响应体只带裁切后的内容。
        val kept = StringBuilder()
        var returned = 0
        for (line in selected) {
            if (kept.length + line.length + 1 > MAX_TEXT_BYTES) break
            kept.append(line).append('\n')
            returned++
        }
        val byteCut = returned < selected.size
        // truncated 只表示「返回的记录数少于本次读到的记录数」（行裁切或字节预算），
        // 缓冲区分隔行不是日志记录，去掉它们不算截断。
        val truncated = lineCut || byteCut
        // full_output_path 保存裁切前的原文（过滤之后、行裁切之前），含分隔行。
        val fullPath = if (truncated) spill(ctx, filtered) else null
        val notes = mutableListOf<String>()
        notes.add("scanned_lines 是本次读取窗口内实际数到的记录数，不是设备日志总量")
        notes.add(
            "frozen_gaps 只含本次读取窗口内 watchdog 检出的冻结区间（无重叠时为空数组）；" +
                "冻结期间内核仍采集日志，但本服务看不到这段时间的实时状态",
        )
        if (separatorCount > 0) {
            notes.add(
                "已去掉 $separatorCount 行 logcat 缓冲区分隔行（--------- beginning of …）；" +
                    "它们不是日志记录，不计入 lines，也不计为截断",
            )
        }
        if (sinceMs != null) {
            when (sinceMode) {
                "client_side_filter" -> notes.add(
                    "设备不支持 -T，本次读取最近 $FALLBACK_WINDOW_LINES 行后在服务端按时间戳过滤" +
                        "（日志量超过该窗口可能漏）",
                )
                "device_T_epoch" -> notes.add("设备以 epoch 秒形式接受 -T 时间锚点")
            }
        }
        val text = buildJsonObject {
            put("lines_returned", returned)
            // 本次读取窗口里实际数到的记录数；不是设备日志总量，note 里已写明。
            put("scanned_lines", allLines.size)
            put("truncated", truncated)
            if (truncated) put("truncated_reason", truncatedReason(lines, lineCut, byteCut, separatorCount))
            if (separatorCount > 0) put("separators_dropped", separatorCount)
            if (sinceMs != null) {
                put("since_ms", sinceMs)
                put("since_mode", sinceMode)
                if (sinceRaw == "now") put("since", "now")
            }
            put("frozen_gaps", buildJsonArray {
                frozenGaps.forEach { gap ->
                    add(buildJsonObject {
                        put("from", gap.from)
                        put("to", gap.to)
                        put("gap_ms", gap.gapMs)
                    })
                }
            })
            put("note", notes.joinToString("；"))
            put("full_output_path", fullPath?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                ?: kotlinx.serialization.json.JsonNull)
            put("log", kept.toString())
        }.toString()
        return ToolResult.ok(text)
    }

    /** `since_ms` 是 epoch 毫秒，避免 int 溢出。 */
    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private fun invalidArguments(message: String): ToolResult = ToolResult.error(
        buildJsonObject {
            put("code", "invalid_arguments")
            put("error", message)
        }.toString(),
    )

    /** epoch 毫秒 → logcat -T 的本地时间格式（用设备本地时区，与日志行时间一致）。 */
    private fun formatLogcatTime(epochMs: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(epochMs))

    /** 参数里有空格，必须整体加引号再交给 shell。 */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** 服务端兜底：只保留时间戳 >= [sinceMs] 的行；解析不出时间的行（分隔行等）丢弃。 */
    private fun filterSince(text: String, sinceMs: Long): String =
        text.lineSequence().filter { line ->
            val ts = parseLogEpochMs(line) ?: return@filter false
            ts >= sinceMs
        }.joinToString("\n")

    /**
     * 解析 logcat 默认 threadtime 行首的 `MM-DD HH:MM:SS.mmm` 为 epoch 毫秒。
     *
     * logcat 不带年份，用设备当前年份补全；跨年（解析结果比 now 还晚一天以上）时回退到上一年。
     */
    private fun parseLogEpochMs(line: String): Long? {
        if (line.length < 18) return null
        val prefix = line.substring(0, 18)
        if (!LOG_TIME_PREFIX.matches(prefix)) return null
        return try {
            val now = System.currentTimeMillis()
            val year = java.text.SimpleDateFormat("yyyy", java.util.Locale.US).format(java.util.Date(now))
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .apply { isLenient = false }
            var parsed = sdf.parse("$year-$prefix")?.time ?: return null
            if (parsed > now + 24 * 60 * 60 * 1000L) {
                parsed = sdf.parse("${year.toInt() - 1}-$prefix")?.time ?: return null
            }
            parsed
        } catch (t: Throwable) {
            null
        }
    }

    private val LOG_TIME_PREFIX = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}$""")

    /** logcat 的缓冲区分隔行：`--------- beginning of main` 等，不是日志记录。 */
    private fun isBufferSeparator(line: String): Boolean =
        line.startsWith("--------- beginning of ")

    private fun truncatedReason(lines: Int, lineCut: Boolean, byteCut: Boolean, separatorCount: Int): String {
        val reasons = mutableListOf<String>()
        if (lineCut) reasons.add("行数超过 lines，只保留最后 $lines 行")
        if (separatorCount > 0) reasons.add("去掉 $separatorCount 条缓冲区分隔行")
        if (byteCut) reasons.add("超过 ${MAX_TEXT_BYTES / 1024} KiB 文本预算")
        return reasons.joinToString("；").ifEmpty { "已裁切" }
    }

    /** 完整日志落盘，返回绝对路径；失败返回 null。 */
    private fun spill(ctx: ToolContext, text: String): String? = try {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.US)
            .format(java.util.Date())
        val file = java.io.File(ctx.appContext.cacheDir, "logcat-$stamp.txt")
        file.writeText(text)
        file.absolutePath
    } catch (t: Throwable) {
        null
    }

    private const val MAX_TEXT_BYTES = 64 * 1024
}
