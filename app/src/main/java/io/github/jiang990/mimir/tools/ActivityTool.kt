package io.github.jiang990.mimir.tools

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
 * `activity`（debug / sensitive）——当前 Activity / 焦点窗口 / 输入法状态（design.md §0.3）。
 *
 * 全部命令都在 shell 侧先 grep 再用 `head` 限流：`dumpsys activity activities` 与
 * `dumpsys window windows` 动辄上万行，整段回传既慢又烧 token。
 * Kotlin 侧再按字数和行数做第二道裁剪。
 */
object ActivityTool : MimirTool {

    override val name: String = "activity"
    override val description: String =
        "查看前台状态：top=当前/上一个 Activity 行，windows=可见窗口名列表，" +
            "focus=当前焦点窗口与焦点应用（含输入法目标）。只回裁剪后的关键行。"
    override val shortDescription: String = "查看前台 Activity、可见窗口与焦点窗口"
    override val pkg: ToolPackage = ToolPackage.DEBUG
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.ACTIVITY)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("what") {
                put("type", "string")
                put("description", "要查询的维度：top=前台 Activity，windows=可见窗口，focus=焦点窗口/应用")
                put("enum", buildJsonArray {
                    listOf("top", "windows", "focus").forEach { add(JsonPrimitive(it)) }
                })
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("what")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val what = args.stringOrNull("what")?.trim()?.lowercase()
        if (what.isNullOrEmpty()) return@withContext ToolResult.error("缺少参数 what（top|windows|focus）")

        val command = when (what) {
            "top" -> "dumpsys activity activities | grep -E " +
                "'mResumedActivity|topResumedActivity|mLastPausedActivity|mFocusedActivity' | head -20"
            "windows" -> "dumpsys window windows | grep -E '^  Window #|mHasSurface=true' | head -120"
            "focus" -> "dumpsys window | grep -E " +
                "'mCurrentFocus|mFocusedApp|mInputMethodTarget|mInputMethodWindow' | head -20"
            else -> return@withContext ToolResult.error("参数 what 非法：$what，可选 top|windows|focus")
        }

        val result = ctx.shell.run(command, 15_000)
        if (result.timedOut) return@withContext ToolResult.error("$command 超时（15s）")
        if (result.stdout.isBlank()) {
            return@withContext ToolResult.ok(
                buildJsonObject {
                    put("what", what)
                    put("entries", buildJsonArray { })
                    put(
                        "note",
                        if (result.stderr.isNotBlank()) {
                            "无匹配行；stderr：${result.stderr.trim().take(300)}"
                        } else {
                            "无匹配行（当前系统版本的 dumpsys 字段名可能不同）"
                        },
                    )
                }.toString(),
            )
        }

        val lines = fitLines(result.stdout.lines())
        val text = buildJsonObject {
            put("what", what)
            put("entries", buildJsonArray { lines.forEach { add(JsonPrimitive(it)) } })
            if (what == "windows") {
                val names = extractWindowNames(lines)
                put("windows", buildJsonArray { names.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()
        ToolResult.ok(text)
    }

    /** 去空行、去重、逐行限量，并保证总量不超预算。 */
    private fun fitLines(raw: List<String>): List<String> {
        val out = mutableListOf<String>()
        var used = 0
        raw.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .forEach { line ->
                val clipped = line.take(MAX_LINE_CHARS)
                if (used + clipped.length > CHAR_BUDGET) return@forEach
                out.add(clipped)
                used += clipped.length
            }
        return out
    }

    /** `Window #0 Window{abc123 u0 com.x/com.x.MainActivity}` → `com.x/com.x.MainActivity`。 */
    private fun extractWindowNames(lines: List<String>): List<String> {
        val windowPattern = Regex("""Window\{[0-9a-f]+ u\d+ ([^}]+)}""")
        return lines.mapNotNull { windowPattern.find(it)?.groupValues?.getOrNull(1)?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_WINDOWS)
    }

    private const val MAX_LINE_CHARS = 300
    private const val CHAR_BUDGET = 6_000
    private const val MAX_WINDOWS = 60
}
