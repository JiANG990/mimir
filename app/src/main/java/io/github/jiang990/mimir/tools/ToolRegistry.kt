package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.update.UpdateArtifact
import android.content.Context
import android.os.SystemClock
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.log.LogEntry
import io.github.jiang990.mimir.log.LogLevel
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.privilege.PrivBackend
import io.github.jiang990.mimir.privilege.RestrictedBackend
import io.github.jiang990.mimir.runtime.PlanAudit
import io.github.jiang990.mimir.security.Redactor
import io.github.jiang990.mimir.shell.ShellRunner
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 工具目录与过滤（design.md §5「关键规则」+ §7 `ToolRegistry`）。
 *
 * 双重过滤：
 * 1. 后端能力：`requiredCaps ⊆ backend.capabilities()` 且 `backend.canRun(name)`；
 * 2. 用户开关：工具所属能力包在 [enabledPackagesProvider] 里。
 *
 * M1 说明：20 个占位工具 `implemented = false`，默认**不会**进入 `tools/list`
 * （避免客户端调用必然失败）。若要在 M1 验证包过滤，把 [exposeUnimplemented]
 * 改为 true：它们会按包出现，调用时返回清晰的 `isError`。
 */
class ToolRegistry(
    private val appContext: Context,
    private val backendProvider: () -> PrivBackend?,
    private val enabledPackagesProvider: () -> Set<ToolPackage>,
    private val shellRunner: ShellRunner,
) {

    init {
        ScreenMetrics.init(appContext)
    }

    /**
     * `mimir://self` 与 `diagnose` 共用的完整自述：运行时快照 + 运行历史 + 进程终止原因。
     * 进程终止取证需要特权 shell，所以放在这里而不是 SelfReport 里（后者只有进程内数据）。
     */
    suspend fun selfReport(): JsonObject {
        val base = kotlinx.serialization.json.Json
            .parseToJsonElement(io.github.jiang990.mimir.diag.SelfReport.text())
            .jsonObject
        return buildJsonObject {
            base.entries.forEach { entry -> put(entry.key, entry.value) }
            put("run_history", io.github.jiang990.mimir.runtime.RunHistory.summary(appContext))
            put("process_death", ProcessDeathProbe.collect(shellRunner, appContext))
        }
    }

    /**
     * `mimir://plan-audit`：最近 [limit] 条 plan 落盘审计。
     *
     * 文件格式与上限见 [PlanAudit]；这里只读，每一行原样解析成 JSON 放进 `entries`，
     * 坏行（手工改坏/写了一半）退化成字符串而不是让整个资源读取失败。
     */
    suspend fun planAuditResource(limit: Int = 100): String {
        val n = limit.coerceIn(1, PlanAudit.MAX_TAIL_LINES)
        // 多读一条用于判断「还有更早的记录」；tail 内部会再按 MAX_TAIL_LINES 收敛
        val raw = PlanAudit.tail(appContext, n + 1)
        val truncated = raw.size > n
        val lines = if (truncated) raw.takeLast(n) else raw
        return buildJsonObject {
            put("file", "filesDir/${PlanAudit.FILE_NAME}")
            put("count", lines.size)
            put("limit", n)
            put("truncated", truncated)
            put("entries", buildJsonArray {
                lines.forEach { line ->
                    add(
                        runCatching { Json.parseToJsonElement(line) }.getOrNull()
                            ?: JsonPrimitive(line),
                    )
                }
            })
            put(
                "note",
                "按写入顺序返回最近 $n 条；truncated=true 表示本响应只含最近 $n 条，" +
                    "更早的记录仍在文件中（文件上限 256 KiB、约 200 行）。审计是事后追溯，不是人类在环。",
            )
        }.toString()
    }

    /** 全部工具（含占位），UI 能力页与后续里程碑共用。 */
    val catalog: List<MimirTool> = listOf(
        // 自检 2：任何后端下都可用（不依赖特权）
        DiagnoseTool,
        SelfCheckTool,
        // 核心 5
        ShellTool,
        ShellRoTool,
        LogcatTool,
        PkgListTool,
        PkgTool,
        ScreenTool,
        InputTool,
        // 开发 10
        FileTool,
        SettingsTool,
        SuShellTool,
        DownloadTool,
        UiTool,
        EnvTool,
        ClockTool,
        JobTool,
        ClipboardGetTool,
        UndoTool,
        ClipboardSetTool,
        AppInfoTool,
        ForwardTool,
        // 调试 4
        CrashTool,
        PerfTool,
        ActivityTool,
        MonkeyTool,
        // 架构补充 3
        NetTool,
        WaitTool,
        McpAppsTool,
        // 应用自更新
        UpdateTool,
        // 计划授权（实验功能，默认关闭；见 PlanTool）
        PlanTool,
    )

    /** 见类注释；M1 默认 false。 */
    private val exposeUnimplemented: Boolean = false

    /**
     * 后端缺失时退化成 [RestrictedBackend]（能力集为空）而不是「什么都没有」：
     * 这样不依赖特权的 `diagnose` 依然可见——后端挂掉正是最需要它的时候。
     */
    private fun effectiveBackend(): PrivBackend = backendProvider() ?: RestrictedBackend()

    fun visibleTools(): List<MimirTool> {
        val backend = effectiveBackend()
        val packages = enabledPackagesProvider()
        return catalog.filter { tool -> isVisible(tool, backend, packages) }
    }

    fun isVisible(tool: MimirTool): Boolean {
        val backend = effectiveBackend()
        return isVisible(tool, backend, enabledPackagesProvider())
    }

    private fun isVisible(tool: MimirTool, backend: PrivBackend, packages: Set<ToolPackage>): Boolean =
        (tool.implemented || exposeUnimplemented) &&
            tool.pkg in packages &&
            backend.canRun(tool.name) &&
            tool.requiredCaps.all { cap -> cap in backend.capabilities() }

    fun find(name: String): MimirTool? = catalog.firstOrNull { it.name == name }

    /**
     * 工具清单。
     *
     * 客户端每轮都会把 tools 数组带进模型请求，完整 description + inputSchema 是持续的 token 成本，
     * 所以默认返回精简清单：`description` 字段名不变，值换成每个工具的 [MimirTool.shortDescription]
     * （≤40 字），完整说明与参数细节按需读取 `mimir://tools` 资源。可选扩展参数：
     * - `verbose=true`：`description` 返回完整说明（默认是短描述）；
     * - `compact=true`：省略 inputSchema；
     * - `only=["logcat","file","dev"]`：按工具名与分组别名过滤（可混用）：
     *   `readonly`（readOnly 工具）、`device`（采集/查看设备状态的工具）、
     *   `dev` / `debug` / `core` / `apps`（对应能力包）、`all`（全部）。
     *   未知的名字与旧行为一致：匹配不到任何工具，不报错。
     * 本次模式如实写在返回的 `list_mode` 里（始终返回）。
     */
    fun listTools(params: JsonObject? = null): JsonObject {
        val compact = boolParam(params, "compact") == true
        val verbose = boolParam(params, "verbose") == true
        val only = parseOnly(params)
        val tools = visibleTools().filter { matchesOnly(it, only) }
        return buildJsonObject {
            putJsonObject("list_mode") {
                put("verbose", verbose)
                put("description_mode", if (verbose) "full" else "short")
                put("compact", compact)
                if (only != null) {
                    put("only", buildJsonArray { only.forEach { add(JsonPrimitive(it)) } })
                }
                put(
                    "note",
                    when {
                        compact && verbose ->
                            "verbose 模式返回完整 description，但 compact 仍省略了 inputSchema；参数别用猜的：对要调的工具单独再要一次清单（不传 compact）"
                        compact ->
                            "compact 模式省略了 inputSchema；description 为 ≤40 字短描述，完整说明见 mimir://tools"
                        verbose ->
                            "verbose 模式返回完整 description；清单其余部分与全量一致"
                        else ->
                            "默认精简模式：description 为 ≤40 字短描述，完整说明与参数细节见 mimir://tools（或传 verbose=true、compact=true 进一步精简）"
                    },
                )
            }
            put("tools", buildJsonArray {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("name", tool.name)
                        put("description", if (verbose) tool.description else tool.shortDescription)
                        if (!compact) put("inputSchema", tool.inputSchema())
                        // 读写分离要由服务端声明，不能靠调用方自律（MCP 2025-06-18 的 annotations）
                        putJsonObject("annotations") {
                            put("title", tool.name)
                            put("readOnlyHint", tool.readOnly)
                            put("destructiveHint", tool.destructive)
                            put("idempotentHint", tool.readOnly)
                            // 联网类工具对外部世界有可观察影响，不能一律 false
                            put("openWorldHint", io.github.jiang990.mimir.privilege.Cap.NET in tool.requiredCaps)
                        }
                    })
                }
            })
        }
    }

    /**
     * `mimir://tools` 资源：全部工具（或按 `only`/分组别名过滤后）的完整说明 + 参数 schema 文字版。
     * 返回人类可读 Markdown，供模型在需要参数细节时按需读取，替代每轮携带完整描述。
     * 过滤参数与 [listTools] 的 `only` 同源：`only` 传工具名或分组别名数组。
     */
    fun toolsResource(params: JsonObject? = null): String {
        val only = parseOnly(params)
        val tools = visibleTools().filter { matchesOnly(it, only) }
        val sb = StringBuilder()
        sb.append("# Mimir 工具完整说明\n\n")
        sb.append("当前可见 ${tools.size} 个工具")
        if (only != null) sb.append("（only=${only.joinToString(",")}）")
        sb.append("。`tools/list` 默认只返回 ≤40 字短描述，这里是完整 description 与参数 schema 文字版。\n")
        tools.forEach { tool ->
            sb.append("\n## ${tool.name}\n\n")
            sb.append("- 能力包：${tool.pkg.name.lowercase()}（${tool.pkg.label}）\n")
            sb.append("- 只读：${if (tool.readOnly) "是" else "否"}\n")
            sb.append("- 风险：${tool.risk.label}\n")
            sb.append("- 完整描述：${tool.description.replace("\n", " ")}\n")
            val schema = runCatching { tool.inputSchema() }.getOrNull()
            val properties = schema?.get("properties") as? JsonObject
            val required = (schema?.get("required") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?.toSet()
                .orEmpty()
            if (properties.isNullOrEmpty()) {
                sb.append("- 参数：无\n")
            } else {
                sb.append("- 参数：\n")
                properties.forEach { (key, value) ->
                    val prop = value as? JsonObject
                    val type = (prop?.get("type") as? JsonPrimitive)?.content ?: "any"
                    val need = if (key in required) "必填" else "可选"
                    val enumValues = (prop?.get("enum") as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        .orEmpty()
                    val desc = (prop?.get("description") as? JsonPrimitive)?.content?.replace("\n", " ").orEmpty()
                    sb.append("  - `$key`（$type，$need）")
                    if (enumValues.isNotEmpty()) sb.append("，可选值：${enumValues.joinToString("/")}")
                    if (desc.isNotBlank()) sb.append("：$desc")
                    sb.append("\n")
                }
            }
        }
        return sb.toString()
    }

    private fun boolParam(params: JsonObject?, key: String): Boolean? {
        val p = params?.get(key) as? JsonPrimitive ?: return null
        return if (p.isString) null else p.content.toBooleanStrictOrNull()
    }

    /** `only` 参数：保留原始顺序去重；未知名字保持旧行为（匹配不到任何工具，不报错）。 */
    private fun parseOnly(params: JsonObject?): List<String>? {
        val raw = (params?.get("only") as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()
        }?.filter { it.isNotEmpty() } ?: return null
        return raw.distinct()
    }

    /** 分组别名（`only` 可用，大小写不敏感）。 */
    private fun matchesOnly(tool: MimirTool, only: List<String>?): Boolean {
        if (only == null) return true
        return only.any { token ->
            val alias = token.lowercase()
            if (alias in GROUP_ALIASES) {
                when (alias) {
                    "all" -> true
                    "readonly" -> tool.readOnly
                    "device" -> tool.name in DEVICE_GROUP
                    "dev" -> tool.pkg == ToolPackage.DEV
                    "debug" -> tool.pkg == ToolPackage.DEBUG
                    "core" -> tool.pkg == ToolPackage.CORE
                    "apps" -> tool.pkg == ToolPackage.APPS
                    else -> false
                }
            } else {
                tool.name == token
            }
        }
    }

    /**
     * 执行工具并写审计日志（参数脱敏 + 截断 200 字符）。异常与超时都归一成 [ToolResult]。
     */
    suspend fun call(tool: MimirTool, args: JsonObject, sourceIp: String?): ToolResult {
        val backend = effectiveBackend()
        prechecks(tool, args, backend, sourceIp)?.let { return it }

        // 高危操作二次确认：第一次只发批准令牌与动作摘要，拿到 confirm 才真执行
        ApprovalPolicy.requiresApproval(tool, args)?.let { requestedAction ->
            // 强制放行必须出现在卡片上：同一组参数在「常规策略拒绝」与「用户显式 force」
            // 两种语境下含义完全不同，卡片不区分就等于骗批准。
            val forcedTarget = tool.forcedPath(args)
            val action = if (forcedTarget != null) {
                "强制放行受保护路径 $forcedTarget（常规策略已拒绝，本次为显式覆盖）"
            } else {
                requestedAction
            }
            val approvalCtx = ToolContext(appContext, backend, shellRunner, sourceIp)
            // 审批必须绑定「被操作对象」：只摘要参数时，同一组参数在对象被替换后依然通过。
            // 目前只有 update install 有实体对象（缓存里的 APK），其余工具返回 null。
            val artifact = if (tool.name == "update") {
                UpdateArtifact.compute(approvalCtx.appContext)
            } else {
                null
            }
            // file write/delete 也有实体对象：路径 + 当前存在性 + 大小
            val objectTarget = ApprovalBinding.objectTarget(tool.name, args)
            val fingerprint = ApprovalGate.fingerprint(tool.name, args, artifact?.first.orEmpty())
            val confirm = args.stringOrNull("confirm")
            if (confirm.isNullOrBlank()) {
                val preflightCtx = approvalCtx
                // 删一个本来就不存在的东西没有任何可批准的动作：签令牌会让「批准」
                // 这件事贬值。幂等语义由 file delete 自己返回 delete_noop。
                if (tool.name == "file" && args.stringOrNull("op")?.trim()?.lowercase() == "delete") {
                    val target = args.stringOrNull("path").orEmpty()
                    if (target.isNotBlank() && !PrivilegedFs.exists(preflightCtx, target)) {
                        return ToolResult.error(
                            buildJsonObject {
                                put("code", "delete_noop")
                                put("tool", "file")
                                put("path", target)
                                put("deleted", false)
                                put("note", "路径不存在，没有可删除的内容，未签发批准令牌")
                            }.toString(),
                        )
                    }
                }
                // 杀一个已经结束的任务同样没有可批准的动作：卡片会让人误以为还有进程要终止。
                // 与 delete_noop 同款短路，结果由 JobStore 的真实状态如实给出。
                if (tool.name == "job" && args.stringOrNull("op")?.trim()?.lowercase() == "kill") {
                    val jobId = args.stringOrNull("job_id").orEmpty().trim()
                    val snap = if (jobId.isBlank()) null else JobStore.status(jobId)
                    if (snap != null && snap.state != "running") {
                        return ToolResult.error(
                            buildJsonObject {
                                put("code", "job_not_running")
                                put("tool", "job")
                                put("job_id", snap.id)
                                put("state", snap.state)
                                snap.exitCode?.let { put("exit_code", it) }
                                put("note", "job 已结束（${snap.state}），没有进程需要终止，未签发批准令牌")
                            }.toString(),
                        )
                    }
                }
                // 顺序必须是「状态预检 → 发令牌」：令牌只是 arguments 的摘要，同一组参数
                // 恒等；若先 issue，撤销点前提已失效也会拿到一张 approval_required 卡片。
                UndoStore.preflight(preflightCtx, tool, args)?.let { return ToolResult.error(it) }
                val token = ApprovalGate.issue(tool.name, fingerprint, action)
                // 预检：把「会改什么」和「能不能回滚」一起交给审阅者
                val preview = UndoStore.preview(preflightCtx, tool, args)
                val payload = buildJsonObject {
                    put("code", "approval_required")
                    put("tool", tool.name)
                    put("action", action)
                    if (preview != null) put("preview", preview)
                    // 让审阅者看到「将安装哪个文件」：路径、大小、内容哈希、签名证书指纹
                    if (artifact != null) put("target", artifact.second)
                    if (objectTarget != null) put("target", objectTarget.json)
                    if (forcedTarget != null) put("forced", JsonPrimitive(true))
                    // 摘要覆盖了哪些内容必须可见：否则「卡片上有哈希」与「令牌绑定了哈希」
                    // 从外部无法区分，审阅者核对卡片就失去意义
                    put(
                        "bound_to",
                        ApprovalBinding.boundTo(
                            args = args,
                            target = objectTarget,
                            extraDigest = artifact?.first,
                            extraCovered = if (artifact != null) {
                                listOf("target.path", "target.size_bytes", "target.sha256", "target.signer_sha256")
                            } else {
                                emptyList()
                            },
                        ),
                    )
                    if (tool.mutating(args)) {
                        put(
                            "reversible",
                            // 快照/预览没给出可回滚证据时一律 false，绝不给绿色通行证
                            preview?.get("reversible")?.toString()?.toBooleanStrictOrNull() ?: false,
                        )
                    }
                    // 回显是镜像：大块内容只给长度和哈希，令牌仍按原始参数计算
                    put("arguments", ApprovalBinding.sanitized(args))
                    put("arguments_full_size", JsonPrimitive(args.toString().toByteArray().size))
                    put("approval_token", token)
                    put("expires_in_ms", 300_000)
                    put(
                        "next_step",
                        "审阅 action 与 arguments；确认无误后带 \"confirm\":\"<approval_token>\" 重新调用本工具，参数必须完全一致",
                    )
                }.toString()
                LogBus.warn("高危操作待批准：${tool.name} / $action", sourceIp, tool.name)
                return ToolResult.error(payload)
            }
            // 确认时重新计算对象指纹：签发后被替换的包必须拒绝，而不是照装
            if (artifact != null) {
                val nowArtifact = UpdateArtifact.compute(approvalCtx.appContext)
                if (nowArtifact == null || nowArtifact.first != artifact.first) {
                    return ToolResult.error(
                        buildJsonObject {
                            put("code", "update_artifact_changed")
                            put("tool", tool.name)
                            put("error", "待安装的更新包在审批之后发生了变化，本次批准已作废，请重新检查更新")
                            put("note", "撤销点与审批令牌都没有消耗；重新调用会基于新文件签发新的令牌")
                        }.toString(),
                    )
                }
            }
            if (objectTarget != null) {
                val now = ApprovalBinding.objectTarget(tool.name, args)
                if (now == null || now.digest != objectTarget.digest) {
                    return ToolResult.error(
                        buildJsonObject {
                            put("code", "target_changed")
                            put("tool", tool.name)
                            put("error", "被操作对象在审批之后发生了变化（存在性或大小已不同），本次批准作废")
                            put("expected_digest", objectTarget.digest)
                            put("actual_digest", now?.digest ?: "unknown")
                            put("note", "令牌未消耗；重新调用会基于当前对象状态签发新令牌")
                        }.toString(),
                    )
                }
            }
            ApprovalGate.consume(confirm, tool.name, fingerprint)?.let { reason ->
                // 令牌无效时不要只回一句错误：直接把重新签发的 approval_required 一起返回，
                // 调用方照着 next_step 再调一次即可，不必自己理解牌局长什么样。
                val retryToken = ApprovalGate.issue(tool.name, fingerprint, action)
                val payload = buildJsonObject {
                    put("code", "approval_required")
                    put("tool", tool.name)
                    put("action", action)
                    put("arguments", ApprovalBinding.sanitized(args))
                    put("approval_token", retryToken)
                    put("expires_in_ms", 300_000)
                    put("reissued", true)
                    put("previous_rejection", reason)
                    put(
                        "next_step",
                        "上一次的 confirm 未被接受（原因见 previous_rejection）；改用上面的 approval_token 作为 confirm 重新调用，参数必须完全一致",
                    )
                }.toString()
                LogBus.warn("批准校验失败，已重新签发：${tool.name} / $reason", sourceIp, tool.name)
                return ToolResult.error(payload)
            }
            LogBus.info("高危操作已批准执行：${tool.name} / $action", sourceIp, tool.name, backend.level.label)
        }

        return executeChecked(tool, args, backend, sourceIp)
    }

    /**
     * `call()` 与 [executePlanStep] 共用的执行前检查：后端能力 → 未知参数白名单 → SchemaGuard
     * → `tool.validate()` → PathGuard。
     *
     * 抽成一处是为了让「单次调用」与「计划里的一步」共用同一份判定：以后任何一侧收紧，
     * 另一侧自动生效，不会出现两份检查慢慢漂移。返回非 null 表示已拒绝（响应与审计都已写）。
     */
    private fun prechecks(
        tool: MimirTool,
        args: JsonObject,
        backend: PrivBackend,
        sourceIp: String?,
    ): ToolResult? {
        if (backend.level == Level.RESTRICTED && tool.requiredCaps.isNotEmpty()) {
            val text = "当前没有可用的特权后端"
            LogBus.add(
                LogEntry(level = LogLevel.WARN, sourceIp = sourceIp, tool = tool.name, summary = text, isError = true)
            )
            return ToolResult.error(text)
        }

        // 未知参数一律拒绝：以前 `ui {"windows":true}` 这种 schema 里根本没有的参数会被静默吞掉，
        // 调用方看到「没报错」就以为功能生效了。按每个工具自己声明的 properties 做白名单。
        val schema = try {
            tool.inputSchema()
        } catch (t: Throwable) {
            // schema 生成失败时无法做白名单与声明校验，保持原有行为交给工具自己的 validate。
            buildJsonObject { }
        }
        val declaredKeys = (schema["properties"] as? JsonObject)?.keys ?: emptySet()
        val unknownKeys = args.keys - declaredKeys - setOf("confirm")
        if (unknownKeys.isNotEmpty()) {
            val text = buildJsonObject {
                put("code", "invalid_arguments")
                put("tool", tool.name)
                put("error", "未知参数：${unknownKeys.joinToString(",")}")
                put("allowed", buildJsonArray { declaredKeys.sorted().forEach { add(JsonPrimitive(it)) } })
                put("note", "参数未在 schema 中声明，未签发批准令牌；该参数不会生效，以前的版本会静默忽略它")
            }.toString()
            LogBus.warn("未知参数：${tool.name} / ${unknownKeys.joinToString(",")}", sourceIp, tool.name)
            return ToolResult.error(text)
        }

        // schema 里声明的 required/type/enum/边界在这里兜底：以前这些只靠各工具的
        // validate 手写，漏写就会带着非法参数签出批准令牌。语义校验仍留在各工具里。
        SchemaGuard.check(tool.name, schema, args)?.let { reason ->
            val text = buildJsonObject {
                put("code", "invalid_arguments")
                put("tool", tool.name)
                put("error", reason)
                put(
                    "note",
                    if (tool.readOnly) "参数校验未通过，未执行" else "参数校验未通过，未签发批准令牌",
                )
            }.toString()
            LogBus.warn("参数校验失败：${tool.name} / $reason", sourceIp, tool.name)
            return ToolResult.error(text)
        }

        // 顺序必须是「校验 → 发令牌 → 执行」：先校验，避免非法参数白走一遍审批
        tool.validate(args)?.let { reason ->
            // 约定：validate 可以用「错误码: 说明」指定结构化错误码（例如 file 的
            // protected_path）；没有合法前缀时沿用 invalid_arguments。
            val separator = reason.indexOf(':')
            val prefix = if (separator > 0) reason.substring(0, separator) else ""
            val hasCode = prefix.isNotEmpty() && prefix.matches(Regex("[a-z][a-z0-9_]{2,40}"))
            val code = if (hasCode) prefix else "invalid_arguments"
            val message = if (hasCode) reason.substring(separator + 1).trimStart() else reason
            // note 必须与 code 语义一致：job_not_found / not_found 是「对象不存在」，
            // 说成「参数校验未通过」会误导调用方去改参数或找授权
            val note = when {
                code != "invalid_arguments" -> "前置检查未通过（$code），本次调用未执行"
                tool.readOnly -> "参数校验未通过，未执行"
                else -> "参数校验未通过，未签发批准令牌"
            }
            val text = buildJsonObject {
                put("code", code)
                put("tool", tool.name)
                put("error", message)
                put("note", note)
            }.toString()
            LogBus.warn("参数校验失败：${tool.name} / $message", sourceIp, tool.name)
            return ToolResult.error(text)
        }

        // 单点前置：任何接受 path 的写类工具都在这里过一遍受保护路径判定。
        // 各工具 validate() 里的同类调用保留为二次防线，但新增工具漏写时不会再漏判。
        PathGuard.check(tool.name, args)?.let { reason ->
            val separator = reason.indexOf(':')
            val prefix = if (separator > 0) reason.substring(0, separator) else ""
            val hasCode = prefix.isNotEmpty() && prefix.matches(Regex("[a-z][a-z0-9_]{2,40}"))
            val code = if (hasCode) prefix else "invalid_arguments"
            val message = if (hasCode) reason.substring(separator + 1).trimStart() else reason
            val text = buildJsonObject {
                put("code", code)
                put("tool", tool.name)
                put("error", message)
                put("note", "路径判定未通过，未签发批准令牌")
            }.toString()
            LogBus.warn("路径校验失败：${tool.name} / $message", sourceIp, tool.name)
            return ToolResult.error(text)
        }
        return null
    }

    /**
     * 计划授权（`plan` 工具）的单步执行入口。
     *
     * 前置检查与 [call] 完全相同（[prechecks] + [UndoStore.preflight]），区别只有一处：
     * 跳过 ApprovalGate 的签票/校验分支——计划授权在 submit 时已整份批准（令牌绑定整份
     * 清单指纹），每一步不再单独发卡。internal 且只接受已解析的 [MimirTool]：MCP 请求
     * 参数进不到这里，只有 [PlanTool] 会传入它自己校验过、且刚重算过指纹的步骤。
     */
    internal suspend fun executePlanStep(
        tool: MimirTool,
        args: JsonObject,
        planId: String,
        stepIndex: Int,
        sourceIp: String?,
    ): ToolResult {
        val backend = effectiveBackend()
        // 与 McpServer 的 tools/call 同款门禁：能力包关掉、后端不支持、缺少必需能力时，
        // 计划步骤也不能成为一个绕过 tools/list 可见性的旁路。
        if (!isVisible(tool, backend, enabledPackagesProvider())) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "tool_not_available")
                    put("tool", tool.name)
                    put("step_index", stepIndex)
                    put("error", "当前后端或能力包未启用该工具，计划步骤不执行")
                }.toString(),
            )
        }
        prechecks(tool, args, backend, sourceIp)?.let { return it }
        val ctx = ToolContext(appContext, backend, shellRunner, sourceIp)
        // submit 之后设备状态可能已变化（undo 撤销点前提、文件是否存在），执行前再预检一次；
        // preflight 不通过时不执行、不消耗撤销点，与 call() 的时序一致。
        UndoStore.preflight(ctx, tool, args)?.let { return ToolResult.error(it) }
        return executeChecked(tool, args, backend, sourceIp, auditTag = "plan_id=$planId step_index=$stepIndex ")
    }

    /**
     * plan 步骤的「被操作对象」摘要，与 [call] 审批分支里绑定的对象身份同源：
     * `update` → 缓存 APK 的 artifact 摘要；`file` write/delete → 路径+存在性+大小摘要；
     * 其余工具没有可复算的实体对象，返回 null。
     *
     * submit 时记录一次，apply 执行该步之前再算一次比对：审批之后被替换的目标不再照做。
     */
    internal suspend fun planTargetDigest(tool: MimirTool, args: JsonObject): String? {
        if (tool.name == "update") return UpdateArtifact.compute(appContext)?.first
        return ApprovalBinding.objectTarget(tool.name, args)?.digest
    }

    /**
     * 通过前置检查后的执行段：快照 → 执行 → 撤销点收尾 → 响应截断 → 审计。
     *
     * @param auditTag 计划执行时带 `plan_id` 与步骤序号（复用既有 [LogEntry.summary]），
     *   单次调用为空串。
     */
    private suspend fun executeChecked(
        tool: MimirTool,
        args: JsonObject,
        backend: PrivBackend,
        sourceIp: String?,
        auditTag: String = "",
    ): ToolResult {
        val toolCtx = ToolContext(appContext, backend, shellRunner, sourceIp)
        // 事务性：执行前落快照。拿不到快照也要让调用方知道「这一步没有退路」。
        // 只读工具没有副作用，既不需要快照，也不该在响应里塞 reversible 字段
        val snapshot = if (!tool.mutating(args)) {
            UndoStore.Snapshot(null, true, "只读操作，无副作用")
        } else {
            UndoStore.snapshot(toolCtx, tool, args)
        }

        val startedAt = SystemClock.elapsedRealtime()
        val raw = try {
            withTimeout(TOOL_TIMEOUT_MS) {
                tool.call(toolCtx, args)
            }
        } catch (e: TimeoutCancellationException) {
            ToolResult.error("工具执行超时（${TOOL_TIMEOUT_MS}ms）")
        } catch (t: Throwable) {
            ToolResult.error("工具执行异常：${t.message ?: t.javaClass.simpleName}")
        }
        // 失败的操作没有产生任何变更，撤销点必须丢弃，否则 undo list 会被空壳污染
        if (raw.isError) UndoStore.discard(toolCtx, snapshot)
        val result = capResponse(decorate(raw, snapshot, failed = raw.isError))
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt

        LogBus.add(
            LogEntry(
                level = if (result.isError) LogLevel.ERROR else LogLevel.INFO,
                sourceIp = sourceIp,
                tool = tool.name,
                backend = backend.level.label,
                elapsedMs = elapsedMs,
                summary = "${auditTag}args=${Redactor.sanitize(args)} result=${Redactor.sanitizeText(result.text)}",
                isError = result.isError,
            )
        )
        return result
    }

    /**
     * 响应体上限：超过 [ApprovalBinding.MAX_RESPONSE_BYTES] 的结果整段落盘，
     * 正文换成「有多大、去哪读」。以前超大响应会直接把 MCP 连接拖垮，
     * 或让审批卡片大到无法审阅。
     */
    private fun capResponse(result: ToolResult): ToolResult {
        val bytes = result.text.toByteArray()
        if (bytes.size <= ApprovalBinding.MAX_RESPONSE_BYTES) return result
        val sha = ApprovalBinding.sha256Hex(bytes)
        val out = java.io.File(appContext.cacheDir, "responses").apply { mkdirs() }
        val file = java.io.File(out, "resp-" + sha.take(16) + ".txt")
        val written = runCatching { file.writeBytes(bytes); true }.getOrDefault(false)
        val payload = buildJsonObject {
            put("code", "response_truncated")
            put("bytes", bytes.size)
            put("limit_bytes", ApprovalBinding.MAX_RESPONSE_BYTES)
            put("sha256", sha)
            put("is_error", result.isError)
            put("full_output_path", if (written) JsonPrimitive(file.absolutePath) else JsonNull)
            put("note", "响应体超过上限，正文未内联；读取 full_output_path 获取完整内容（本机 app 私有目录）")
        }.toString()
        return ToolResult(payload, result.isError)
    }

    /**
     * 把 undo_id / reversible 合进工具结果的 JSON 对象。
     *
     * 只对 JSON 对象结果追加字段，非对象结果保持原样（避免破坏既有格式），
     * 快照信息仍然写在响应头式的固定字段里。
     */
    private fun decorate(result: ToolResult, snapshot: UndoStore.Snapshot, failed: Boolean): ToolResult {
        // 没有 undo_id 就是「没什么可撤销」，而不是「不可回滚」——
        // 给只读工具标 reversible:false 会让人以为查询改了设备状态。
        if (snapshot.undoId == null) return result
        return try {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(result.text).jsonObject
            val merged = buildJsonObject {
                obj.entries.forEach { (k, v) -> put(k, v) }
                snapshot.undoId?.let { put("undo_id", it) }
                put("reversible", snapshot.reversible && !failed)
                put("rollback_note", if (failed) "操作失败，未产生变更（撤销点已丢弃）" else snapshot.note)
            }
            ToolResult(merged.toString(), result.isError)
        } catch (t: Throwable) {
            result
        }
    }

    companion object {
        /** design.md §3：v1 工具都是短任务，上限 30s。 */
        const val TOOL_TIMEOUT_MS = 120_000L

        /** `only` 支持的分组别名（与工具名混用）。 */
        val GROUP_ALIASES: Set<String> =
            setOf("readonly", "device", "dev", "debug", "core", "apps", "all")

        /**
         * `device` 分组：采集/查看设备状态的观测类工具（只读语义，不改变设备状态）。
         * 名单是显式清单，新增观测类工具时在此登记；文档 README 同步列出。
         */
        val DEVICE_GROUP: Set<String> = setOf(
            "diagnose",
            "logcat",
            "env",
            "clock",
            "pkg_list",
            "app_info",
            "screen",
            "ui",
            "crash",
            "perf",
            "activity",
            "net",
        )
    }
}
