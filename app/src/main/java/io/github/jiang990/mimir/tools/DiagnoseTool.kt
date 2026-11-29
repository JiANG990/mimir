package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.diag.SelfReport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject

/**
 * `diagnose`：让 Mimir 陈述自己的运行时状态（监听、accept 线程、计数器、白名单、最近错误）。
 *
 * 不依赖特权后端和外部探针——它就是进程内的一次快照，所以后端挂了也照样能答，
 * 这正是「一个 MCP 服务器自己看不见自己」时最需要的那只眼睛。
 */
object DiagnoseTool : MimirTool {
    override val name = "diagnose"
    override val description =
        "读取 Mimir 自身的运行状态：监听地址、accept 线程是否在转、最近一次接入、累计连接/调用、" +
            "后端、白名单与令牌配置、最近错误、进程终止原因（am_kill 归类与冻结记录），" +
            "并给出 ok/degraded 结论与问题列表。不需要外部探针。"
    override val pkg = ToolPackage.CORE
    override val risk = RiskLevel.SAFE
    override val requiredCaps = emptySet<io.github.jiang990.mimir.privilege.Cap>()

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", "无参数；返回 Mimir 自身状态快照")
        put("properties", buildJsonObject { })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        // 把「进程生命周期」并进自述报告：被厂商电量策略杀掉时没有 crash 日志，
        // run_history 是唯一能区分「进程没了」与「网关卡住」的证据
        val base = kotlinx.serialization.json.Json
            .parseToJsonElement(SelfReport.jsonText(SelfReport.build()))
            .jsonObject
        val merged = kotlinx.serialization.json.buildJsonObject {
            base.entries.forEach { entry -> put(entry.key, entry.value) }
            put("run_history", io.github.jiang990.mimir.runtime.RunHistory.summary(ctx.appContext))
            // 「上一次是谁杀的」：freezer 冻结不产生 am_kill，FastClear/o-kill 才有
            put("process_death", ProcessDeathProbe.collect(ctx.shell, ctx.appContext))
        }
        return ToolResult.ok(merged.toString())
    }
}
