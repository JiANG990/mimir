package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.shell.ShellOutput
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `shell_ro`（core / safe）——只读查询专用，服务端白名单强制（[ReadOnlyShell]）。
 *
 * 和 `shell` 的差别不是「调用方声明只读」，而是**命令本身必须过白名单**：
 * 串联、重定向、命令替换、状态改写类子命令一律在服务端拒绝。
 * 执行身份与 `shell` 相同（当前特权后端），因此仍需 `Cap.SHELL`。
 *
 * 返回结构与 `shell` 完全一致；被截断时同样会把完整输出落到 cacheDir。
 */
object ShellRoTool : MimirTool {

    override val name: String = "shell_ro"
    override val description: String =
        "只读查询：服务端白名单校验后执行（不允许 ; & | > < ` $ ( ) 换行与状态改写子命令），无需批准"
    override val shortDescription: String = "白名单校验后执行只读查询命令，无需批准"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.SHELL)

    override val readOnly: Boolean = true

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("cmd") {
                put("type", "string")
                put("description", "只读命令，首词必须在白名单内（cat/ls/grep/ps/dumpsys/getprop…）")
                put("maxLength", 65536)
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "超时毫秒，默认 15000，上限 30000")
                put("minimum", 100)
                put("maximum", ShellRunner.MAX_TIMEOUT_MS)
                put("default", ShellRunner.DEFAULT_TIMEOUT_MS)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("cmd")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val cmd = args.stringOrNull("cmd")
        if (cmd.isNullOrBlank()) return ToolResult.error("缺少参数 cmd")
        // 白名单在服务端强制，调用方说自己是只读不算数。
        ReadOnlyShell.rejectReason(cmd)?.let { return ToolResult.error(it) }

        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        val result = ctx.shell.run(cmd, timeoutMs)
        val rendered = ShellOutput.render(ctx.appContext, cmd, result.stdout, result.stderr)
        val text = buildJsonObject {
            put("stdout", rendered.stdout)
            put("stderr", rendered.stderr)
            put("exit_code", result.exitCode)
            put("elapsed_ms", result.elapsedMs)
            put("timed_out", result.timedOut)
            put("truncated", rendered.truncated)
            put("full_output_path", rendered.fullOutputPath?.let { JsonPrimitive(it) } ?: JsonNull)
            rendered.note?.let { put("note", it) }
        }.toString()
        return ToolResult(text, isError = result.timedOut || result.exitCode != 0)
    }
}
