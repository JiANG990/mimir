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
    override val pkg: ToolPackage = ToolPackage.DEBUG
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.CRASH)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("source") {
                put("type", "string")
                put(
                    "description",
                    "崩溃来源：dropbox=持久化崩溃记录（shell 可读），anr=ANR 现场（需 root），" +
                        "tombstone=native 崩溃（需 root），all=全部",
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
        put("required", buildJsonArray { add(JsonPrimitive("source")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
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

    private const val DROPBOX_CMD =
        "dumpsys dropbox --print system_app_crash data_app_crash 2>/dev/null | head -c 131072"

    private const val READ_ANR_CMD =
        "f=\$(ls -t /data/anr 2>/dev/null | head -1); " +
            "if [ -n \"\$f\" ]; then echo \"__ANR__:\$f\"; head -c 65536 \"/data/anr/\$f\"; fi"

    private const val READ_TOMBSTONE_CMD =
        "f=\$(ls -t /data/tombstones 2>/dev/null | head -1); " +
            "if [ -n \"\$f\" ]; then echo \"__TOMB__:\$f\"; head -c 65536 \"/data/tombstones/\$f\"; fi"
}
