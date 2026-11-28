package io.github.jiang990.heimdall.tools

import android.content.Context
import android.os.SystemClock
import io.github.jiang990.heimdall.log.LogBus
import io.github.jiang990.heimdall.log.LogEntry
import io.github.jiang990.heimdall.log.LogLevel
import io.github.jiang990.heimdall.privilege.PrivBackend
import io.github.jiang990.heimdall.security.Redactor
import io.github.jiang990.heimdall.shell.ShellRunner
import io.github.jiang990.heimdall.state.GatewayState
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
    val catalog: List<HeimdallTool> = listOf(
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

    fun visibleTools(): List<HeimdallTool> {
        val backend = backendProvider() ?: return emptyList()
        val packages = enabledPackagesProvider()
        return catalog.filter { tool -> isVisible(tool, backend, packages) }
    }

    fun isVisible(tool: HeimdallTool): Boolean {
        val backend = backendProvider() ?: return false
        return isVisible(tool, backend, enabledPackagesProvider())
    }

    private fun isVisible(tool: HeimdallTool, backend: PrivBackend, packages: Set<ToolPackage>): Boolean =
        (tool.implemented || exposeUnimplemented) &&
            tool.pkg in packages &&
            backend.canRun(tool.name) &&
            tool.requiredCaps.all { cap -> cap in backend.capabilities() }

    fun find(name: String): HeimdallTool? = catalog.firstOrNull { it.name == name }

    /** `tools/list` 的 result。 */
    fun listTools(): JsonObject = buildJsonObject {
        put("tools", buildJsonArray {
            visibleTools().forEach { tool ->
                add(buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("inputSchema", tool.inputSchema())
                })
            }
        })
    }

    /**
     * 执行工具并写审计日志（参数脱敏 + 截断 200 字符）。异常与超时都归一成 [ToolResult]。
     */
    suspend fun call(tool: HeimdallTool, args: JsonObject, sourceIp: String?): ToolResult {
        val backend = backendProvider()
        if (backend == null) {
            val text = "当前没有可用的特权后端"
            LogBus.add(
                LogEntry(level = LogLevel.WARN, sourceIp = sourceIp, tool = tool.name, summary = text, isError = true)
            )
            return ToolResult.error(text)
        }

        GatewayState.callCount.update { it + 1 }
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
        const val TOOL_TIMEOUT_MS = 30_000L
    }
}
