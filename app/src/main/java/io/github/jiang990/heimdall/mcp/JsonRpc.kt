package io.github.jiang990.heimdall.mcp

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
    const val PROTOCOL_VERSION = "2025-06-18"
    const val SESSION_HEADER = "Mcp-Session-Id"
}

/** 仅使用 design.md §3 错误码表里约定的 code。 */
object RpcErrorCode {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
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
