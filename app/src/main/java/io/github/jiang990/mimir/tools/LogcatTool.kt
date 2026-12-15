package io.github.jiang990.mimir.tools

import android.util.Base64
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.ShellResult
import io.github.jiang990.mimir.runtime.FreezeGaps
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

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
 *
 * 增量读取：`cursor` 只接受本工具 `next_cursor` 产出的不透明串。游标里绑定
 * 「读取时的设备时钟毫秒 + 锚点行时间戳 + 锚点行内容摘要」，读取时在本次抓取窗口里
 * 校验锚点行是否还在；校验不到就返回 `cursor_expired`，不会把最新日志当作增量。
 *
 * 其它两条支路：`level` 统一用 `-d` 抓取后在服务端按行首级别字符过滤（不走 `logcat -s`，
 * 它可能进新会话或阻塞），解析不出级别的行按未知级别原样保留；`op=crashes` 在窗口内
 * 聚合 `FATAL EXCEPTION` 与 `ANR in` 段落。
 */
object LogcatTool : MimirTool {

    override val name: String = "logcat"
    override val description: String =
        "读取最近 logcat 日志；支持关键字 / 级别 / 按 pid 过滤、游标增量读取与崩溃聚合，安全工具"
    override val shortDescription: String = "读取最近日志，支持过滤、游标增量与崩溃聚合"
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

    private const val OP_READ = "read"
    private const val OP_CRASHES = "crashes"

    /** 游标读取时一次抓取的行数上限；锚点落在这个窗口之外就判定为已被覆盖。 */
    private const val CURSOR_WINDOW_LINES = 20_000

    /** 游标锚点摘要（SHA-256 前 8 字节的十六进制）长度。 */
    private const val CURSOR_DIGEST_LEN = 16
    private const val CURSOR_TAG = "1"
    private val CURSOR_DIGEST_RE = Regex("""^[0-9a-f]{16}$""")

    /** op=crashes 的聚合上限与每段堆栈的帧数。 */
    private const val MAX_CRASH_GROUPS = 20
    private const val CRASH_FRAMES = 3
    private const val CRASH_SEGMENT_MAX_LINES = 400
    private const val CRASH_MIN_WINDOW_LINES = 2000
    private const val FATAL_MARKER = "FATAL EXCEPTION"
    private const val ANR_MARKER = "ANR in "

    private const val CLIENT_SIDE_FILTER = "client_side_filter"

    /** logcat 支持的级别字符；level 参数只在这些字符里取值。 */
    private val LEVEL_CHARS = setOf('V', 'D', 'I', 'W', 'E', 'F', 'A', 'S')
    private const val LEVEL_ALLOWED = "V/D/I/W/E/F/A/S"

    /**
     * 非法参数一律在签发批准令牌之前拒绝：
     * `lines` 必须是 1..[MAX_LINES] 的整数；`since` 与 `since_ms` 互斥，`cursor` 又与两者互斥；
     * `op` 只接受 read / crashes；`level` 只接受已知级别字符；
     * `op=crashes` 下 filter / level / cursor 都不生效，直接报错。
     */
    override fun validate(args: JsonObject): String? {
        // 未知参数兜底：本工具 override 了 validate，默认实现不会自动生效。
        rejectUnknownArguments(args)?.let { return it }

        val opRaw = args["op"]
        var op = OP_READ
        if (opRaw != null) {
            val primitive = opRaw as? JsonPrimitive
                ?: return "invalid_arguments: op 需为字符串（当前为非标量 JSON 值）"
            if (!primitive.isString) return "invalid_arguments: op 需为字符串 \"$OP_READ\" 或 \"$OP_CRASHES\""
            op = primitive.content.trim().lowercase()
            if (op != OP_READ && op != OP_CRASHES) {
                return "invalid_arguments: op 只接受 \"$OP_READ\" 或 \"$OP_CRASHES\"（当前为 \"${primitive.content}\"）"
            }
        }

        val raw = args["lines"]
        if (raw != null) {
            val primitive = raw as? JsonPrimitive
                ?: return "lines 需为整数（当前为非标量 JSON 值）"
            if (primitive.isString) {
                return "lines 需为整数（当前为字符串 \"${primitive.content}\"）"
            }
            val lines = primitive.contentOrNull?.toIntOrNull()
                ?: return "lines 需为整数（当前为 ${primitive.content}）"
            if (lines !in 1..MAX_LINES) return "lines 需在 1..$MAX_LINES 之间（当前 $lines）"
        }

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

        // level：只接受已知级别字符，逗号 / 空格分隔，如 "W,E"。
        val levelRaw = args["level"]
        if (levelRaw != null) {
            val primitive = levelRaw as? JsonPrimitive
                ?: return "invalid_arguments: level 需为字符串，如 \"W,E\"（当前为非标量 JSON 值）"
            if (!primitive.isString) return "invalid_arguments: level 需为字符串，如 \"W,E\""
            val tokens = primitive.content.trim()
                .split(',', ' ', '/')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
            if (tokens.isEmpty()) {
                return "invalid_arguments: level 不能为空，需至少一个级别字符，如 \"W,E\""
            }
            val bad = tokens.firstOrNull { it.length != 1 || it[0] !in LEVEL_CHARS }
            if (bad != null) {
                return "invalid_arguments: level 只接受 $LEVEL_ALLOWED 中的级别字符（不支持 \"$bad\"）"
            }
        }

        // cursor：必须是本工具产出的可解析游标；与 since / since_ms 互斥，只服务 op=read。
        val cursorRaw = args["cursor"]
        if (cursorRaw != null) {
            val primitive = cursorRaw as? JsonPrimitive
                ?: return "invalid_arguments: cursor 需为字符串（当前为非标量 JSON 值）"
            if (!primitive.isString) return "invalid_arguments: cursor 需为字符串"
            val decoded = decodeCursor(primitive.content)
                ?: return "invalid_arguments: cursor 无法解析（只接受本工具 next_cursor 返回的字符串）"
            if (decoded.epochMs !in 0L..MAX_SINCE_MS || decoded.anchorTsMs !in -1L..MAX_SINCE_MS) {
                return "invalid_arguments: cursor 内的时间戳超出范围"
            }
            if (sinceRaw != null || sinceMsRaw != null) {
                return "invalid_arguments: cursor 与 since/since_ms 只能二选一"
            }
            if (op == OP_CRASHES) {
                return "invalid_arguments: cursor 只用于 op=read，不能与 op=crashes 同时使用"
            }
        }

        if (op == OP_CRASHES) {
            if (args["filter"] != null) {
                return "invalid_arguments: op=crashes 不支持 filter（会拆断异常段落）；去掉 filter 或改用 op=read"
            }
            if (args["level"] != null) {
                return "invalid_arguments: op=crashes 不支持 level（按异常段聚合，不做级别过滤）；去掉 level 或改用 op=read"
            }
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
                put("description", "可选：只保留包含该子串的行（不区分大小写）；只作用于 op=read")
            }
            putJsonObject("level") {
                put("type", "string")
                put("description",
                    "可选：按行首级别字符过滤，逗号 / 空格分隔，如 \"W,E\"；可用字符为 $LEVEL_ALLOWED。" +
                        "统一先用 -d 抓取再在服务端过滤（不使用 logcat -s，避免进新会话或阻塞）；" +
                        "解析不出级别字符的行（如多行消息的续行）按未知级别原样保留，条数写在 note 里；只作用于 op=read")
            }
            putJsonObject("cursor") {
                put("type", "string")
                put("description",
                    "可选：上一次返回的 next_cursor，只返回该位置之后的新增行。游标绑定读取时的设备时钟毫秒与一条可校验的锚点行" +
                        "（时间戳 + 内容摘要）；锚点行已不在抓取窗口内时返回 code=cursor_expired，不会把最新日志当作增量返回。" +
                        "与 since/since_ms 互斥，可与 lines/filter/level 组合；只作用于 op=read")
            }
            putJsonObject("op") {
                put("type", "string")
                put("description",
                    "可选：read（默认）= 逐行返回日志；crashes = 在本次窗口内解析 FATAL EXCEPTION 与 ANR in，" +
                        "按「异常类 + 前 $CRASH_FRAMES 个堆栈帧」聚合去重、按 count 倒序、最多 $MAX_CRASH_GROUPS 项。" +
                        "op=crashes 不支持 filter / level / cursor")
                put("enum", buildJsonArray {
                    add(JsonPrimitive(OP_READ))
                    add(JsonPrimitive(OP_CRASHES))
                })
            }
            putJsonObject("since") {
                put("type", "string")
                put("description",
                    "可选：\"now\" = 只返回本次调用时刻之后写入的日志（最多返回其中最后 lines 条）。内部优先换算成 logcat -T 时间锚点" +
                        "（本地时间串 → epoch 秒 → 服务端按时间戳过滤三级兜底）；与 since_ms、cursor 互斥")
                put("enum", buildJsonArray { add(JsonPrimitive("now")) })
            }
            putJsonObject("since_ms") {
                put("type", "integer")
                put("description",
                    "可选：epoch 毫秒（设备时钟的绝对时间，不是相对时长），只返回该时间点之后写入的日志（最多返回其中最后 lines 条）。" +
                        "与 since、cursor 互斥；设备不支持 -T 时会读最近 $FALLBACK_WINDOW_LINES 行并在服务端按时间戳过滤")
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
        val op = (args.stringOrNull("op") ?: OP_READ).trim().lowercase()
        val lines = (args.intOrNull("lines") ?: DEFAULT_LINES).coerceIn(1, MAX_LINES)
        val pid = (args.intOrNull("pid") ?: 0).coerceAtLeast(0)
        val filter = args.stringOrNull("filter")?.trim()?.takeIf { it.isNotEmpty() }
        val levelArg = args.stringOrNull("level")
        val levels: Set<Char>? = if (levelArg != null) {
            val tokens = levelArg.trim()
                .split(',', ' ', '/')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
            if (tokens.isEmpty()) {
                return invalidArguments("level 不能为空，需至少一个级别字符，如 \"W,E\"")
            }
            val bad = tokens.firstOrNull { it.length != 1 || it[0] !in LEVEL_CHARS }
            if (bad != null) {
                return invalidArguments("level 只接受 $LEVEL_ALLOWED 中的级别字符（不支持 \"$bad\"）")
            }
            tokens.map { it[0] }.toSet()
        } else {
            null
        }

        val cursorArg = args.stringOrNull("cursor")
        val cursorRaw = cursorArg
        val cur: LogCursor? = if (cursorArg != null) {
            decodeCursor(cursorArg)
                ?: return invalidArguments("cursor 无法解析（只接受本工具 next_cursor 返回的字符串）")
        } else {
            null
        }

        // frozen_gaps 只取与本次读取窗口重叠的区间；没有时间锚点时按最近 10 分钟算。
        val sinceRaw = args.stringOrNull("since")?.trim()?.lowercase()
        val sinceMsRaw = args.longOrNull("since_ms")
        if (sinceRaw != null && sinceMsRaw != null) {
            return invalidArguments("since 与 since_ms 只能二选一")
        }
        if (cur != null && (sinceRaw != null || sinceMsRaw != null)) {
            return invalidArguments("cursor 与 since/since_ms 只能二选一")
        }
        if (op != OP_READ && op != OP_CRASHES) {
            return invalidArguments("op 只接受 \"$OP_READ\" 或 \"$OP_CRASHES\"（当前 \"$op\"）")
        }
        if (op == OP_CRASHES) {
            if (cur != null) return invalidArguments("cursor 只用于 op=read，不能与 op=crashes 同时使用")
            if (filter != null) {
                return invalidArguments("op=crashes 不支持 filter（会拆断异常段落）；去掉 filter 或改用 op=read")
            }
            if (levels != null) {
                return invalidArguments("op=crashes 不支持 level（按异常段聚合，不做级别过滤）；去掉 level 或改用 op=read")
            }
        }
        // since="now"：在进入命令之前取当前 epoch 毫秒，锚定的就是「本次调用时刻」。
        val sinceMs = when {
            sinceRaw == "now" -> System.currentTimeMillis()
            sinceMsRaw != null -> sinceMsRaw
            else -> null
        }
        val pidPart = if (pid > 0) " --pid=$pid" else ""
        if (op == OP_CRASHES) {
            return crashes(ctx, sinceMs, sinceRaw == "now", lines, pidPart)
        }

        val frozenFrom = sinceMs ?: cur?.anchorTsMs?.takeIf { it >= 0 } ?: (nowMs - FROZEN_WINDOW_MS)
        val frozenGaps = FreezeGaps.overlapping(frozenFrom, nowMs)
        val cursorNotes = mutableListOf<String>()

        var sinceMode = "none"
        var text: String
        if (cur != null) {
            // 游标读取：先按锚点时间（退一秒防边界）取窗口，再在窗口里校验锚点行。
            val fetched = fetchFromCursor(ctx, cur, pidPart)
            fetched.error?.let { return it }
            val shell = fetched.shell
            if (shell.timedOut || shell.exitCode != 0) return logcatFailed(shell)
            sinceMode = fetched.mode
            val records = shell.stdout.lineSequence()
                .map { it.trimEnd('\r') }
                .filterNot { isBufferSeparator(it) }
                .toList()
            val anchorIndex = records.indexOfFirst { line ->
                digestOf(line) == cur.digest &&
                    (cur.anchorTsMs < 0 || parseLogEpochMs(line) == cur.anchorTsMs)
            }
            if (anchorIndex < 0) {
                return cursorExpired(records, fetched.mode)
            }
            text = records.drop(anchorIndex + 1).joinToString("\n")
            cursorNotes.add(
                "cursor 模式下本次读取窗口 = 锚点行之后的部分（锚点行位于抓取窗口第 ${anchorIndex + 1} 条，" +
                    "共 ${records.size} 条），scanned_lines 也只统计锚点行之后的行",
            )
            if (filter != null) {
                text = text.lineSequence().filter { it.contains(filter, ignoreCase = true) }.joinToString("\n")
            }
        } else {
            val fetched = fetchWindow(ctx, sinceMs, lines, pidPart)
            fetched.error?.let { return it }
            val shell = fetched.shell
            if (shell.timedOut || shell.exitCode != 0) return logcatFailed(shell)
            sinceMode = fetched.mode
            text = shell.stdout
            if (filter != null) {
                text = text.lineSequence()
                    .filter { it.contains(filter, ignoreCase = true) }
                    .joinToString("\n")
            }
            // -T 的两种写法都没被接受时，才在服务端按时间戳过滤；设备侧已过滤时不重复处理。
            if (sinceMs != null && sinceMode == CLIENT_SIDE_FILTER) {
                text = filterSince(text, sinceMs)
            }
        }

        // level 过滤：设备侧不用 -s（可能进新会话 / 阻塞），这里统一在服务端按行首级别字符过滤。
        var levelUnknown = 0
        if (levels != null) {
            text = text.lineSequence().filter { line ->
                if (isBufferSeparator(line)) return@filter true
                val lv = levelOf(line)
                if (lv == null) {
                    levelUnknown++
                    true
                } else {
                    lv in levels
                }
            }.joinToString("\n")
        }
        val levelList = levels?.sorted()?.joinToString(",")
        val levelNote = when {
            levels == null -> null
            levelUnknown > 0 ->
                "level 过滤在服务端按行首级别字符执行（保留 $levelList）；有 $levelUnknown 行解析不出级别字符，" +
                    "已按未知级别原样保留"
            else ->
                "level 过滤在服务端按行首级别字符执行（保留 $levelList）；本次窗口内没有解析不出级别的行"
        }
        val emptyMessage = when {
            levels != null && filter != null -> "（没有同时匹配 `$filter` 与 level $levelList 的日志行）"
            levels != null -> "（没有级别为 $levelList 的日志行，解析不出级别的行同样会原样保留）"
            filter != null -> "（没有匹配 `$filter` 的日志行）"
            cur != null -> "（游标位置之后没有新增日志）"
            sinceMs != null -> "（该时间点之后没有日志）"
            else -> "（logcat 无输出）"
        }

        if (text.isBlank()) {
            val emptyNotes = mutableListOf<String>()
            emptyNotes.add(
                "frozen_gaps 为本次读取窗口内 watchdog 检出的冻结区间（无重叠时为空数组）；" +
                    "冻结期间内核仍采集日志，但本服务看不到这段时间的实时状态",
            )
            emptyNotes.addAll(cursorNotes)
            levelNote?.let { emptyNotes.add(it) }
            if (cur != null) emptyNotes.add("本次没有返回任何行，next_cursor 与输入的 cursor 相同（位置未推进）")
            return ToolResult.ok(
                buildJsonObject {
                    put("lines_returned", 0)
                    put("truncated", false)
                    put("cursor", cursorRaw?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("next_cursor", cursorRaw?.let { JsonPrimitive(it) } ?: JsonNull)
                    if (cur != null) put("cursor_mode", sinceMode)
                    put("frozen_gaps", buildJsonArray {
                        frozenGaps.forEach { gap ->
                            add(buildJsonObject {
                                put("from", gap.from)
                                put("to", gap.to)
                                put("gap_ms", gap.gapMs)
                            })
                        }
                    })
                    if (sinceMs != null) {
                        put("since_ms", sinceMs)
                        put("since_mode", sinceMode)
                        if (sinceRaw == "now") put("since", "now")
                    }
                    put("note", emptyNotes.joinToString("；"))
                    put("log", emptyMessage)
                }.toString(),
            )
        }

        // `-t N` 是按 buffer 取尾部：默认 main/system/crash 三个 buffer 各贡献一段，
        // 段与段之间还有 `--------- beginning of ...` 分隔行。先去掉尾部空行、
        // 识别分隔行，再只保留 N 条真正的日志记录，保证 lines_returned <= lines。
        val rawLines = text.lines().dropLastWhile { it.isEmpty() }
        val separatorCount = rawLines.count { isBufferSeparator(it) }
        val allLines = rawLines.filterNot { isBufferSeparator(it) }
        val lineCut = allLines.size > lines
        val keepEarliest = cur != null
        // 增量读取按时间顺序保留最早的 N 条，配合 next_cursor 可以无丢失地续读；
        // 普通读取沿用「只保留最后 N 条」。
        val selected = when {
            !lineCut -> allLines
            keepEarliest -> allLines.take(lines)
            else -> allLines.takeLast(lines)
        }

        if (selected.isEmpty()) {
            val emptyNotes = mutableListOf<String>()
            emptyNotes.add(
                "scanned_lines 是本次读取窗口内实际数到的记录数，不是设备日志总量；" +
                    "缓冲区分隔行不计入 lines",
            )
            emptyNotes.addAll(cursorNotes)
            levelNote?.let { emptyNotes.add(it) }
            return ToolResult.ok(
                buildJsonObject {
                    put("lines_returned", 0)
                    put("scanned_lines", 0)
                    put("truncated", false)
                    put("cursor", cursorRaw?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("next_cursor", cursorRaw?.let { JsonPrimitive(it) } ?: JsonNull)
                    if (cur != null) put("cursor_mode", sinceMode)
                    if (separatorCount > 0) put("separators_dropped", separatorCount)
                    if (sinceMs != null) {
                        put("since_ms", sinceMs)
                        put("since_mode", sinceMode)
                        if (sinceRaw == "now") put("since", "now")
                    }
                    put("note", emptyNotes.joinToString("；"))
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
        val fullPath = if (truncated) spill(ctx, text) else null
        // 游标锚点必须是「真的返回给调用方」的最后一行；一行都没返回时位置不推进。
        val lastReturned = if (returned > 0) selected[returned - 1] else null
        val nextCursor = if (lastReturned != null) {
            encodeCursor(nowMs, parseLogEpochMs(lastReturned) ?: -1L, digestOf(lastReturned))
        } else {
            cursorRaw
        }

        val notes = mutableListOf<String>()
        notes.add("scanned_lines 是本次读取窗口内实际数到的记录数，不是设备日志总量")
        notes.add(
            "frozen_gaps 只含本次读取窗口内 watchdog 检出的冻结区间（无重叠时为空数组）；" +
                "冻结期间内核仍采集日志，但本服务看不到这段时间的实时状态",
        )
        notes.addAll(cursorNotes)
        levelNote?.let { notes.add(it) }
        if (separatorCount > 0) {
            notes.add(
                "已去掉 $separatorCount 行 logcat 缓冲区分隔行（--------- beginning of …）；" +
                    "它们不是日志记录，不计入 lines，也不计为截断",
            )
        }
        if (sinceMs != null) {
            when (sinceMode) {
                CLIENT_SIDE_FILTER -> notes.add(
                    "设备不支持 -T，本次读取最近 $FALLBACK_WINDOW_LINES 行后在服务端按时间戳过滤" +
                        "（日志量超过该窗口可能漏）",
                )
                "device_T_epoch" -> notes.add("设备以 epoch 秒形式接受 -T 时间锚点")
            }
        }
        if (cur != null) {
            when (sinceMode) {
                "cursor_device_T_epoch" -> notes.add("游标读取的 -T 时间锚点由设备按 epoch 秒接受")
                "cursor_tail_window" -> notes.add(
                    "设备不接受 -T，游标读取改为抓取最近 $CURSOR_WINDOW_LINES 行，锚点落在该窗口之外时返回 cursor_expired",
                )
            }
            if (lastReturned != null) {
                notes.add(
                    "next_cursor 由本次最后一条返回行生成，供下次增量读取；锚点行在窗口内找不到时返回 code=cursor_expired，" +
                        "不会把最新日志当作增量返回",
                )
            } else {
                notes.add("本次没有返回任何行，next_cursor 与输入的 cursor 相同（位置未推进）")
            }
            if (lineCut) {
                notes.add(
                    "增量读取按时间顺序返回最早的 $lines 条新增行；truncated=true 表示窗口内还有更新的行未返回，" +
                        "可用 next_cursor 继续读取",
                )
            }
        }

        val payload = buildJsonObject {
            put("lines_returned", returned)
            // 本次读取窗口里实际数到的记录数；不是设备日志总量，note 里已写明。
            put("scanned_lines", allLines.size)
            put("truncated", truncated)
            if (truncated) put("truncated_reason", truncatedReason(lines, lineCut, byteCut, separatorCount, keepEarliest))
            if (separatorCount > 0) put("separators_dropped", separatorCount)
            put("cursor", cursorRaw?.let { JsonPrimitive(it) } ?: JsonNull)
            put("next_cursor", nextCursor?.let { JsonPrimitive(it) } ?: JsonNull)
            if (cur != null) put("cursor_mode", sinceMode)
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
            put("full_output_path", fullPath?.let { JsonPrimitive(it) } ?: JsonNull)
            put("log", kept.toString())
        }.toString()
        return ToolResult.ok(payload)
    }

    // ------------------------------------------------------------------ 抓取

    private data class Fetch(val shell: ShellResult, val mode: String, val error: ToolResult?)

    /** since / 尾部窗口的抓取：本地时间串 -T → epoch 秒 -T → 最近 N 行 + 服务端过滤。 */
    private suspend fun fetchWindow(
        ctx: ToolContext,
        sinceMs: Long?,
        tailLines: Int,
        pidPart: String,
    ): Fetch {
        if (sinceMs == null) {
            return Fetch(
                ctx.shell.run("logcat -d -t $tailLines$pidPart", timeoutMs = 20_000),
                "none",
                null,
            )
        }
        // 优先让设备侧的 -T 过滤：不同 Android 版本接受的时间格式不一致，
        // 依次尝试「本地时间串」「epoch 秒」，都失败再退回服务端按时间戳过滤。
        val formatted = formatLogcatTime(sinceMs)
        val primary = ctx.shell.run("logcat -d -T ${quote(formatted)} -t $tailLines$pidPart", timeoutMs = 20_000)
        if (!primary.timedOut && primary.exitCode == 0) return Fetch(primary, "device_T", null)
        val epoch = ctx.shell.run("logcat -d -T ${sinceMs / 1000} -t $tailLines$pidPart", timeoutMs = 20_000)
        if (!epoch.timedOut && epoch.exitCode == 0) return Fetch(epoch, "device_T_epoch", null)
        val fallback = ctx.shell.run("logcat -d -t $FALLBACK_WINDOW_LINES$pidPart", timeoutMs = 20_000)
        if (fallback.timedOut || fallback.exitCode != 0) {
            return Fetch(
                fallback,
                CLIENT_SIDE_FILTER,
                ToolResult.error(
                    buildJsonObject {
                        put("code", "since_unsupported")
                        put("error", "该设备的 logcat 不接受 -T 时间锚点，服务端过滤兜底也失败")
                        put("stderr", primary.stderr.trim().take(300))
                        put("hint", "去掉 since/since_ms，改用 lines 读取尾部日志")
                        put("since_ms", sinceMs)
                    }.toString(),
                ),
            )
        }
        return Fetch(fallback, CLIENT_SIDE_FILTER, null)
    }

    /**
     * 游标抓取：以锚点时间退一秒作为 -T 起点，让锚点行一定落在窗口里；
     * 设备不接受 -T 时抓最近 [CURSOR_WINDOW_LINES] 行，锚点不在窗口里就判定已被覆盖。
     */
    private suspend fun fetchFromCursor(ctx: ToolContext, cursor: LogCursor, pidPart: String): Fetch {
        val anchorMs = if (cursor.anchorTsMs >= 0) cursor.anchorTsMs else cursor.epochMs
        val startSecond = (anchorMs / 1000 - 1).coerceAtLeast(0)
        val startMs = startSecond * 1000
        val primary = ctx.shell.run(
            "logcat -d -T ${quote(formatLogcatTime(startMs))} -t $CURSOR_WINDOW_LINES$pidPart",
            timeoutMs = 20_000,
        )
        if (!primary.timedOut && primary.exitCode == 0) return Fetch(primary, "cursor_device_T", null)
        val epoch = ctx.shell.run(
            "logcat -d -T $startSecond -t $CURSOR_WINDOW_LINES$pidPart",
            timeoutMs = 20_000,
        )
        if (!epoch.timedOut && epoch.exitCode == 0) return Fetch(epoch, "cursor_device_T_epoch", null)
        val tail = ctx.shell.run("logcat -d -t $CURSOR_WINDOW_LINES$pidPart", timeoutMs = 20_000)
        return Fetch(tail, "cursor_tail_window", null)
    }

    /** 锚点行不在本次抓取窗口里：说明上次位置已被覆盖，绝不把最新日志当成增量返回。 */
    private fun cursorExpired(records: List<String>, fetchMode: String): ToolResult {
        val latest = records.lastOrNull()?.let { line ->
            encodeCursor(System.currentTimeMillis(), parseLogEpochMs(line) ?: -1L, digestOf(line))
        }
        return ToolResult.error(
            buildJsonObject {
                put("code", "cursor_expired")
                put(
                    "error",
                    "游标锚点行已不在本次抓取窗口内：上次读取位置已被 logcat 缓冲区覆盖，" +
                        "或该位置之后的行数超过一次抓取窗口（$CURSOR_WINDOW_LINES 行）",
                )
                put("latest_cursor", latest?.let { JsonPrimitive(it) } ?: JsonNull)
                put("cursor_mode", fetchMode)
                put(
                    "note",
                    "本次没有返回任何日志行。latest_cursor 指向本次抓取窗口的最后一条记录，" +
                        "直接拿它继续会跳过已被覆盖、尚未读取的日志；请先不带 cursor 重新全量读取一次，" +
                        "再用那次返回的 next_cursor 继续增量读取",
                )
                put("hint", "去掉 cursor 重新读取一次全量，然后使用新返回的 next_cursor")
            }.toString(),
        )
    }

    private fun logcatFailed(shell: ShellResult): ToolResult = ToolResult.error(
        buildJsonObject {
            put("error", "logcat 执行失败")
            put("stderr", shell.stderr.ifBlank { "exit_code=${shell.exitCode}" })
        }.toString(),
    )

    // ------------------------------------------------------------------ 游标编解码

    private data class LogCursor(val epochMs: Long, val anchorTsMs: Long, val digest: String)

    /**
     * 游标 = Base64URL(无填充) 的 `1|读取时刻epoch毫秒|锚点行时间戳毫秒|锚点行内容摘要`。
     * 锚点行时间戳为 -1 表示该行解析不出时间戳（如 brief 格式），此时只按摘要校验。
     */
    private fun encodeCursor(epochMs: Long, anchorTsMs: Long, digest: String): String =
        Base64.encodeToString(
            "$CURSOR_TAG|$epochMs|$anchorTsMs|$digest".toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )

    private fun decodeCursor(raw: String): LogCursor? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        return try {
            val decoded = String(Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            val parts = decoded.split('|')
            if (parts.size != 4 || parts[0] != CURSOR_TAG) return null
            val epochMs = parts[1].toLongOrNull() ?: return null
            val anchorTsMs = parts[2].toLongOrNull() ?: return null
            val digest = parts[3]
            if (!CURSOR_DIGEST_RE.matches(digest)) return null
            LogCursor(epochMs, anchorTsMs, digest)
        } catch (t: Throwable) {
            null
        }
    }

    /** 行内容摘要：SHA-256 前 8 字节的十六进制，用来确认锚点行内容仍然一致。 */
    private fun digestOf(line: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(line.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(CURSOR_DIGEST_LEN)
        var i = 0
        while (sb.length < CURSOR_DIGEST_LEN && i < bytes.size) {
            sb.append((bytes[i].toInt() and 0xFF).toString(16).padStart(2, '0'))
            i++
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 级别

    /** threadtime：`MM-DD HH:MM:SS.mmm  PID  TID L TAG: msg`。 */
    private val THREADTIME_HEADER =
        Regex("""^(?:\d{4}-)?\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}\s+\d+\s+\d+\s+([VDIWEFAS])\s+(.*)$""")

    /** brief：`L/TAG(  PID): msg`。 */
    private val BRIEF_HEADER = Regex("""^([VDIWEFAS])/([^(]*?)\(\s*\d+\):\s?(.*)$""")

    /** time 格式：`MM-DD HH:MM:SS.mmm L/TAG(  PID): msg`。 */
    private val TIME_HEADER = Regex("""^(?:\d{4}-)?\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}\s+([VDIWEFAS])[/ ]""")

    private data class HeaderParse(val level: Char, val tag: String, val message: String)

    private fun parseHeader(line: String): HeaderParse? {
        THREADTIME_HEADER.find(line)?.let { m ->
            val rest = m.groupValues[2]
            val sep = rest.indexOf(": ")
            return if (sep >= 0) {
                HeaderParse(m.groupValues[1][0], rest.substring(0, sep).trim(), rest.substring(sep + 2))
            } else {
                HeaderParse(m.groupValues[1][0], rest.trim(), "")
            }
        }
        BRIEF_HEADER.find(line)?.let { m ->
            return HeaderParse(m.groupValues[1][0], m.groupValues[2].trim(), m.groupValues[3])
        }
        return null
    }

    private fun levelOf(line: String): Char? {
        parseHeader(line)?.let { return it.level }
        TIME_HEADER.find(line)?.let { return it.groupValues[1][0] }
        return null
    }

    // ------------------------------------------------------------------ op=crashes

    private class CrashGroup(
        val signature: String,
        val exception: String,
        var message: String,
        val frames: List<String>,
        var firstSeen: Long?,
        var lastSeen: Long?,
        var count: Int = 1,
    )

    /**
     * 在本次窗口内解析 `FATAL EXCEPTION` 段与 `ANR in`：
     * 按「异常类 + 前 [CRASH_FRAMES] 个堆栈帧」聚合并去重，按 count 倒序取前 [MAX_CRASH_GROUPS] 项。
     * 解析不出堆栈时如实返回 exception + 0 帧，不编造帧。
     */
    private suspend fun crashes(
        ctx: ToolContext,
        sinceMs: Long?,
        sinceIsNow: Boolean,
        lines: Int,
        pidPart: String,
    ): ToolResult {
        // 崩溃段通常跨越很多行，窗口至少给到 CRASH_MIN_WINDOW_LINES，实际值写在 window 里。
        val windowLines = maxOf(lines, CRASH_MIN_WINDOW_LINES)
        val fetched = fetchWindow(ctx, sinceMs, windowLines, pidPart)
        fetched.error?.let { return it }
        val shell = fetched.shell
        if (shell.timedOut || shell.exitCode != 0) return logcatFailed(shell)
        var raw = shell.stdout
        if (sinceMs != null && fetched.mode == CLIENT_SIDE_FILTER) raw = filterSince(raw, sinceMs)
        val allLines = raw.lines()
            .map { it.trimEnd('\r') }
            .filterNot { isBufferSeparator(it) }
            .filter { it.isNotBlank() }

        val groups = LinkedHashMap<String, CrashGroup>()
        var i = 0
        while (i < allLines.size) {
            val line = allLines[i]
            val ts = parseLogEpochMs(line)
            if (line.contains(FATAL_MARKER)) {
                val segment = mutableListOf<String>()
                var j = i + 1
                while (j < allLines.size && segment.size < CRASH_SEGMENT_MAX_LINES) {
                    val next = allLines[j]
                    val header = parseHeader(next)
                    if (header == null) {
                        segment.add(next.trim())
                    } else if (header.level == 'E' &&
                        (header.tag == "AndroidRuntime" || header.tag == "System.err" || isStackLine(header.message))
                    ) {
                        segment.add(header.message.trim())
                    } else {
                        break
                    }
                    j++
                }
                val frames = segment.filter { isStackLine(it) && it.startsWith("at ") }
                    .map { it.trim().replace(WHITESPACE, " ").take(300) }
                    .take(CRASH_FRAMES)
                val candidate = segment.firstOrNull {
                    it.isNotBlank() && !isStackLine(it) &&
                        !it.startsWith("Process:") && !it.startsWith("PID:")
                } ?: segment.firstOrNull { it.isNotBlank() } ?: ""
                val exceptionText = candidate
                    .removePrefix("Caused by: ")
                    .trim()
                val sep = exceptionText.indexOf(": ")
                val exception = when {
                    exceptionText.isBlank() -> "UnknownException"
                    sep >= 0 -> exceptionText.substring(0, sep).trim().ifEmpty { "UnknownException" }
                    else -> exceptionText
                }
                val message = if (sep >= 0) exceptionText.substring(sep + 2).trim() else ""
                val signature = "$exception|" + frames.joinToString("|")
                recordCrash(groups, signature, exception, message, frames, ts)
                i = maxOf(j, i + 1)
                continue
            }
            if (line.contains(ANR_MARKER)) {
                val detail = line.substringAfter(ANR_MARKER).trim()
                val pkg = detail.substringBefore(" (").substringBefore(' ').trim().ifEmpty { detail }
                val signature = "ANR|$pkg"
                recordCrash(
                    groups,
                    signature,
                    "ANR",
                    detail.ifEmpty { "ANR in $pkg" },
                    emptyList(),
                    ts,
                )
            }
            i++
        }

        val ordered = groups.values
            .sortedWith(
                compareByDescending<CrashGroup> { it.count }.thenByDescending { it.lastSeen ?: 0L },
            )
            .take(MAX_CRASH_GROUPS)
        val description = when {
            sinceMs == null -> "本次扫描窗口 = logcat 最近 $windowLines 行"
            fetched.mode == "device_T" ->
                "本次扫描窗口 = 设备 -T 时间锚点（本地时间串）之后、最多 $windowLines 行"
            fetched.mode == "device_T_epoch" ->
                "本次扫描窗口 = 设备 -T 时间锚点（epoch 秒）之后、最多 $windowLines 行"
            else ->
                "设备不支持 -T，本次扫描最近 $FALLBACK_WINDOW_LINES 行后在服务端按时间戳过滤"
        }
        val note = buildString {
            append("crashes 按「异常类 + 前 $CRASH_FRAMES 个堆栈帧」聚合去重，按 count 倒序，最多 $MAX_CRASH_GROUPS 项；")
            append("window 说明本次扫描窗口怎么来的，scanned_lines 是窗口内实际数到的日志记录数；")
            append("op=crashes 的扫描窗口至少 $CRASH_MIN_WINDOW_LINES 行（lines 更小时按该下限扩大，window.lines_window 为实际请求窗口）；")
            append("解析不出堆栈帧的段只返回异常与消息，frames_first3 为空数组，不编造帧；")
            append("exception 为 UnknownException 表示该段内没有可识别的异常类行，是占位值，不是设备真实抛出的类名")
        }
        return ToolResult.ok(
            buildJsonObject {
                put("op", OP_CRASHES)
                put("scanned_lines", allLines.size)
                putJsonObject("window") {
                    put("mode", if (sinceMs == null) "tail_lines" else fetched.mode)
                    put("lines_window", windowLines)
                    if (sinceMs != null) {
                        put("since_ms", sinceMs)
                        if (sinceIsNow) put("since", "now")
                    }
                    put("description", description)
                }
                put("crashes", buildJsonArray {
                    ordered.forEach { group ->
                        add(buildJsonObject {
                            put("signature", group.signature)
                            put("exception", group.exception)
                            put("message", group.message)
                            put("frames_first3", buildJsonArray {
                                group.frames.forEach { add(JsonPrimitive(it)) }
                            })
                            put("count", group.count)
                            put("first_seen_ms", group.firstSeen?.let { JsonPrimitive(it) } ?: JsonNull)
                            put("last_seen_ms", group.lastSeen?.let { JsonPrimitive(it) } ?: JsonNull)
                        })
                    }
                })
                put("note", note)
            }.toString(),
        )
    }

    private fun recordCrash(
        groups: MutableMap<String, CrashGroup>,
        signature: String,
        exception: String,
        message: String,
        frames: List<String>,
        ts: Long?,
    ) {
        val existing = groups[signature]
        if (existing == null) {
            groups[signature] = CrashGroup(signature, exception, message, frames, ts, ts)
            return
        }
        existing.count++
        if (existing.message.isBlank() && message.isNotBlank()) existing.message = message
        if (ts != null) {
            existing.firstSeen = existing.firstSeen?.let { minOf(it, ts) } ?: ts
            existing.lastSeen = existing.lastSeen?.let { maxOf(it, ts) } ?: ts
        }
    }

    /** 段内行是否属于异常 / 堆栈（用于判断段落边界与提取堆栈帧）。 */
    private fun isStackLine(text: String): Boolean {
        val t = text.trimStart()
        return t.startsWith("at ") ||
            t.startsWith("Caused by:") ||
            t.startsWith("Suppressed:") ||
            (t.startsWith("... ") && t.endsWith(" more"))
    }

    private val WHITESPACE = Regex("""\s+""")

    // ------------------------------------------------------------------ 通用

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

    private fun truncatedReason(
        lines: Int,
        lineCut: Boolean,
        byteCut: Boolean,
        separatorCount: Int,
        keepEarliest: Boolean,
    ): String {
        val reasons = mutableListOf<String>()
        if (lineCut) {
            reasons.add(
                if (keepEarliest) {
                    "本次读到的新增行超过 lines，按时间顺序只保留最早 $lines 行"
                } else {
                    "行数超过 lines，只保留最后 $lines 行"
                },
            )
        }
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
