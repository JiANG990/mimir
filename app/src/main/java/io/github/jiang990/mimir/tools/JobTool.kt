package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `job`（dev / sensitive）——异步长命令，绕开同步接口的 30s 上限（design.md §0.1）。
 *
 * 真正的进程管理搬到了 [JobStore]（`shell background=true` 复用同一份注册表），
 * 这里只负责 MCP 的 schema 与 JSON 组装。
 * 注意：ProcessBuilder 起的是**应用自身身份**；即便特权后端是 Root，
 * 这里的命令也**不是** root 执行，返回里用 `identity:"app"` 如实标注。
 */
object JobTool : MimirTool {

    override val name: String = "job"
    override val description: String =
        "异步执行长命令：start 返回 job_id，status 轮询尾部输出，list 列出全部，kill 强杀；以应用身份运行（非 root）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.JOB)

    override fun mutating(args: JsonObject): Boolean {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        return op == "start" || op == "kill"
    }

    override fun validate(args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（start|status|list|kill）"
        if (op !in setOf("start","status","list","kill")) return "op 非法：$op（可选 start|status|list|kill）"
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("start", "status", "list", "kill").forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                })
                put("description", "start=起一个命令 / status=查一个 job / list=列出全部 / kill=强杀")
            }
            putJsonObject("cmd") {
                put("type", "string")
                put("description", "start 必填：交给 `sh -c` 的命令串")
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "start 可选：超过该时长自动强杀，默认不限")
                put("minimum", 100)
            }
            putJsonObject("job_id") {
                put("type", "string")
                put("description", "status / kill 必填：start 返回的 job_id")
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（start|status|list|kill）")
        return when (op) {
            "start" -> start(ctx, args)
            "status" -> status(args)
            "list" -> list()
            "kill" -> kill(args)
            else -> ToolResult.error("不支持的 op：$op（可选 start|status|list|kill）")
        }
    }

    private suspend fun start(ctx: ToolContext, args: JsonObject): ToolResult {
        val cmd = args.stringOrNull("cmd")
        if (cmd.isNullOrBlank()) return ToolResult.error("start 需要参数 cmd")
        val timeoutMs = args.intOrNull("timeout_ms")?.takeIf { it > 0 }

        val jobId = try {
            withContext(Dispatchers.IO) { JobStore.start(cmd, timeoutMs) }
        } catch (t: Throwable) {
            return ToolResult.error("启动失败：${t.message ?: t.javaClass.simpleName}")
        }

        return ToolResult.ok(
            buildJsonObject {
                put("job_id", jobId)
                put("state", "running")
                put("cmd", cmd)
                put("identity", "app")
                put("backend", ctx.backend.level.label)
                put("note", "ProcessBuilder 以应用自身身份执行，不是 ${ctx.backend.level.label} 身份；需特权请用 shell 工具")
            }.toString(),
        )
    }

    private fun status(args: JsonObject): ToolResult {
        val id = args.stringOrNull("job_id")?.trim()
        if (id.isNullOrBlank()) return ToolResult.error("status 需要参数 job_id")
        val job = JobStore.status(id) ?: return ToolResult.error("找不到 job：$id")
        return ToolResult.ok(
            buildJsonObject {
                put("job_id", job.id)
                put("state", job.state)
                val code = job.exitCode
                if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                put("elapsed_ms", job.elapsedMs)
                put("stdout_tail", job.stdoutTail)
                put("stderr_tail", job.stderrTail)
                put("cmd", job.cmd)
            }.toString(),
        )
    }

    private fun list(): ToolResult = ToolResult.ok(
        buildJsonObject {
            put("jobs", buildJsonArray {
                JobStore.list().forEach { job ->
                    add(buildJsonObject {
                        put("job_id", job.id)
                        put("state", job.state)
                        val code = job.exitCode
                        if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                        put("elapsed_ms", job.elapsedMs)
                        put("cmd", job.cmd)
                    })
                }
            })
        }.toString(),
    )

    private fun kill(args: JsonObject): ToolResult {
        val id = args.stringOrNull("job_id")?.trim()
        if (id.isNullOrBlank()) return ToolResult.error("kill 需要参数 job_id")
        val job = JobStore.kill(id) ?: return ToolResult.error("找不到 job：$id")
        if (!job.killed) {
            return ToolResult.ok(
                buildJsonObject {
                    put("job_id", job.id)
                    put("state", job.state)
                    put("note", "job 已结束，未执行 kill")
                }.toString(),
            )
        }
        return ToolResult.ok(
            buildJsonObject {
                put("job_id", job.id)
                put("state", job.state)
                put("killed", true)
            }.toString(),
        )
    }
}
