package io.github.jiang990.mimir.tools

import android.content.Context
import android.os.SystemClock
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.log.LogEntry
import io.github.jiang990.mimir.log.LogLevel
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.privilege.PrivBackend
import io.github.jiang990.mimir.privilege.RestrictedBackend
import io.github.jiang990.mimir.security.Redactor
import io.github.jiang990.mimir.shell.ShellRunner
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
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

    /** 全部工具（含占位），UI 能力页与后续里程碑共用。 */
    val catalog: List<MimirTool> = listOf(
        // 自检 1：任何后端下都可用（不依赖特权）
        DiagnoseTool,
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
        JobTool,
        ClipboardGetTool,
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

    /** `tools/list` 的 result。 */
    fun listTools(): JsonObject = buildJsonObject {
        put("tools", buildJsonArray {
            visibleTools().forEach { tool ->
                add(buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("inputSchema", tool.inputSchema())
                    // 读写分离要由服务端声明，不能靠调用方自律（MCP 2025-06-18 的 annotations）
                    putJsonObject("annotations") {
                        put("title", tool.name)
                        put("readOnlyHint", tool.readOnly)
                        put("destructiveHint", tool.destructive)
                        put("idempotentHint", tool.readOnly)
                        put("openWorldHint", false)
                    }
                })
            }
        })
    }

    /**
     * 执行工具并写审计日志（参数脱敏 + 截断 200 字符）。异常与超时都归一成 [ToolResult]。
     */
    suspend fun call(tool: MimirTool, args: JsonObject, sourceIp: String?): ToolResult {
        val backend = effectiveBackend()
        if (backend.level == Level.RESTRICTED && tool.requiredCaps.isNotEmpty()) {
            val text = "当前没有可用的特权后端"
            LogBus.add(
                LogEntry(level = LogLevel.WARN, sourceIp = sourceIp, tool = tool.name, summary = text, isError = true)
            )
            return ToolResult.error(text)
        }

        // 顺序必须是「校验 → 发令牌 → 执行」：先校验，避免非法参数白走一遍审批
        tool.validate(args)?.let { reason ->
            val text = buildJsonObject {
                put("code", "invalid_arguments")
                put("tool", tool.name)
                put("error", reason)
                put("note", "参数校验未通过，未签发批准令牌")
            }.toString()
            LogBus.warn("参数校验失败：${tool.name} / $reason", sourceIp, tool.name)
            return ToolResult.error(text)
        }

        // 高危操作二次确认：第一次只发批准令牌与动作摘要，拿到 confirm 才真执行
        ApprovalPolicy.requiresApproval(tool, args)?.let { action ->
            val fingerprint = ApprovalGate.fingerprint(tool.name, args)
            val confirm = args.stringOrNull("confirm")
            if (confirm.isNullOrBlank()) {
                val token = ApprovalGate.issue(tool.name, fingerprint, action)
                val payload = buildJsonObject {
                    put("code", "approval_required")
                    put("tool", tool.name)
                    put("action", action)
                    put("arguments", args.toString())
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
            ApprovalGate.consume(confirm, tool.name, fingerprint)?.let { reason ->
                // 令牌无效时不要只回一句错误：直接把重新签发的 approval_required 一起返回，
                // 调用方照着 next_step 再调一次即可，不必自己理解牌局长什么样。
                val retryToken = ApprovalGate.issue(tool.name, fingerprint, action)
                val payload = buildJsonObject {
                    put("code", "approval_required")
                    put("tool", tool.name)
                    put("action", action)
                    put("arguments", args.toString())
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

        val startedAt = SystemClock.elapsedRealtime()
        val result = try {
            withTimeout(TOOL_TIMEOUT_MS) {
                tool.call(ToolContext(appContext, backend, shellRunner), args)
            }
        } catch (e: TimeoutCancellationException) {
            ToolResult.error("工具执行超时（${TOOL_TIMEOUT_MS}ms）")
        } catch (t: Throwable) {
            ToolResult.error("工具执行异常：${t.message ?: t.javaClass.simpleName}")
        }
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt

        LogBus.add(
            LogEntry(
                level = if (result.isError) LogLevel.ERROR else LogLevel.INFO,
                sourceIp = sourceIp,
                tool = tool.name,
                backend = backend.level.label,
                elapsedMs = elapsedMs,
                summary = "args=${Redactor.sanitize(args)} result=${Redactor.sanitizeText(result.text)}",
                isError = result.isError,
            )
        )
        return result
    }

    companion object {
        /** design.md §3：v1 工具都是短任务，上限 30s。 */
        const val TOOL_TIMEOUT_MS = 120_000L
    }
}
