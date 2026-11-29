package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.privilege.Cap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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
 * 只要发生过任何裁切（行数裁切、去掉分隔行、字节预算截断）就置 `truncated:true`。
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
        val lines = (args.intOrNull("lines") ?: DEFAULT_LINES).coerceIn(1, MAX_LINES)
        val pid = (args.intOrNull("pid") ?: 0).coerceAtLeast(0)
        val filter = args.stringOrNull("filter")?.trim()?.takeIf { it.isNotEmpty() }

        val command = buildString {
            append("logcat -d -t ").append(lines)
            if (pid > 0) append(" --pid=").append(pid)
        }
        val result = ctx.shell.run(command, timeoutMs = 20_000)

        if (result.timedOut || result.exitCode != 0) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "logcat 执行失败")
                    put("stderr", result.stderr.ifBlank { "exit_code=${result.exitCode}" })
                }.toString(),
            )
        }

        val filtered = if (filter == null) {
            result.stdout
        } else {
            result.stdout.lineSequence()
                .filter { it.contains(filter, ignoreCase = true) }
                .joinToString("\n")
        }
        if (filtered.isBlank()) {
            return ToolResult.ok(
                buildJsonObject {
                    put("lines_returned", 0)
                    put("truncated", false)
                    put("log", if (filter == null) "（logcat 无输出）" else "（没有匹配 `$filter` 的日志行）")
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
                    put("total_lines", 0)
                    put("truncated", false)
                    put("separators_dropped", separatorCount)
                    if (separatorCount > 0) {
                        put("note", "缓冲区分隔行（--------- beginning of ...）不计入 lines，已从响应中去掉")
                    }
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
        // 任何形式的裁切都要显式声明：行数裁切、去掉分隔行、字节预算截断。
        // truncated 只表示「返回的行数少于本次读到的记录数」。
        // 去掉 buffer 分隔行不算截断：它们不是日志记录，标成截断会让
        // returned == total 时也报 truncated:true（上一版就是这个错误）。
        val truncated = lineCut || byteCut
        // full_output_path 保存裁切前的原文（过滤之后、行裁切之前），含分隔行。
        val fullPath = if (truncated) spill(ctx, filtered) else null
        val text = buildJsonObject {
            put("lines_returned", returned)
            // 这是本次 logcat 读取窗口里的记录数，不是设备日志总量；命名保留以兼容，
            // 语义写在 note 里，避免调用方当成「全量日志行数」
            put("total_lines", allLines.size)
            put("total_lines_scope", "read_window")
            put("truncated", truncated)
            if (truncated) put("truncated_reason", truncatedReason(lines, lineCut, byteCut, separatorCount))
            if (separatorCount > 0) {
                put("separators_dropped", separatorCount)
                put("note", "已去掉 $separatorCount 行 logcat 缓冲区分隔行（--------- beginning of …），不计入 lines 也不计为截断")
            }
            if (separatorCount > 0) {
                put("note", "缓冲区分隔行（--------- beginning of ...）不计入 lines，已从响应中去掉")
            }
            put("full_output_path", fullPath?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                ?: kotlinx.serialization.json.JsonNull)
            put("log", kept.toString())
        }.toString()
        return ToolResult.ok(text)
    }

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
