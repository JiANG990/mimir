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

        // 以前直接返回纯文本，超限后既不声明也不落盘；现在与 net conns 同规格。
        val allLines = filtered.lines()
        val budget = MAX_TEXT_BYTES
        val kept = StringBuilder()
        var returned = 0
        for (line in allLines) {
            if (kept.length + line.length + 1 > budget) break
            kept.append(line).append('\n')
            returned++
        }
        val truncated = returned < allLines.size
        val fullPath = if (truncated) spill(ctx, filtered) else null
        val text = buildJsonObject {
            put("lines_returned", returned)
            put("total_lines", allLines.size)
            put("truncated", truncated)
            put("full_output_path", fullPath?.let { kotlinx.serialization.json.JsonPrimitive(it) }
                ?: kotlinx.serialization.json.JsonNull)
            put("log", kept.toString())
        }.toString()
        return ToolResult.ok(text)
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
