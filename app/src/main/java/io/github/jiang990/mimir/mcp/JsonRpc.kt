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

    /**
     * 端到端真正支持的最新协议版本。
     *
     * 为什么不是 2026-07-28：`server/discover` 探测已支持，但 2026 现代 era 的**会话模型**
     * （无状态请求 + per-request `_meta` 信封）尚未实现。若在这里广告 2026-07-28，新版
     * 客户端会走现代路径、不再 `initialize`、也不建会话，其后的 `tools/list` 仍会因缺
     * `Mcp-Session-Id` 被拒——表现为「连上了但一用就断」。
     *
     * 因此当前只广告 2025-06-18：新版客户端探测后判定无现代交集，按 SDK 自带 fallback
     * 回退到 `initialize` 握手，拿到会话后所有现有能力可用。
     */
    const val PROTOCOL_VERSION = "2025-06-18"

    /**
     * 服务端支持的协议版本，新的在前；`initialize` 的版本协商与 `server/discover` 的
     * supportedVersions 都以此为唯一事实来源。
     *
     * 保留 2025-06-18 而不是只留最新版：老客户端（`@modelcontextprotocol/client` 2.x 之前的
     * 版本，以及只认 initialize 握手的实现）只会走 initialize 并要求这个版本。
     *
     * 只列「端到端真能跑」的版本。等 2026 现代 era 实现（B）后，在这里加 `"2026-07-28"`
     * 并把 [PROTOCOL_VERSION] 改过去即可，协商与 discover 会自动跟随。
     */
    val SUPPORTED_PROTOCOL_VERSIONS: List<String> = listOf(PROTOCOL_VERSION)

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
