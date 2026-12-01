package io.github.jiang990.mimir.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** JSON-RPC / MCP 常量（design.md §3）。 */
object JsonRpc {
    const val VERSION = "2.0"

    /** 现代（无状态）era 的协议版本：2026-07-28 修订，已端到端支持。 */
    const val MODERN_PROTOCOL_VERSION = "2026-07-28"

    /** 传统（会话式）era 的协议版本：initialize 握手 + Mcp-Session-Id。 */
    const val LEGACY_PROTOCOL_VERSION = "2025-06-18"

    /**
     * 默认协商版本；`initialize` 收到不支持的版本时回退到它。
     *
     * 双 era：本服务同一端点同时服务现代无状态请求（带 `params._meta` 信封）与
     * legacy 会话请求（`initialize` 握手），所以 [SUPPORTED_PROTOCOL_VERSIONS] 两版都列。
     */
    const val PROTOCOL_VERSION = MODERN_PROTOCOL_VERSION

    /** 服务端支持的协议版本，新的在前；`server/discover` 的 supportedVersions 取材于此。 */
    val SUPPORTED_PROTOCOL_VERSIONS: List<String> =
        listOf(MODERN_PROTOCOL_VERSION, LEGACY_PROTOCOL_VERSION)

    const val SESSION_HEADER = "Mcp-Session-Id"

    /** 现代 Streamable HTTP 的请求头（名字大小写不敏感；代码里统一按小写取）。 */
    const val PROTOCOL_VERSION_HEADER = "MCP-Protocol-Version"
    const val METHOD_HEADER = "Mcp-Method"
    const val NAME_HEADER = "Mcp-Name"

    /** 现代协议 per-request `params._meta` 保留键。 */
    const val PROTOCOL_VERSION_META = "io.modelcontextprotocol/protocolVersion"
    const val CLIENT_CAPABILITIES_META = "io.modelcontextprotocol/clientCapabilities"
    const val CLIENT_INFO_META = "io.modelcontextprotocol/clientInfo"
    const val SERVER_INFO_META = "io.modelcontextprotocol/serverInfo"

    /** 所有 result 必带的 resultType；本服务不产生 input_required（审批走 confirm token）。 */
    const val RESULT_TYPE_COMPLETE = "complete"
}

/** 仅使用 design.md §3 错误码表里约定的 code。 */
object RpcErrorCode {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603

    /** 现代协议：HTTP 头与请求体不一致（HTTP 400）。 */
    /** legacy 会话不存在/已失效：HTTP 404，客户端应重新 initialize。 */
    const val SESSION_NOT_FOUND = -32001
    const val HEADER_MISMATCH = -32020

    /** 现代协议：缺少服务端要求的能力（HTTP 400）。 */
    const val MISSING_REQUIRED_CLIENT_CAPABILITY = -32021

    /** 现代协议：协议版本不支持，data 里给出 supported/requested（HTTP 400）。 */
    const val UNSUPPORTED_PROTOCOL_VERSION = -32022
}

val mcpJson: Json = Json {
    ignoreUnknownKeys = true
}

fun successResponse(id: JsonElement?, result: JsonElement): JsonObject = buildJsonObject {
    put("jsonrpc", JsonRpc.VERSION)
    put("id", id ?: JsonNull)
    put("result", result)
}

fun errorResponse(
    id: JsonElement?,
    code: Int,
    message: String,
    data: JsonElement? = null,
): JsonObject = buildJsonObject {
    put("jsonrpc", JsonRpc.VERSION)
    put("id", id ?: JsonNull)
    putJsonObject("error") {
        put("code", code)
        put("message", message)
        if (data != null) put("data", data)
    }
}

fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonObject.intOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

fun JsonObject.booleanOrNull(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?: emptyList()
