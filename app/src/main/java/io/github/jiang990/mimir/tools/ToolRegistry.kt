package io.github.jiang990.mimir.tools

import android.content.Context
import android.os.SystemClock
import io.github.jiang990.mimir.log.LogBus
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
        LogcatTool,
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
        ClipboardTool,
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

    private companion object {
        /** design.md §3：v1 工具都是短任务，上限 30s。 */
        const val TOOL_TIMEOUT_MS = 120_000L
    }
}
