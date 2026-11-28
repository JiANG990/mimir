package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.jiang990.mimir.mcp.stringOrNull

/**
 * `shell`（core / dangerous）——以当前特权后端身份执行命令（design.md §6.2）。
 *
 * Root 档 = uid 0；Shizuku 档 = uid 2000。无 root 用户至少能用这个工具（M2 验收）。
 */
object ShellTool : MimirTool {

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
            putJsonObject("readonly") {
                put("type", "boolean")
                put("description", "只读模式：由服务端白名单校验，只放行查询类命令（不允许 ; | > $ 等串联/重定向）")
                put("default", false)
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
        // 只读校验放在服务端：调用方说自己是只读不算数，命令必须真的过白名单
        val readOnlyRequested = args.booleanOrNull("readonly") ?: false
        if (readOnlyRequested) {
            ReadOnlyShell.rejectReason(cmd)?.let { return ToolResult.error(it) }
        }
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        val result = ctx.shell.run(cmd, timeoutMs)
        val text = buildJsonObject {
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("exit_code", result.exitCode)
            put("elapsed_ms", result.elapsedMs)
            put("timed_out", result.timedOut)
            put("readonly", readOnlyRequested)
        }.toString()
        return ToolResult(text, isError = result.timedOut || result.exitCode != 0)
    }
}
