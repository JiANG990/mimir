package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `su_shell`（dev / dangerous）——以 root 身份执行 shell（design.md §6.1）。
 *
 * 仅 Root 后端可用：`ROOT_SHELL` 能力与 `Level.ROOT` 双重判断，Shizuku/受限档
 * 即使被误调用也直接返回错误。返回 `{stdout, stderr, exit_code, elapsed_ms}`，
 * 并附实际命令便于审计。
 */
object SuShellTool : MimirTool {

    override val name: String = "su_shell"
    override val description: String = "以 root（uid 0）身份执行 shell 命令，仅 Root 后端可用，危险工具"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.ROOT_SHELL)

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
            putJsonObject("readonly") {
                put("type", "boolean")
                put("description", "只读模式：由服务端白名单校验，只放行查询类命令")
                put("default", false)
            }
            putJsonObject("cwd") {
                put("type", "string")
                put("description", "执行前的工作目录（绝对路径，可选）")
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("cmd")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        if (ctx.backend.level != Level.ROOT || Cap.ROOT_SHELL !in ctx.backend.capabilities()) {
            return ToolResult.error("su_shell 仅 Root 后端可用，当前后端为 ${ctx.backend.level.label}")
        }
        val cmd = args.stringOrNull("cmd")
        if (cmd.isNullOrBlank()) return ToolResult.error("缺少参数 cmd")
        val cwd = args.stringOrNull("cwd")?.trim().orEmpty()
        if (cwd.isNotEmpty() && !cwd.startsWith("/")) {
            return ToolResult.error("cwd 必须是绝对路径")
        }
        val readOnlyRequested = args.booleanOrNull("readonly") ?: false
        if (readOnlyRequested) {
            ReadOnlyShell.rejectReason(cmd)?.let { return ToolResult.error(it) }
        }
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        val command = if (cwd.isEmpty() || cwd == "/") cmd else "cd ${quote(cwd)} && $cmd"
        val result = ctx.shell.run(command, timeoutMs)
        val text = buildJsonObject {
            put("command", command)
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("exit_code", result.exitCode)
            put("elapsed_ms", result.elapsedMs)
            put("timed_out", result.timedOut)
            put("cwd", cwd.ifEmpty { "/" })
            put("readonly", readOnlyRequested)
        }.toString()
        return ToolResult(text, isError = result.timedOut || result.exitCode != 0)
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
