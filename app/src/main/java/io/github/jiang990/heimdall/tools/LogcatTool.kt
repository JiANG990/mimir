package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import io.github.jiang990.heimdall.mcp.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.jiang990.heimdall.mcp.stringOrNull

/**
 * `logcat`（core / safe）——读取设备日志（design.md §6.8）。
 *
 * 命令：`logcat -d -t <lines>`，可选 `--pid`。`filter` 在服务端做子串过滤，
 * 避免把整个缓冲区回传给客户端。
 */
object LogcatTool : HeimdallTool {

    override val name: String = "logcat"
    override val description: String = "读取最近 logcat 日志；支持关键字过滤与按 pid 过滤，安全工具"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.SHELL, Cap.LOGCAT)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("lines") {
                put("type", "integer")
                put("description", "返回最近多少行，默认 200，最大 2000")
                put("minimum", 1)
                put("maximum", 2000)
                put("default", 200)
            }
            putJsonObject("filter") {
                put("type", "string")
                put("description", "可选：只保留包含该子串的行（不区分大小写）")
            }
            putJsonObject("pid") {
                put("type", "integer")
                put("description", "可选：只读取指定进程的日志，0 表示不限")
                put("minimum", 0)
                put("default", 0)
            }
        }
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val lines = (args.intOrNull("lines") ?: 200).coerceIn(1, 2000)
        val pid = (args.intOrNull("pid") ?: 0).coerceAtLeast(0)
        val filter = args.stringOrNull("filter")?.trim()?.takeIf { it.isNotEmpty() }

        val command = buildString {
            append("logcat -d -t ").append(lines)
            if (pid > 0) append(" --pid=").append(pid)
        }
        val result = ctx.shell.run(command, timeoutMs = 20_000)

        if (result.timedOut || result.exitCode != 0) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "logcat 执行失败")
                    put("stderr", result.stderr.ifBlank { "exit_code=${result.exitCode}" })
                }.toString(),
            )
        }

        val filtered = if (filter == null) {
            result.stdout
        } else {
            result.stdout.lineSequence()
                .filter { it.contains(filter, ignoreCase = true) }
                .joinToString("\n")
        }
        val text = filtered.ifBlank {
            if (filter == null) "（logcat 无输出）" else "（没有匹配 `$filter` 的日志行）"
        }
        return ToolResult.ok(text)
    }
}
