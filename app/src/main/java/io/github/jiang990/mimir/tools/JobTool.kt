package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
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
    override val shortDescription: String = "异步执行长命令，支持状态轮询、列表与强杀"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.JOB)

    /** job_id 白名单：与 [JobStore] 生成的 `job-<序号>` 格式一致，同时拒绝路径/命令注入字符。 */
    private val JOB_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

    /** 与 shell / su_shell 共用同一定义，避免三处各写一份再次漏改。 */
    private const val MAX_CMD_CHARS = CmdArgs.MAX_CMD_CHARS

    override fun mutating(args: JsonObject): Boolean {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        return op == "start" || op == "kill"
    }

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（start|status|list|kill）"
        if (op !in setOf("start","status","list","kill")) return "op 非法：$op（可选 start|status|list|kill）"

        // 值域校验必须在签发批准令牌之前完成：空 cmd、空/非法 job_id 都不能
        // 被包装成一条正常申请送给人审阅。
        when (op) {
            "start" -> {
                val cmd = args.stringOrNull("cmd")
                if (cmd.isNullOrBlank()) return "start 需要参数 cmd（不能为空白）"
                // 长度上限同样必须在签发批准令牌之前拦住
                CmdArgs.lengthError(cmd)?.let { return it }
            }
            "status", "kill" -> {
                val id = args.stringOrNull("job_id")?.trim()
                if (id.isNullOrBlank()) return "$op 需要参数 job_id"
                if (!JOB_ID_PATTERN.matches(id)) {
                    return "job_id 非法：$id（合法格式：字母/数字/下划线/连字符，1-64 字符）"
                }
                // kill 是破坏性操作：存在性检查也放在令牌之前，避免不存在的 job
                // 也走一遍人审。JobStore 是进程内单例、不依赖 ToolContext，
                // 因此 validate 阶段可以直接查询；JobStore 不清理已结束任务，
                // 这里不会误杀「刚好结束」的 id。
                // 格式非法=参数错（invalid_arguments）；格式合法但查不到=语义故障 job_not_found
                if (op == "kill" && JobStore.status(id) == null) return "job_not_found: 找不到 job：$id"
            }
        }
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
                put("description", "start 必填：交给 `sh -c` 的命令串（上限 $MAX_CMD_CHARS 字符）")
                put("maxLength", MAX_CMD_CHARS)
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "start 可选：超过该时长自动强杀，默认不限")
                put("minimum", 100)
            }
            putJsonObject("root") {
                put("type", "boolean")
                put(
                    "description",
                    "仅 start 可用：默认 false = 以应用自身身份执行；true = 经特权后端以 root 身份执行。" +
                        "审批条件不变（start 仍必须批准令牌），只是改审批通过后的执行身份；需要 Root 后端与 SHELL 能力",
                )
                put("default", false)
            }
            putJsonObject("job_id") {
                put("type", "string")
                put("description", "status / kill 必填：start 返回的 job_id（1-64 个字母/数字/下划线/连字符）")
                put("minLength", 1)
                put("maxLength", 64)
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（start|status|list|kill）")
        return when (op) {
            "start" -> start(ctx, args)
            "status" -> status(ctx, args)
            "list" -> list(ctx)
            "kill" -> kill(ctx, args)
            else -> ToolResult.error("不支持的 op：$op（可选 start|status|list|kill）")
        }
    }

    private suspend fun start(ctx: ToolContext, args: JsonObject): ToolResult {
        val cmd = args.stringOrNull("cmd")
        if (cmd.isNullOrBlank()) return ToolResult.error("start 需要参数 cmd")
        val timeoutMs = args.intOrNull("timeout_ms")?.takeIf { it > 0 }
        if (args.booleanOrNull("root") == true) return startRoot(ctx, cmd, timeoutMs)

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

    /** root 任务：身份与副作用都如实标注，别把 root 说成 app。 */
    private suspend fun startRoot(ctx: ToolContext, cmd: String, timeoutMs: Int?): ToolResult {
        if (io.github.jiang990.mimir.privilege.Cap.SHELL !in ctx.backend.capabilities()) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "shell_capability_missing")
                    put("error", "当前后端不支持 shell，无法以 root 执行")
                    put("backend", ctx.backend.level.label)
                    put("note", "root=true 未生效，本次没有启动任何进程；去掉 root 可以应用身份执行")
                }.toString(),
            )
        }
        if (ctx.backend.level != io.github.jiang990.mimir.privilege.Level.ROOT) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "root_required")
                    put("error", "root=true 需要 Root 后端，当前为 ${ctx.backend.level.label}")
                    put("backend", ctx.backend.level.label)
                    put("note", "不降级成应用身份执行；无 Root 时请去掉 root")
                }.toString(),
            )
        }
        val jobId = try {
            RootJobStore.start(cmd, timeoutMs, ctx.shell, ctx.appContext.cacheDir)
        } catch (t: Throwable) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "job_start_failed")
                    put("error", t.message ?: t.javaClass.simpleName)
                }.toString(),
            )
        }
        return ToolResult.ok(
            buildJsonObject {
                put("job_id", jobId)
                put("state", "running")
                put("cmd", cmd)
                put("identity", "root")
                put("backend", ctx.backend.level.label)
                put(
                    "note",
                    "经特权后端以 root 身份异步执行；输出靠轮询读文件，超过 64 KiB 只保留尾部；" +
                        "kill 终止的是外层 sh 的 pid，命令内部再 fork 的子进程不保证被一并终止",
                )
            }.toString(),
        )
    }

    private suspend fun status(ctx: ToolContext, args: JsonObject): ToolResult {
        val id = args.stringOrNull("job_id")?.trim()
        if (id.isNullOrBlank()) return ToolResult.error("status 需要参数 job_id")
        val root = RootJobStore.status(id, ctx.shell)
        if (root != null) {
            return ToolResult.ok(
                buildJsonObject {
                    put("job_id", root.id)
                    put("state", root.state)
                    val code = root.exitCode
                    if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                    put("elapsed_ms", root.elapsedMs)
                    put("stdout_tail", root.stdoutTail)
                    put("stderr_tail", root.stderrTail)
                    put("cmd", root.cmd)
                    put("identity", "root")
                    put("pid", root.pid)
                }.toString(),
            )
        }
        val job = JobStore.status(id) ?: return jobNotFound(id, "status")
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
                put("identity", "app")
            }.toString(),
        )
    }

    private suspend fun list(ctx: ToolContext): ToolResult {
        val roots = RootJobStore.list(ctx.shell)
        val entries = buildJsonArray {
            roots.forEach { job ->
                add(buildJsonObject {
                    put("job_id", job.id)
                    put("state", job.state)
                    val code = job.exitCode
                    if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                    put("elapsed_ms", job.elapsedMs)
                    put("cmd", job.cmd)
                    put("identity", "root")
                })
            }
            JobStore.list().forEach { job ->
                add(buildJsonObject {
                    put("job_id", job.id)
                    put("state", job.state)
                    val code = job.exitCode
                    if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                    put("elapsed_ms", job.elapsedMs)
                    put("cmd", job.cmd)
                    put("identity", "app")
                })
            }
        }
        return ToolResult.ok(buildJsonObject { put("jobs", entries) }.toString())
    }

    /** 资源不存在统一错误码：与 undo_not_found 对齐，status / kill 两处共用。 */
    private fun jobNotFound(jobId: String, op: String): ToolResult = ToolResult.error(
        buildJsonObject {
            put("code", "job_not_found")
            put("job_id", jobId)
            put("op", op)
            put("error", "找不到 job：$jobId")
            put("note", "该 job_id 不存在或已从进程内注册表移除，请用 op=list 查看当前任务")
        }.toString(),
    )

    private suspend fun kill(ctx: ToolContext, args: JsonObject): ToolResult {
        val id = args.stringOrNull("job_id")?.trim()
        if (id.isNullOrBlank()) return ToolResult.error("kill 需要参数 job_id")
        val rootJob = RootJobStore.kill(id, ctx.shell)
        if (rootJob != null) {
            return if (!rootJob.killed) {
                ToolResult.ok(
                    buildJsonObject {
                        put("job_id", rootJob.id)
                        put("state", rootJob.state)
                        put("note", "job 已结束，未执行 kill")
                    }.toString(),
                )
            } else {
                ToolResult.ok(
                    buildJsonObject {
                        put("job_id", rootJob.id)
                        put("state", rootJob.state)
                        put("killed", true)
                        put("identity", "root")
                    }.toString(),
                )
            }
        }
        val job = JobStore.kill(id) ?: return jobNotFound(id, "kill")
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
                put("identity", "app")
            }.toString(),
        )
    }
}
