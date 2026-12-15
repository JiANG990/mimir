package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.runtime.PlanAudit
import io.github.jiang990.mimir.settings.SettingsStore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `plan`：把「N 条需要审批的操作」变成「整份清单批一次」。
 *
 * - `submit`：逐项跑完整前置检查，全过才签发 plan 令牌（不执行）；
 * - `apply`：带 plan 令牌按顺序执行，任何一步失败立即中止；
 * - `status`：查看进度（进程内保存，网关重启即失效）。
 *
 * 安全边界：
 * 1. 开关默认关闭（`SettingsStore.planEnabled`，App 状态页「实验功能」里打开），关闭时任何 op 都
 *    只返回 `plan_disabled`，不签发令牌、不执行；
 * 2. 每一步**执行时**都由 [ToolRegistry.executePlanStep] 重跑与 `call()` 相同的完整前置检查，
 *    submit 时的检查只是提前给出反馈，不构成放行依据；
 * 3. plan 令牌绑定「整份清单指纹」（见 [fingerprint]），apply 时重算比对，清单不一致直接
 *    `plan_changed`，一步都不执行；
 * 4. 不允许嵌套 `plan`，也不允许步骤自带 `confirm`；`apply` 只从进程内记录取步骤，
 *    不接受调用方重新传入的 steps（schema 里没有这个参数，带进来会被白名单拒绝）。
 */
object PlanTool : MimirTool {

    override val name: String = "plan"
    override val description: String =
        "计划授权（实验功能，默认关闭）：把多条操作合成一份清单整份批准一次。" +
            "submit 提交清单并签发 plan 令牌（不执行）；apply 带 confirm 按顺序执行，失败即中止；" +
            "status 查看进度。状态只保存在进程内，网关重启即失效"
    override val shortDescription: String = "把小步操作合成清单整份批准后顺序执行"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = emptySet()

    private const val MAX_STEPS = 20
    private const val TOKEN_TTL_MS = 300_000L

    /**
     * 整份计划的总时长上限。略低于 [ToolRegistry.TOOL_TIMEOUT_MS]，这样超时由本工具先触发、
     * 能如实报告停在哪一步，而不是被外层「工具执行超时」整段切断、丢掉停点。
     */
    private const val PLAN_TOTAL_TIMEOUT_MS = 115_000L

    /** 进程内记录保留时长；过期即丢弃（令牌本身由 [ApprovalGate] 另行过期）。 */
    private const val RECORD_TTL_MS = 15 * 60_000L
    private const val MAX_RECORDS = 64

    /** 结果摘要上限：results 里不回显整段输出。 */
    private const val SUMMARY_CHARS = 240

    private class Step(
        val tool: String,
        val args: JsonObject,
        /** submit 时被操作对象的摘要（update 的 APK / file 的路径+存在性+大小）；无实体对象为 null */
        val targetDigest: String?,
    ) {
        /** 人能读懂的单步标签：有 op 时写成 `tool.op`。 */
        fun label(): String {
            val op = args.stringOrNull("op")?.trim()?.lowercase().orEmpty()
            return if (op.isEmpty()) tool else "$tool.$op"
        }
    }

    private class Record(
        val id: String,
        val steps: List<Step>,
        val fingerprint: String,
        val action: String,
        val note: String?,
        val createdAt: Long,
    ) {
        @Volatile var state: String = "submitted"
        @Volatile var completed: Int = 0
        @Volatile var stoppedAt: Int? = null
        @Volatile var stopReason: String? = null
        @Volatile var results: List<JsonObject> = emptyList()

        /** 同一 plan 只允许一个 apply 在跑。 */
        val running = AtomicBoolean(false)
    }

    private val plans = ConcurrentHashMap<String, Record>()

    override val readOnly: Boolean = false

    /** 只有 apply 会改变设备状态；submit/status 不应该去动撤销点目录。 */
    override fun mutating(args: JsonObject): Boolean =
        args.stringOrNull("op")?.trim()?.lowercase() == "apply"

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put(
            "description",
            "submit / apply / status。steps 最多 $MAX_STEPS 项，每项 {\"tool\":\"<工具名>\",\"arguments\":{...}}；" +
                "steps 里不允许出现 plan 自身，也不允许出现 confirm 字段（整份清单由 plan 令牌批准）",
        )
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                putJsonArray("enum") {
                    add(JsonPrimitive("submit"))
                    add(JsonPrimitive("apply"))
                    add(JsonPrimitive("status"))
                }
                put(
                    "description",
                    "submit=提交清单并返回 approval_required 与 plan 令牌（不执行）；" +
                        "apply=带 plan_id 与 confirm 按顺序执行；status=查询进度",
                )
            }
            putJsonObject("steps") {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", MAX_STEPS)
                put(
                    "description",
                    "submit 必填：1..$MAX_STEPS 步，按顺序执行。每项只有 tool 与 arguments 两个字段；" +
                        "tool 是工具名（不能是 plan），arguments 是该工具的原始参数；不要自带 confirm",
                )
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("tool") {
                            put("type", "string")
                            put("description", "要执行的工具名，例如 logcat / pkg_manage")
                        }
                        putJsonObject("arguments") {
                            put("type", "object")
                            put("description", "该工具的原始参数对象；省略等同于空参数")
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("tool")) }
                }
            }
            putJsonObject("note") {
                put("type", "string")
                put("description", "submit 可选备注，会原样写入 plan 记录与审批卡片")
            }
            putJsonObject("plan_id") {
                put("type", "string")
                put("description", "submit 返回的 plan_id；apply / status 必填")
            }
            putJsonObject("confirm") {
                put("type", "string")
                put("description", "apply 必填：submit 返回的 approval_token（plan 令牌）")
            }
        }
        putJsonArray("required") { add(JsonPrimitive("op")) }
    }

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        when (args.stringOrNull("op")?.trim()?.lowercase()) {
            "submit" -> if (args["steps"] !is JsonArray) {
                return "invalid_arguments: submit 需要 steps 数组（1..$MAX_STEPS 项）"
            }
            "apply" -> {
                if (args.stringOrNull("plan_id").isNullOrBlank()) {
                    return "invalid_arguments: apply 需要 plan_id"
                }
                if (args.stringOrNull("confirm").isNullOrBlank()) {
                    return "invalid_arguments: apply 需要 confirm（submit 返回的 plan 令牌）"
                }
            }
            "status" -> if (args.stringOrNull("plan_id").isNullOrBlank()) {
                return "invalid_arguments: status 需要 plan_id"
            }
            else -> return "invalid_arguments: op 必须是 submit / apply / status"
        }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        if (!enabled(ctx)) return disabled()
        return when (args.stringOrNull("op")?.trim()?.lowercase()) {
            "submit" -> submit(ctx, args)
            "apply" -> apply(ctx, args)
            "status" -> status(args)
            else -> ToolResult.error("op 必须是 submit / apply / status")
        }
    }

    // ---- 开关 ----

    private suspend fun enabled(ctx: ToolContext): Boolean =
        SettingsStore(ctx.appContext).snapshot().planEnabled

    private fun disabled(): ToolResult = ToolResult.error(
        buildJsonObject {
            put("code", "plan_disabled")
            put("tool", name)
            put(
                "note",
                "计划授权是实验功能，默认关闭；本次没有执行任何步骤，也没有签发令牌",
            )
            put(
                "enable",
                "开关在 App 状态页「实验功能」里（SettingsStore.planEnabled，默认 false）；本工具不会修改它",
            )
        }.toString(),
    )

    // ---- submit ----

    private suspend fun submit(ctx: ToolContext, args: JsonObject): ToolResult {
        val rawSteps = args["steps"] as? JsonArray ?: return invalidStep(null, "steps 必须是数组")
        if (rawSteps.isEmpty() || rawSteps.size > MAX_STEPS) {
            return invalidStep(null, "steps 数量必须在 1..$MAX_STEPS 之间（当前 ${rawSteps.size}）")
        }
        val registry = registry(ctx)
        val steps = ArrayList<Step>(rawSteps.size)
        for ((index, element) in rawSteps.withIndex()) {
            val obj = element as? JsonObject ?: return invalidStep(index, "步骤必须是对象")
            val extraFields = obj.keys - setOf("tool", "arguments")
            if (extraFields.isNotEmpty()) {
                val reason = if ("confirm" in extraFields) {
                    "plan 的步骤不要自带 confirm（整份清单由 plan 令牌批准）"
                } else {
                    "步骤里有未声明字段：${extraFields.joinToString(",")}（只接受 tool / arguments）"
                }
                return invalidStep(index, reason)
            }
            val toolName = obj.stringOrNull("tool")?.trim().orEmpty()
            if (toolName.isEmpty()) return invalidStep(index, "缺少 tool")
            if (toolName == name) return invalidStep(index, "steps 里不允许嵌套 plan 自身")
            val tool = registry.find(toolName) ?: return invalidStep(index, "未知工具：$toolName")
            if (!tool.implemented) return invalidStep(index, "工具未实现：$toolName")
            val rawArgs = obj["arguments"]
            if (rawArgs != null && rawArgs !is JsonObject) return invalidStep(index, "arguments 必须是对象")
            val stepArgs = rawArgs as? JsonObject ?: buildJsonObject { }
            if ("confirm" in stepArgs) {
                return invalidStep(index, "plan 的步骤不要自带 confirm（整份清单由 plan 令牌批准）")
            }
            // 可见性与 tools/call 一致：能力包关闭、后端不支持、缺必需能力时一步都不许进清单
            if (!registry.isVisible(tool)) {
                return invalidStep(index, "tool_not_available: 当前后端或能力包未启用该工具：$toolName")
            }
            // 提前跑一遍前置检查只是为了把失败落到具体某一步；apply 时 executePlanStep
            // 会重跑 ToolRegistry 里同一份共享检查，这里漏判的步骤不会因此被放行。
            precheckStep(ctx, tool, stepArgs)?.let { return invalidStep(index, it) }
            val targetDigest = registry.planTargetDigest(tool, stepArgs)
            steps += Step(toolName, stepArgs, targetDigest)
        }

        prune()
        val planId = newPlanId()
        // 指纹绑定 plan_id、步骤序号与对象摘要：不同计划、不同顺序、对象不同都是不同的牌
        val fingerprint = fingerprint(planId, steps)
        val action = "计划执行 ${steps.size} 步：" + steps.joinToString(" → ") { it.label() }
        // 令牌绑定整份清单指纹；同一份清单重复 submit 会复用未过期的那枚（ApprovalGate 语义）
        val token = ApprovalGate.issue(name, fingerprint, action)
        plans[planId] = Record(
            id = planId,
            steps = steps,
            fingerprint = fingerprint,
            action = action,
            note = args.stringOrNull("note"),
            createdAt = System.currentTimeMillis(),
        )
        LogBus.info("plan 已签发（未执行）：plan_id=$planId steps=${steps.size}", null, name)
        // 落盘审计：签发了什么清单、从哪个来源 IP、每步将执行什么（参数已脱敏/截断）
        PlanAudit.record(
            ctx.appContext,
            buildJsonObject {
                put("event", "submit")
                put("ts", System.currentTimeMillis())
                put("plan_id", planId)
                put("source_ip", ctx.sourceIp?.let { JsonPrimitive(it) } ?: JsonNull)
                put("steps_count", steps.size)
                put("action", action)
                put("steps", buildJsonArray {
                    steps.forEachIndexed { index, step ->
                        add(
                            buildJsonObject {
                                put("index", index)
                                put("tool", step.tool)
                                put("arguments", ApprovalBinding.sanitized(step.args))
                                put(
                                    "target_digest",
                                    step.targetDigest?.let { JsonPrimitive(it) } ?: JsonNull,
                                )
                            },
                        )
                    }
                })
            },
        )

        val note = args.stringOrNull("note")
        return ToolResult.error(
            buildJsonObject {
                put("code", "approval_required")
                put("tool", name)
                put("plan_id", planId)
                put("steps_count", steps.size)
                put("action", action)
                put("steps", buildJsonArray {
                    steps.forEach { step ->
                        add(
                            buildJsonObject {
                                put("tool", step.tool)
                                // 回显是镜像：大块参数（cmd/text/data_b64）只给长度与哈希
                                put("arguments", ApprovalBinding.sanitized(step.args))
                            },
                        )
                    }
                })
                put("approval_token", token)
                put("expires_in_ms", TOKEN_TTL_MS)
                if (note.isNullOrBlank()) {
                    put("note", "计划状态只保存在进程内；网关重启后 plan_id 与令牌一并失效")
                } else {
                    put("note", note)
                }
                put(
                    "next_step",
                    "审阅 action 与 steps；确认后用 op=apply、plan_id=$planId、confirm=<approval_token> 重新调用。" +
                        "apply 不接受重新传入的 steps，清单以本次签发时为准",
                )
            }.toString(),
        )
    }

    // ---- apply ----

    private suspend fun apply(ctx: ToolContext, args: JsonObject): ToolResult {
        prune()
        val planId = args.stringOrNull("plan_id")?.trim().orEmpty()
        val confirm = args.stringOrNull("confirm")?.trim().orEmpty()
        val record = plans[planId] ?: return fail(
            "plan_not_found",
            "没有这个 plan_id；计划状态只保存在进程内，网关重启后失效（需要重新 submit）",
            { put("plan_id", planId) },
        )
        if (record.state != "submitted") {
            auditBlocked(ctx, planId, "plan_not_pending")
            return fail(
                "plan_not_pending",
                "这个计划已经进入 ${record.state}，不能再次 apply；请重新 submit 一份新清单",
                {
                    put("plan_id", planId)
                    put("status", record.state)
                },
            )
        }
        if (!record.running.compareAndSet(false, true)) {
            return fail(
                "plan_busy",
                "这个计划正在执行，请用 op=status 查看进度",
                { put("plan_id", planId) },
            )
        }
        try {
            // 指纹必须从「将要执行的那份清单」重算：记录在签发后被改动过就不再执行。
            val nowFingerprint = fingerprint(record.id, record.steps)
            if (nowFingerprint != record.fingerprint) {
                record.state = "aborted"
                record.stopReason = "plan_changed"
                LogBus.warn("plan 清单指纹不一致，已放弃：plan_id=$planId", null, name)
                auditBlocked(ctx, planId, "plan_changed")
                return fail(
                    "plan_changed",
                    "计划清单与签发令牌时不一致，本次不执行任何一步",
                    {
                        put("plan_id", planId)
                        put("expected_digest", record.fingerprint)
                        put("actual_digest", nowFingerprint)
                    },
                )
            }
            ApprovalGate.consume(confirm, name, nowFingerprint)?.let { reason ->
                // 沿用高危工具的「重发卡片」：把新令牌一起返回，调用方直接改用新令牌重试
                val retryToken = ApprovalGate.issue(name, nowFingerprint, record.action)
                LogBus.warn("plan 令牌校验失败，已重新签发：plan_id=$planId / $reason", null, name)
                auditBlocked(ctx, planId, "plan_token_invalid")
                return ToolResult.error(
                    buildJsonObject {
                        put("code", "plan_token_invalid")
                        put("tool", name)
                        put("plan_id", planId)
                        put("steps_count", record.steps.size)
                        put("action", record.action)
                        put("approval_token", retryToken)
                        put("expires_in_ms", TOKEN_TTL_MS)
                        put("reissued", true)
                        put("previous_rejection", reason)
                        put(
                            "next_step",
                            "上一次的 confirm 未被接受（原因见 previous_rejection）；改用上面的 approval_token 作为 confirm " +
                                "配合同一个 plan_id 重新调用 apply",
                        )
                    }.toString(),
                )
            }
            // 先置 running：进程中途被杀时 status 不会伪装成「跑完了」
            record.state = "running"
            LogBus.info("plan 开始执行：plan_id=$planId steps=${record.steps.size}", null, name)

            val registry = registry(ctx)
            val results = ArrayList<JsonObject>(record.steps.size)
            var completed = 0
            var stoppedAt: Int? = null
            var stopReason: String? = null
            var inFlight = 0

            val finishedInTime = withTimeoutOrNull(PLAN_TOTAL_TIMEOUT_MS) {
                for ((index, step) in record.steps.withIndex()) {
                    inFlight = index
                    val tool = registry.find(step.tool)
                    val result = if (tool == null) {
                        ToolResult.error(
                            buildJsonObject {
                                put("code", "plan_invalid")
                                put("tool", step.tool)
                                put("error", "工具不存在：${step.tool}")
                            }.toString(),
                        )
                    } else {
                        // 对象复算：审批之后被替换的目标不再照做（与 call() 的 target_changed 同款）
                        val actualDigest = registry.planTargetDigest(tool, step.args)
                        if (actualDigest != step.targetDigest) {
                            ToolResult.error(
                                buildJsonObject {
                                    put(
                                        "code",
                                        if (step.tool == "update") "update_artifact_changed" else "target_changed",
                                    )
                                    put("tool", step.tool)
                                    put("step_index", index)
                                    put("error", "被操作对象在整份批准之后发生了变化，这一步不执行")
                                    put("expected_digest", step.targetDigest ?: "none")
                                    put("actual_digest", actualDigest ?: "none")
                                }.toString(),
                            )
                        } else {
                            // 步骤级审计沿用本次调用的真实来源 IP（ToolContext 透传）
                            registry.executePlanStep(tool, step.args, planId, index, ctx.sourceIp)
                        }
                    }
                    results += stepResult(index, step, result)
                    if (result.isError) {
                        stoppedAt = index
                        stopReason = describe(result)
                        LogBus.warn(
                            "plan 中止：plan_id=$planId step_index=$index tool=${step.tool} / $stopReason",
                            null,
                            step.tool,
                        )
                        break
                    }
                    completed = index + 1
                    record.completed = completed
                }
                true
            }

            if (finishedInTime == null) {
                stoppedAt = inFlight
                // 该步在取消点被切断：可能已经产生副作用，如实标记 unknown，避免调用方当它没跑过而重试
                results += buildJsonObject {
                    put("index", inFlight)
                    put("tool", record.steps.getOrNull(inFlight)?.tool.orEmpty())
                    put("ok", false)
                    put("state", "unknown")
                    put("code", "plan_step_interrupted")
                    put(
                        "note",
                        "这一步在总时长上限处被中断，是否已产生副作用未知；重试前请先自行核对设备状态",
                    )
                }
                stopReason =
                    "整份计划超过 ${PLAN_TOTAL_TIMEOUT_MS / 1000}s 总时长上限，已中止；第 $inFlight 步未完成（0 基索引）"
                LogBus.warn("plan 超时中止：plan_id=$planId step_index=$inFlight", null, name)
            }

            record.completed = completed
            record.stoppedAt = stoppedAt
            record.stopReason = stopReason
            record.results = results
            record.state = if (stoppedAt == null && completed == record.steps.size) "finished" else "aborted"
            LogBus.info(
                "plan 结束：plan_id=$planId status=${record.state} completed=$completed/${record.steps.size}",
                null,
                name,
            )
            // 落盘审计：apply 的终态与每一步摘要（含真实来源 IP）
            PlanAudit.record(
                ctx.appContext,
                buildJsonObject {
                    put("event", "apply")
                    put("ts", System.currentTimeMillis())
                    put("plan_id", planId)
                    put("source_ip", ctx.sourceIp?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("status", record.state)
                    put("completed_steps", completed)
                    put("steps_count", record.steps.size)
                    put("stopped_at", stoppedAt?.let { JsonPrimitive(it) } ?: JsonNull)
                    put(
                        "stop_reason",
                        stopReason?.let {
                            JsonPrimitive(
                                truncate(io.github.jiang990.mimir.security.Redactor.sanitizeText(it), 200),
                            )
                        } ?: JsonNull,
                    )
                    put("results", buildJsonArray { results.forEach { add(auditResult(it)) } })
                },
            )

            val payload = buildJsonObject {
                put("code", if (record.state == "finished") "plan_finished" else "plan_aborted")
                put("tool", name)
                put("plan_id", planId)
                put("status", record.state)
                put("steps_count", record.steps.size)
                put("completed_steps", completed)
                stoppedAt?.let { put("stopped_at", it) }
                stopReason?.let { put("stop_reason", it) }
                put("results", buildJsonArray { results.forEach { add(it) } })
                put(
                    "note",
                    if (record.state == "finished") {
                        "清单已全部执行完成；每步的完整输出见各工具自己的返回，这里只有摘要"
                    } else {
                        "失败即中止：后续步骤未执行；已完成步骤的摘要见 results"
                    },
                )
            }.toString()
            return ToolResult(payload, isError = record.state != "finished")
        } finally {
            record.running.set(false)
        }
    }

    // ---- status ----

    private fun status(args: JsonObject): ToolResult {
        prune()
        val planId = args.stringOrNull("plan_id")?.trim().orEmpty()
        val record = plans[planId] ?: return fail(
            "plan_not_found",
            "没有这个 plan_id；计划状态只保存在进程内，网关重启后失效",
            { put("plan_id", planId) },
        )
        return ToolResult.ok(
            buildJsonObject {
                put("code", "plan_status")
                put("tool", name)
                put("plan_id", record.id)
                put("status", record.state)
                put("steps_count", record.steps.size)
                put("completed_steps", record.completed)
                record.stoppedAt?.let { put("stopped_at", it) }
                record.stopReason?.let { put("stop_reason", it) }
                put("action", record.action)
                record.note?.takeIf { it.isNotBlank() }?.let { put("note", it) }
                put("age_ms", System.currentTimeMillis() - record.createdAt)
                put("results", buildJsonArray { record.results.forEach { add(it) } })
                put("persistence", "进程内保存：网关重启后 plan_id、状态与令牌全部失效")
            }.toString(),
        )
    }

    // ---- 辅助 ----

    /**
     * 只用来「按名字解析工具对象」并复用 [ToolRegistry.executePlanStep]。
     * enabledPackages 传空集：这里不查可见性，与 McpServer 按名字 find 的语义一致。
     */
    private suspend fun registry(ctx: ToolContext): ToolRegistry {
        // 能力包必须传真实值：传空集会绕过状态页里「关掉某个能力包」的意图。
        val packages = SettingsStore(ctx.appContext).snapshot().enabledPackages
        return ToolRegistry(
            appContext = ctx.appContext,
            backendProvider = { ctx.backend },
            enabledPackagesProvider = { packages },
            shellRunner = ctx.shell,
        )
    }

    /**
     * submit 时的单步预检：未知参数白名单 → SchemaGuard → `tool.validate()` → PathGuard →
     * [UndoStore.preflight]，顺序与 [ToolRegistry] 的集中检查一致。
     *
     * 返回失败说明（可能是 `code: 说明` 或 preflight 的 JSON）；null = 通过。
     */
    private suspend fun precheckStep(ctx: ToolContext, tool: MimirTool, args: JsonObject): String? {
        val schema = try {
            tool.inputSchema()
        } catch (t: Throwable) {
            buildJsonObject { }
        }
        val declaredKeys = (schema["properties"] as? JsonObject)?.keys ?: emptySet()
        val unknownKeys = args.keys - declaredKeys - setOf("confirm")
        if (unknownKeys.isNotEmpty()) {
            return "invalid_arguments: 未知参数：${unknownKeys.joinToString(",")}"
        }
        SchemaGuard.check(tool.name, schema, args)?.let { return "invalid_arguments: $it" }
        tool.validate(args)?.let { return it }
        PathGuard.check(tool.name, args)?.let { return it }
        UndoStore.preflight(ctx, tool, args)?.let { return it }
        return null
    }

    /**
     * 整份清单指纹：`plan_id` + 每步（序号、工具名、参数摘要、被操作对象摘要）逐行拼接后取
     * sha256。顺序敏感 —— 同一批步骤换个顺序是另一份清单、另一枚令牌；对象摘要进指纹，
     * 审批时看到的 APK / 文件状态也被绑进令牌。
     */
    private fun fingerprint(planId: String, steps: List<Step>): String {
        val body = buildString {
            append(planId).append('\n')
            steps.forEachIndexed { index, step ->
                append(index).append('|').append(step.tool).append('|')
                append(ApprovalGate.fingerprint(step.tool, step.args, step.targetDigest.orEmpty()))
                append('\n')
            }
        }
        return ApprovalBinding.sha256Hex(body.toByteArray())
    }

    private fun newPlanId(): String {
        while (true) {
            val id = "plan-" + UUID.randomUUID().toString().replace("-", "").take(12)
            if (!plans.containsKey(id)) return id
        }
    }

    private fun invalidStep(index: Int?, reason: String): ToolResult = fail(
        "plan_invalid",
        reason,
        {
            if (index != null) put("failed_step_index", index)
            put("note", "整份计划未通过前置检查，未签发令牌，也不会执行任何一步")
        },
    )

    private fun fail(code: String, error: String, extra: JsonObjectBuilder.() -> Unit = {}): ToolResult =
        ToolResult.error(
            buildJsonObject {
                put("code", code)
                put("tool", name)
                put("error", error)
                extra()
            }.toString(),
        )

    /** apply 被挡下时记一条：调用方拿到的拒绝也要有落盘痕迹。 */
    private suspend fun auditBlocked(ctx: ToolContext, planId: String, code: String) {
        PlanAudit.record(
            ctx.appContext,
            buildJsonObject {
                put("event", "apply_blocked")
                put("ts", System.currentTimeMillis())
                put("plan_id", planId)
                put("source_ip", ctx.sourceIp?.let { JsonPrimitive(it) } ?: JsonNull)
                put("code", code)
            },
        )
    }

    /** 审计里的单步结果：只留 index / tool / ok / summary（summary 再截断一次）。 */
    private fun auditResult(result: JsonObject): JsonObject = buildJsonObject {
        result["index"]?.let { put("index", it) }
        put("tool", result.stringOrNull("tool").orEmpty())
        put("ok", (result["ok"] as? JsonPrimitive)?.content?.toBoolean() ?: false)
        // 审计是长期落盘文件：摘要先过一遍脱敏再截断，避免把 token/password 类内容存到磁盘上
        put(
            "summary",
            truncate(
                io.github.jiang990.mimir.security.Redactor.sanitizeText(
                    result.stringOrNull("summary").orEmpty(),
                ),
                SUMMARY_CHARS,
            ),
        )
    }

    private fun truncate(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take(maxChars) + "…"

    private fun stepResult(index: Int, step: Step, result: ToolResult): JsonObject = buildJsonObject {
        put("index", index)
        put("tool", step.tool)
        put("ok", !result.isError)
        val text = result.text.trim()
        put("summary", if (text.length <= SUMMARY_CHARS) text else text.take(SUMMARY_CHARS) + "…")
    }

    /** 停止原因：尽量带上结构化 code，正文截断，避免把大段输出塞回 status。 */
    private fun describe(result: ToolResult): String {
        val text = result.text.trim()
        val code = runCatching {
            (Json.parseToJsonElement(text) as? JsonObject)?.stringOrNull("code")
        }.getOrNull()
        val snippet = if (text.length <= SUMMARY_CHARS) text else text.take(SUMMARY_CHARS) + "…"
        return if (code != null) "[$code] $snippet" else snippet
    }

    /** 清掉过期记录，并把总量压到上限内；正在执行的记录不动。 */
    private fun prune() {
        val now = System.currentTimeMillis()
        plans.entries.removeIf { now - it.value.createdAt > RECORD_TTL_MS && !it.value.running.get() }
        if (plans.size > MAX_RECORDS) {
            plans.entries
                .filter { !it.value.running.get() }
                .sortedBy { it.value.createdAt }
                .take(plans.size - MAX_RECORDS)
                .forEach { plans.remove(it.key) }
        }
    }
}
