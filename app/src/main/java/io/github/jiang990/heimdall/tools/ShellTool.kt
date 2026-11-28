package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap
import io.github.jiang990.heimdall.shell.ShellRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import io.github.jiang990.heimdall.mcp.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.jiang990.heimdall.mcp.stringOrNull

/**
 * `shell`（core / dangerous）——以当前特权后端身份执行命令（design.md §6.2）。
 *
 * Root 档 = uid 0；Shizuku 档 = uid 2000。无 root 用户至少能用这个工具（M2 验收）。
 */
object ShellTool : HeimdallTool {

    override val name: String = "shell"
    override val description: String = "以当前特权后端身份执行 shell 命令（Root=uid 0 / Shizuku=uid 2000），危险工具"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.SHELL)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("cmd") {
                put("type", "string")
                put("description", "要执行的 shell 命令")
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
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        val result = ctx.shell.run(cmd, timeoutMs)
        val text = buildJsonObject {
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("exit_code", result.exitCode)
            put("elapsed_ms", result.elapsedMs)
            put("timed_out", result.timedOut)
        }.toString()
        return ToolResult(text, isError = result.timedOut || result.exitCode != 0)
    }
}
