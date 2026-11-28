package io.github.jiang990.mimir.mcp

import io.github.jiang990.mimir.diag.SelfReport
import io.github.jiang990.mimir.state.GatewayState
import io.github.jiang990.mimir.tools.ToolRegistry
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** JSON-RPC 层错误：由 [McpServer] 统一转换成 `error` 响应。 */
class McpRpcException(val code: Int, override val message: String) : Exception(message)

/**
 * 交给 HTTP 层的处理结果。
 *
 * @param status HTTP 状态码
 * @param body JSON 响应体；null 表示空 body（202 通知 / 404 会话失效）
 * @param newSessionId 仅在 initialize 时非空，需要回填 `Mcp-Session-Id` 响应头
 */
data class McpResult(
    val status: Int,
    val body: String?,
    val newSessionId: String? = null,
)

/**
 * MCP 协议层（design.md §3）：只处理 JSON-RPC 方法，不感知 HTTP。
 *
 * 已实现：initialize / notifications/initialized / tools/list / tools/call / ping；
 * 其余方法统一 -32601。
 */
class McpServer(
    private val registry: ToolRegistry,
    private val sessions: SessionStore,
    private val serverVersion: String,
) {

    suspend fun handle(body: String, sessionId: String?, sourceIp: String?): McpResult {
        val root = runCatching { mcpJson.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return McpResult(
                status = 200,
                body = errorResponse(null, RpcErrorCode.PARSE_ERROR, "请求体不是合法的 JSON 对象").toString(),
            )

        val id = root["id"]
        val method = root.stringOrNull("method")
            ?: return McpResult(
                status = 200,
                body = errorResponse(id, RpcErrorCode.INVALID_REQUEST, "缺少 method").toString(),
            )

        // 没有 id 或 id 为 null → 通知，不返回 JSON-RPC 响应
        if (id == null || id is JsonNull) {
            if (method == "notifications/initialized" && sessionId != null) {
                sessions.touch(sessionId)
            }
            return McpResult(status = 202, body = null)
        }

        if (method == "initialize") {
            val newSession = sessions.create()
            // 会话建立后立即可见（在生成响应之前写入）
            GatewayState.sessionCount.value = sessions.count()
            return McpResult(
                status = 200,
                body = successResponse(id, initializeResult()).toString(),
                newSessionId = newSession,
            )
        }

        // 除 initialize 外都必须带有效会话；失效时按 MCP 规范返回 404，客户端应重新 initialize
        if (sessionId == null || !sessions.touch(sessionId)) {
            return McpResult(status = 404, body = null)
        }

        val params = root["params"] as? JsonObject ?: JsonObject(emptyMap())
        val result = try {
            dispatch(method, params, sourceIp)
        } catch (e: McpRpcException) {
            return McpResult(status = 200, body = errorResponse(id, e.code, e.message).toString())
        } catch (t: Throwable) {
            return McpResult(
                status = 200,
                body = errorResponse(
                    id,
                    RpcErrorCode.INTERNAL_ERROR,
                    "内部异常：${t.message ?: t.javaClass.simpleName}",
                ).toString(),
            )
        }
        return McpResult(status = 200, body = successResponse(id, result).toString())
    }

    private suspend fun dispatch(method: String, params: JsonObject, sourceIp: String?): JsonElement =
        when (method) {
            "ping" -> buildJsonObject { }
            "tools/list" -> registry.listTools()
            "tools/call" -> callTool(params, sourceIp)
            "resources/list" -> listResources()
            "resources/read" -> readResource(params)
            else -> throw McpRpcException(RpcErrorCode.METHOD_NOT_FOUND, "未实现的方法：$method")
        }

    private suspend fun callTool(params: JsonObject, sourceIp: String?): JsonElement {
        val name = params.stringOrNull("name")
            ?: throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "tools/call 缺少 name")
        val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val tool = registry.find(name)
            ?: throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "工具不存在：$name")
        if (!tool.implemented) {
            throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "工具尚未实现：$name")
        }
        if (!registry.isVisible(tool)) {
            throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "当前后端或能力包未启用该工具：$name")
        }

        val result = registry.call(tool, arguments, sourceIp)
        // tools/call 成功执行后计数 +1（在生成 JSON-RPC 响应之前写入）
        if (!result.isError) GatewayState.callCount.update { it + 1 }
        return buildJsonObject {
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", result.text)
                })
            })
            put("isError", result.isError)
        }
    }

    /** 只暴露一个资源：`mimir://self` —— Mimir 对自身的完整陈述。 */
    private fun listResources(): JsonElement = buildJsonObject {
        put("resources", buildJsonArray {
            add(buildJsonObject {
                put("uri", SELF_URI)
                put("name", "self")
                put("title", "Mimir 自身状态")
                put(
                    "description",
                    "监听、accept 线程、计数、后端、白名单与最近错误的实时快照，含 ok/degraded 结论",
                )
                put("mimeType", "application/json")
            })
        })
    }

    private suspend fun readResource(params: JsonObject): JsonElement {
        val uri = params.stringOrNull("uri")
            ?: throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "resources/read 缺少 uri")
        if (uri != SELF_URI) {
            throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "未知资源：$uri")
        }
        val text = SelfReport.text()
        return buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("uri", SELF_URI)
                    put("mimeType", "application/json")
                    put("text", text)
                })
            })
        }
    }

    private companion object {
        const val SELF_URI = "mimir://self"
    }

    private fun initializeResult(): JsonObject = buildJsonObject {
        put("protocolVersion", JsonRpc.PROTOCOL_VERSION)
        putJsonObject("capabilities") {
            putJsonObject("tools") { put("listChanged", false) }
            putJsonObject("resources") {
                put("subscribe", false)
                put("listChanged", false)
            }
        }
        putJsonObject("serverInfo") {
            put("name", "mimir")
            put("version", serverVersion)
        }
        put(
            "instructions",
            "Android 整机 MCP 网关；工具调用需携带 Mcp-Session-Id。" +
                "自身状态用 diagnose 工具或 mimir://self 资源读取，无需外部探针。",
        )
    }
}
