package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.shell.ShellOutput
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `shell`（core / dangerous）——以当前特权后端身份执行命令（design.md §6.2）。
 *
 * Root 档 = uid 0；Shizuku 档 = uid 2000。无 root 用户至少能用这个工具（M2 验收）。
 * 只读查询请用独立工具 `shell_ro`（本工具不再有 `readonly` 参数）。
 */
object ShellTool : MimirTool {

    override val name: String = "shell"
    override val description: String =
        "以当前特权后端身份执行 shell 命令（Root=uid 0 / Shizuku=uid 2000），危险工具；只读查询请用 shell_ro"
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
                put("description", "同步模式超时毫秒，默认 15000，上限 30000；background=true 时表示超时强杀，默认不限")
                put("minimum", 100)
                put("maximum", ShellRunner.MAX_TIMEOUT_MS)
                put("default", ShellRunner.DEFAULT_TIMEOUT_MS)
            }
            putJsonObject("background") {
                put("type", "boolean")
                put("description", "登记为后台任务并立刻返回 job_id（用 job 工具 op=status 轮询）；后台任务以应用身份运行，不是后端的 root 身份")
                put("default", false)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("cmd")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val cmd = args.stringOrNull("cmd")
        if (cmd.isNullOrBlank()) return ToolResult.error("缺少参数 cmd")
        val background = args.booleanOrNull("background") ?: false

        if (background) return startBackground(ctx, cmd, args.intOrNull("timeout_ms"))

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

    private suspend fun startBackground(ctx: ToolContext, cmd: String, rawTimeoutMs: Int?): ToolResult {
        val timeoutMs = rawTimeoutMs?.takeIf { it > 0 }
        val jobId = try {
            withContext(Dispatchers.IO) { JobStore.start(cmd, timeoutMs) }
        } catch (t: Throwable) {
            return ToolResult.error("启动后台任务失败：${t.message ?: t.javaClass.simpleName}")
        }
        return ToolResult.ok(
            buildJsonObject {
                put("job_id", jobId)
                put("state", "running")
                put("poll", "用 job 工具 op=status 轮询")
                put("identity", "app")
                put("backend", ctx.backend.level.label)
                put(
                    "note",
                    "后台任务由 ProcessBuilder 以应用自身身份执行，不是 ${ctx.backend.level.label} 身份；" +
                        "要 root 身份的长任务，请用 su_shell 分步执行",
                )
            }.toString(),
        )
    }
}
