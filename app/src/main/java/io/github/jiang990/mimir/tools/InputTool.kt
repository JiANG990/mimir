package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `input`（core / sensitive）——注入点击/滑动/文本/按键（design.md §6.7）。
 *
 * 全部转成 `input tap|swipe|text|keyevent` 命令执行。`input text` 只可靠支持
 * ASCII：含非 ASCII 字符时明确报错并建议改用 `clipboard_set` 工具（中文输入只能
 * set 剪贴板 + `KEYCODE_PASTE`），不假装成功。
 */
object InputTool : MimirTool {

    override val name: String = "input"
    override val description: String = "注入点击/滑动/ASCII 文本/按键事件；非 ASCII 文本请改用 clipboard_set 工具"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.INPUT)

    private const val MAX_DURATION_MS = 10_000
    private const val DEFAULT_DURATION_MS = 300

    override fun validate(args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（tap|swipe|text|key）"
        if (op !in setOf("tap", "swipe", "text", "key")) {
            return "op 非法：$op（可选 tap|swipe|text|key）"
        }
        // 只校验枚举是不够的：op 对应的必填参数缺了，签发的令牌就是一张空头支票
        fun num(k: String): Int? = args.intOrNull(k)
        when (op) {
            "tap" -> {
                val x = num("x") ?: return "op=tap 需要参数 x 与 y"
                val y = num("y") ?: return "op=tap 需要参数 x 与 y"
                ScreenMetrics.check(x, y)?.let { return it }
            }
            "swipe" -> {
                val x = num("x") ?: return "op=swipe 需要参数 x、y、x2、y2"
                val y = num("y") ?: return "op=swipe 需要参数 x、y、x2、y2"
                val x2 = num("x2") ?: return "op=swipe 需要参数 x、y、x2、y2"
                val y2 = num("y2") ?: return "op=swipe 需要参数 x、y、x2、y2"
                ScreenMetrics.check(x, y)?.let { return it }
                ScreenMetrics.check(x2, y2)?.let { return it }
            }
            "text" -> if (args.stringOrNull("text").isNullOrBlank()) return "op=text 需要参数 text（非空）"
            "key" -> if (num("keyevent") == null) return "op=key 需要参数 keyevent（整数，如 3=HOME）"
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "操作类型")
                put("enum", buildJsonArray {
                    listOf("tap", "swipe", "text", "key").forEach { add(JsonPrimitive(it)) }
                })
            }
            putJsonObject("x") {
                put("type", "integer")
                put("description", "起点或点击横坐标；tap/swipe 必填")
            }
            putJsonObject("y") {
                put("type", "integer")
                put("description", "起点或点击纵坐标；tap/swipe 必填")
            }
            putJsonObject("x2") {
                put("type", "integer")
                put("description", "滑动终点横坐标；swipe 必填")
            }
            putJsonObject("y2") {
                put("type", "integer")
                put("description", "滑动终点纵坐标；swipe 必填")
            }
            putJsonObject("duration_ms") {
                put("type", "integer")
                put("description", "滑动时长毫秒，默认 300，上限 10000")
                put("minimum", 1)
                put("maximum", MAX_DURATION_MS)
                put("default", DEFAULT_DURATION_MS)
            }
            putJsonObject("text") {
                put("type", "string")
                put("description", "要输入的 ASCII 文本；非 ASCII 将返回错误")
            }
            putJsonObject("keyevent") {
                put("type", "integer")
                put("description", "按键码，如 3=HOME、4=BACK、26=POWER")
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "命令超时毫秒，默认 15000，上限 30000")
                put("minimum", 100)
                put("maximum", ShellRunner.MAX_TIMEOUT_MS)
                put("default", ShellRunner.DEFAULT_TIMEOUT_MS)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("op")) })
    }

    /** 屏幕逻辑尺寸（wm size 的 Override/Physical size），失败返回 null。 */
    private suspend fun screenSize(ctx: ToolContext): Pair<Int, Int>? {
        val r = ctx.shell.run("wm size 2>/dev/null", 5_000)
        val m = Regex("""(\d+)x(\d+)""").findAll(r.stdout).lastOrNull() ?: return null
        return m.groupValues[1].toIntOrNull()?.let { w ->
            m.groupValues[2].toIntOrNull()?.let { h -> w to h }
        }
    }

    private suspend fun checkBounds(ctx: ToolContext, vararg points: Pair<Int, Int>): String? {
        val (w, h) = screenSize(ctx) ?: return null
        points.forEach { (x, y) ->
            if (x < 0 || y < 0 || x > w || y > h) return "坐标 ($x,$y) 超出屏幕范围 ${w}x$h"
        }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return ToolResult.error("缺少参数 op")
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        val command = when (op) {
            "tap" -> {
                val x = args.intOrNull("x") ?: return ToolResult.error("缺少参数 x")
                val y = args.intOrNull("y") ?: return ToolResult.error("缺少参数 y")
                checkBounds(ctx, x to y)?.let { return ToolResult.error(it) }
                "input tap ${clampCoord(x)} ${clampCoord(y)}"
            }
            "swipe" -> {
                val x = args.intOrNull("x") ?: return ToolResult.error("缺少参数 x")
                val y = args.intOrNull("y") ?: return ToolResult.error("缺少参数 y")
                val x2 = args.intOrNull("x2") ?: return ToolResult.error("缺少参数 x2")
                val y2 = args.intOrNull("y2") ?: return ToolResult.error("缺少参数 y2")
                checkBounds(ctx, x to y, x2 to y2)?.let { return ToolResult.error(it) }
                val duration = (args.intOrNull("duration_ms") ?: DEFAULT_DURATION_MS)
                    .coerceIn(1, MAX_DURATION_MS)
                "input swipe ${clampCoord(x)} ${clampCoord(y)} " +
                    "${clampCoord(x2)} ${clampCoord(y2)} $duration"
            }
            "text" -> {
                val text = args.stringOrNull("text")
                if (text.isNullOrEmpty()) return ToolResult.error("缺少参数 text")
                val nonAscii = text.firstOrNull { it.code > 0x7F }
                if (nonAscii != null) {
                    return ToolResult.error(
                        "input text 仅支持 ASCII，检测到非 ASCII 字符「$nonAscii」；" +
                            "请改用 clipboard_set 写入剪贴板后发送 KEYCODE_PASTE（input key keyevent=279）",
                    )
                }
                "input text ${quote(text.replace(" ", "%s"))}"
            }
            "key" -> {
                val keyevent = args.intOrNull("keyevent")
                    ?: return ToolResult.error("缺少参数 keyevent")
                if (keyevent !in 0..0xFFFF) return ToolResult.error("keyevent 超出合法范围")
                "input keyevent $keyevent"
            }
            else -> return ToolResult.error("未知 op：$op（支持 tap/swipe/text/key）")
        }

        val result = ctx.shell.run(command, timeoutMs)
        val success = !result.timedOut && result.exitCode == 0
        val text = buildJsonObject {
            put("op", op)
            put("command", command)
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("exit_code", result.exitCode)
            put("elapsed_ms", result.elapsedMs)
            put("timed_out", result.timedOut)
            put("success", success)
        }.toString()
        return ToolResult(text, isError = !success)
    }

    private fun clampCoord(value: Int): Int = value.coerceIn(0, 32_767)

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
