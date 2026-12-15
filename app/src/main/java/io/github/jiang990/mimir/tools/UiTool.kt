package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * `ui`（dev / sensitive）——`uiautomator dump` 出 XML 节点树（design.md §6）。
 *
 * 先尝试 dump 到应用 cacheDir（Root 后端可直接写）；shell 身份写不了 cacheDir 时，
 * 退回 `/data/local/tmp` 并用 `cat` 把内容带回 stdout。
 * 返回前压缩多余空白，超过 64 KiB 截断并标记 `truncated`。
 */
object UiTool : MimirTool {

    override val name: String = "ui"
    override val description: String =
        "uiautomator dump 出当前界面的 XML 节点树（压缩空白、64 KiB 上限），便于按 resource-id 定位"
    override val shortDescription: String = "导出当前界面节点树，便于按 resource-id 定位"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.UI_DUMP)

    private const val MAX_XML_BYTES = 64 * 1024
    private const val DUMP_TIMEOUT_MS = 20_000

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("dump")) })
                put("description", "目前只支持 dump")
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        redact = args.stringOrNull("redact")?.toBoolean() ?: true
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（目前只支持 dump）")
        if (op != "dump") return ToolResult.error("不支持的 op：$op（目前只支持 dump）")

        var lastStderr = ""
        // 两个候选落点：应用 cacheDir（Root 可写）、/data/local/tmp（shell 身份也可写）。
        val candidates = listOf(
            File(ctx.appContext.cacheDir, "ui_dump.xml").absolutePath,
            "/data/local/tmp/mimir_ui_dump.xml",
        )
        for (dumpPath in candidates) {
            val quoted = quote(dumpPath)
            // 一次拿到 XML：dump 成功才 cat，避免把上次残留当成本次结果。
            val result = ctx.shell.run(
                "uiautomator dump $quoted >/dev/null 2>&1 && cat $quoted",
                timeoutMs = DUMP_TIMEOUT_MS,
            )
            val raw = result.stdout.trim()
            if (!result.timedOut && result.exitCode == 0 && raw.startsWith("<")) {
                return ToolResult.ok(compress(dumpPath, raw))
            }
            lastStderr = buildString {
                append(result.stderr.ifBlank { "" })
                if (result.timedOut) append(" 命令超时（${DUMP_TIMEOUT_MS}ms）")
            }.trim()
        }

        return ToolResult.error(
            buildJsonObject {
                put("error", "uiautomator dump 失败")
                put("stderr", lastStderr.ifBlank { "uiautomator 未产出 XML（可能界面未就绪或被安全策略拦截）" })
                put("path", candidates.first())
            }.toString(),
        )
    }

    /** 状态栏/通知栏里的原文（日期、运营商、通知内容）默认打码，隐私不再是默认泄漏。 */
    private fun redactSystemUi(raw: String): Pair<String, Int> {
        var count = 0
        // 属性顺序不固定：先按标签切分，再判断该标签是否属于 systemui，最后改写它的 text
        val out = NODE_TAG.replace(raw) { tag ->
            val text = tag.value
            if (!text.contains("com.android.systemui")) return@replace text
            TEXT_ATTR.replace(text) { t ->
                count++
                t.groupValues[1] + "[redacted]" + t.groupValues[3]
            }
        }
        return out to count
    }

    /** 去掉标签之间的换行/缩进，把连续空白压成一个空格，再按 64 KiB 截断。 */
    private fun compress(path: String, rawInput: String): String {
        val redactedPair = if (redact) redactSystemUi(rawInput) else rawInput to 0
        val raw = redactedPair.first
        val compact = raw
            .replace(Regex(">\\s+<"), "><")
            .replace(Regex("\\s+"), " ")
            .trim()
        // 息屏/锁屏时 dump 只剩状态栏窗口，内容正确但调用方容易误判成「抓取坏了」，
        // 所以把「抓到的是谁、有多少可点」直接算出来，不让 AI 从 70 个节点里猜。
        val packages = PACKAGE_ATTR.findAll(rawInput)
            .map { it.groupValues[1] }
            .filter { it.isNotBlank() }
            .toList()
        val pkgCounts = packages.groupingBy { it }.eachCount().toList().sortedByDescending { it.second }
        val foreground = pkgCounts.firstOrNull()?.first
        val clickable = Regex("""\bclickable="true"""").findAll(rawInput).count()
        val onlySystemUi = packages.isNotEmpty() && packages.all { it == "com.android.systemui" }

        val bytes = compact.toByteArray(Charsets.UTF_8)
        val truncated = bytes.size > MAX_XML_BYTES
        val text = if (truncated) String(bytes, 0, MAX_XML_BYTES, Charsets.UTF_8) else compact
        return buildJsonObject {
            put("path", path)
            put("xml", text)
            put("bytes", bytes.size)
            put("truncated", truncated)
            put("redacted_system_ui", redact)
            put("redacted_nodes", redactedPair.second)
            put("node_count", packages.size)
            put("foreground_package", foreground?.let { JsonPrimitive(it) } ?: JsonNull)
            putJsonObject("packages") { pkgCounts.take(5).forEach { (name, n) -> put(name, n) } }
            put("clickable_nodes", clickable)
            put("likely_screen_off", onlySystemUi)
            if (onlySystemUi) {
                put("note", "只有状态栏/锁屏窗口（com.android.systemui）：设备可能息屏或锁屏，这不是抓取失败；点亮屏幕后重试可拿到前台应用")
            }
        }.toString()
    }

    private val NODE_TAG = Regex("""<node\b[^>]*>""")
    private val PACKAGE_ATTR = Regex("""\bpackage="([^"]*)"""")
    private val TEXT_ATTR = Regex("""(\btext=")([^"]*)(")""")

    @Volatile
    private var redact: Boolean = true

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
