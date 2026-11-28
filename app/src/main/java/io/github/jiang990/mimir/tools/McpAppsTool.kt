package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `mcp_apps`（apps / sensitive）——已登记的 App MCP 端点列表（design.md §0.4）。
 *
 * 现状：仓库里**没有**端点登记表，也没有 `POST /proxy/{name}/mcp` 路由，
 * 所以 `list` 只能返回空列表 + 说明，绝不编造端点。等网关侧做出登记表后，
 * 这里再读表填充 `endpoints`；代理转发属于网关的职责，不在本工具内实现。
 */
object McpAppsTool : MimirTool {

    override val name: String = "mcp_apps"
    override val description: String =
        "列出已登记的 App MCP 端点。当前版本仓库里还没有端点登记表与代理路由，" +
            "因此返回 endpoints:[] 和说明；网关自身的监听状态附在 gateway 字段。"
    override val pkg: ToolPackage = ToolPackage.APPS
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.MCP_APPS)

    /** 只返回列表与说明，没有任何写操作，标 RO 才与实际语义一致。 */
    override val readOnly: Boolean = true

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "操作：list=列出已登记的 App MCP 端点（当前唯一支持的操作）")
                put("enum", buildJsonArray { add(JsonPrimitive("list")) })
                put("default", "list")
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrEmpty()) return@withContext ToolResult.error("缺少参数 op（当前仅支持 list）")
        if (op != "list") return@withContext ToolResult.error("不支持的 op：$op（当前仅支持 list）")

        val text = buildJsonObject {
            put("endpoints", buildJsonArray { })
            put("note", "代理路由由网关在后续版本提供")
            putJsonObject("gateway") {
                put("running", GatewayState.running.value)
                put("listen_address", GatewayState.listenAddress.value ?: "")
                put("backend", GatewayState.backendLabel.value)
            }
        }.toString()
        ToolResult.ok(text)
    }
}
