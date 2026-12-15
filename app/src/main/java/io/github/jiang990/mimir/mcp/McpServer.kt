package io.github.jiang990.mimir.mcp

import io.github.jiang990.mimir.diag.SelfReport
import io.github.jiang990.mimir.state.GatewayState
import io.github.jiang990.mimir.shell.ShellRunner
import io.github.jiang990.mimir.tools.LogsResource
import io.github.jiang990.mimir.tools.ToolRegistry
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
 * 已实现：initialize / server/discover / notifications/initialized / tools/list / tools/call / ping；
 * 其余方法统一 -32601。
 *
 * `initialize` 与 `server/discover` 都在会话检查之前处理（不需要 Mcp-Session-Id），
 * 其余方法必须带有效会话，否则返回 404 + -32001，客户端应重新 initialize。
 */
class McpServer(
    private val registry: ToolRegistry,
    private val sessions: SessionStore,
    private val serverVersion: String,
) {

    suspend fun handle(
        body: String,
        sessionId: String?,
        sourceIp: String?,
        headers: Map<String, String> = emptyMap(),
    ): McpResult {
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

        val params = root["params"] as? JsonObject ?: JsonObject(emptyMap())
        val meta = params["_meta"] as? JsonObject
        val modernVersion = meta?.stringOrNull(JsonRpc.PROTOCOL_VERSION_META)

        // era 判定（versioning.md）：带现代 `_meta` 信封的请求走无状态现代路径；
        // 其余（含 legacy 客户端的 initialize）走会话式 legacy 路径。
        if (modernVersion != null) {
            return handleModern(id, method, params, meta, modernVersion, headers, sourceIp)
        }

        // 会话免检方法：initialize 与 server/discover 都不需要 Mcp-Session-Id。
        // 双 era 下 server/discover 也允许无会话调用（legacy 探测接口）。
        if (method == "initialize" || method == "server/discover") {
            val result = if (method == "initialize") {
                initializeResult(negotiateProtocolVersion(params.stringOrNull("protocolVersion")))
            } else {
                // params 里可能带 protocolVersion/clientInfo 等字段，一律忽略，不因未知字段报错
                discoverResult()
            }
            val newSession = if (method == "initialize") sessions.create() else null
            if (newSession != null) {
                // 会话建立后立即可见（在生成响应之前写入）
                GatewayState.sessionCount.value = sessions.count()
            }
            return McpResult(
                status = 200,
                body = successResponse(id, withResultEnvelope(result)).toString(),
                newSessionId = newSession,
            )
        }

        // legacy：除 initialize / server/discover 外都必须带有效会话；失效时按规范返回 404，客户端应重新 initialize
        if (sessionId == null || !sessions.touch(sessionId)) {
            // 规范：会话不存在 → HTTP 404。带上 JSON-RPC error body，客户端（SDK/DSH）
            // 才能识别这是「会话失效」并自动重新 initialize，而不是当成协议错误卡死。
            return McpResult(
                status = 404,
                body = errorResponse(
                    id,
                    RpcErrorCode.SESSION_NOT_FOUND,
                    "会话不存在或已失效，请重新 initialize",
                ).toString(),
            )
        }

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
        return McpResult(status = 200, body = successResponse(id, withResultEnvelope(result)).toString())
    }

    /**
     * 现代无状态路径（2026-07-28）：逐请求校验 `_meta` 与 HTTP 头，不建会话、不碰会话表。
     *
     * 错误码与 HTTP 状态按规范固定：版本不支持 `-32022` + 400；`_meta` 缺必填 `-32602` + 400；
     * 头不符 `-32020` + 400；未实现的方法 `-32601` + **404**。
     */
    private suspend fun handleModern(
        id: JsonElement,
        method: String,
        params: JsonObject,
        meta: JsonObject?,
        protocolVersion: String,
        headers: Map<String, String>,
        sourceIp: String?,
    ): McpResult {
        if (protocolVersion !in JsonRpc.SUPPORTED_PROTOCOL_VERSIONS) {
            return McpResult(
                status = 400,
                body = errorResponse(
                    id,
                    RpcErrorCode.UNSUPPORTED_PROTOCOL_VERSION,
                    "Unsupported protocol version",
                    buildJsonObject {
                        put("supported", protocolVersionArray())
                        put("requested", protocolVersion)
                    },
                ).toString(),
            )
        }
        if (meta?.get(JsonRpc.CLIENT_CAPABILITIES_META) !is JsonObject) {
            return McpResult(
                status = 400,
                body = errorResponse(
                    id,
                    RpcErrorCode.INVALID_PARAMS,
                    "缺少或非法的 params._meta[${JsonRpc.CLIENT_CAPABILITIES_META}]",
                ).toString(),
            )
        }

        headerMismatch(id, method, params, protocolVersion, headers)?.let { return it }

        val result = try {
            dispatch(method, params, sourceIp)
        } catch (e: McpRpcException) {
            val status = if (e.code == RpcErrorCode.METHOD_NOT_FOUND) 404 else 200
            return McpResult(status = status, body = errorResponse(id, e.code, e.message).toString())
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
        return McpResult(status = 200, body = successResponse(id, withResultEnvelope(result)).toString())
    }

    /**
     * Streamable HTTP 头校验（2026-07-28）：`MCP-Protocol-Version` 与 `Mcp-Method` 必带，
     * tools/call、resources/read、prompts/get 还要求 `Mcp-Name`。任一缺失/不符/非法 → 400 + -32020。
     */
    private fun headerMismatch(
        id: JsonElement,
        method: String,
        params: JsonObject,
        protocolVersion: String,
        headers: Map<String, String>,
    ): McpResult? {
        val headerVersion = headers[JsonRpc.PROTOCOL_VERSION_HEADER.lowercase()]
        if (headerVersion != protocolVersion) {
            return headerMismatchResult(id, "MCP-Protocol-Version", headerVersion, protocolVersion)
        }
        val headerMethod = headers[JsonRpc.METHOD_HEADER.lowercase()]
        if (headerMethod != method) {
            return headerMismatchResult(id, "Mcp-Method", headerMethod, method)
        }
        val expectedName = when (method) {
            "tools/call" -> params.stringOrNull("name")
            "resources/read" -> params.stringOrNull("uri")
            "prompts/get" -> params.stringOrNull("name")
            else -> null
        }
        if (expectedName != null) {
            val raw = headers[JsonRpc.NAME_HEADER.lowercase()]
            val decoded = raw?.let { decodeHeaderValue(it) }
            if (decoded != expectedName) {
                return headerMismatchResult(id, "Mcp-Name", raw, expectedName)
            }
        }
        return null
    }

    private fun headerMismatchResult(
        id: JsonElement,
        header: String,
        headerValue: String?,
        bodyValue: String,
    ): McpResult {
        val message = if (headerValue == null) {
            "Header mismatch: missing $header header (body value '$bodyValue')"
        } else {
            "Header mismatch: $header header value '$headerValue' does not match body value '$bodyValue'"
        }
        return McpResult(status = 400, body = errorResponse(id, RpcErrorCode.HEADER_MISMATCH, message).toString())
    }

    /** `Mcp-Name` 的 Base64 哨兵：`=?base64?<b64-of-utf8>?=`；非法编码返回 null（按不符处理）。 */
    private fun decodeHeaderValue(raw: String): String? {
        val prefix = "=?base64?"
        val suffix = "?="
        if (!raw.startsWith(prefix) || !raw.endsWith(suffix) || raw.length < prefix.length + suffix.length) return raw
        val encoded = raw.substring(prefix.length, raw.length - suffix.length)
        return runCatching {
            String(java.util.Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        }.getOrNull()
    }

    /** 给每个 result 补 `resultType` 与 `_meta.serverInfo`（两者都是现代规范要求/建议的）。 */
    private fun withResultEnvelope(result: JsonElement): JsonElement {
        val obj = result as? JsonObject ?: return result
        val meta = (obj["_meta"] as? JsonObject) ?: JsonObject(emptyMap())
        return JsonObject(
            obj + mapOf(
                "resultType" to JsonPrimitive(JsonRpc.RESULT_TYPE_COMPLETE),
                "_meta" to JsonObject(meta + (JsonRpc.SERVER_INFO_META to serverInfo())),
            )
        )
    }

    private suspend fun dispatch(method: String, params: JsonObject, sourceIp: String?): JsonElement =
        when (method) {
            "ping" -> buildJsonObject { }
            // 客户端也可能在已建会话后再调 discover（SDK 的公开 discover() 方法），同样应答
            "server/discover" -> discoverResult()
            "tools/list" -> withCacheFields(registry.listTools(params))
            "tools/call" -> callTool(params, sourceIp)
            "resources/list" -> withCacheFields(listResources())
            "resources/read" -> withCacheFields(readResource(params))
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
        // 调用次数统计所有调用：之前只在成功时加，参数校验失败的请求全都不计数，
        // 于是「明明有调用却显示 0」（schema 扫描/错误探针就是这种情况）
        GatewayState.callCount.update { it + 1 }
        return buildJsonObject {
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", result.text)
                })
            })
            put("isError", result.isError)
            // 2025-06-18 标准字段：能解析成 JSON 对象的结果同时给出结构化版本，
            // 客户端不必再从 content[0].text 里解析文本
            runCatching {
                val element = kotlinx.serialization.json.Json.parseToJsonElement(result.text)
                (element as? kotlinx.serialization.json.JsonObject)?.let { put("structuredContent", it) }
            }
        }
    }

    /** 只读资源：`mimir://self`（自身状态）、`mimir://policy`（批准策略）、`mimir://plan-audit`（plan 审计）、`mimir://tools`（工具完整说明）、`mimir://logs`（自身运行日志）。 */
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
            add(buildJsonObject {
                put("uri", POLICY_URI)
                put("name", "policy")
                put("title", "高危操作批准策略")
                put(
                    "description",
                    "哪些操作会先返回 approval_required、需要外部 AI 明确批准后才执行，以及批准令牌怎么用",
                )
                put("mimeType", "application/json")
            })
            add(buildJsonObject {
                put("uri", PLAN_AUDIT_URI)
                put("name", "plan-audit")
                put("title", "plan 计划授权审计")
                put(
                    "description",
                    "最近 100 条 plan submit / apply / apply_blocked 的落盘审计（JSONL 文件尾部，" +
                        "含来源 IP、每步参数摘要与执行结果）；只读，审计是事后追溯而非人类在环",
                )
                put("mimeType", "application/json")
            })
            add(buildJsonObject {
                put("uri", TOOLS_URI)
                put("name", "tools")
                put("title", "工具完整说明")
                put(
                    "description",
                    "全部可见工具的完整 description 与参数 schema 文字版（Markdown）；" +
                        "tools/list 默认只给 ≤40 字短描述，需要参数细节时读这里。" +
                        "resources/read 可带可选参数 only（工具名或分组别名数组）过滤，语义与 tools/list 的 only 相同",
                )
                put("mimeType", "text/markdown")
            })
            add(buildJsonObject {
                put("uri", LOGS_URI)
                put("name", "logs")
                put("title", "Mimir 自身运行日志")
                put(
                    "description",
                    "网关自身运行日志（LogBus 内存环形缓冲，最近 200 条），含启动/停止、冻结与错误记录、" +
                        "工具调用审计摘要（已脱敏）；只读，审计是事后追溯。按时间正序返回最近匹配条目；" +
                        "resources/read 可带可选参数 level（INFO/WARN/ERROR，逗号分隔或数组）、since_ms（epoch 毫秒）、limit（1..200，默认 50）",
                )
                put("mimeType", "application/json")
            })
        })
    }

    private suspend fun readResource(params: JsonObject): JsonElement {
        val uri = params.stringOrNull("uri")
            ?: throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "resources/read 缺少 uri")
        val (mimeType, text) = when (uri) {
            SELF_URI -> "application/json" to registry.selfReport().toString()
            POLICY_URI -> "application/json" to POLICY_TEXT
            PLAN_AUDIT_URI -> "application/json" to registry.planAuditResource()
            TOOLS_URI -> "text/markdown" to registry.toolsResource(params)
            LOGS_URI -> "application/json" to LogsResource.render(params)
            else -> throw McpRpcException(RpcErrorCode.INVALID_PARAMS, "未知资源：$uri")
        }
        return buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("uri", uri)
                    put("mimeType", mimeType)
                    put("text", text)
                })
            })
        }
    }

    private companion object {
        const val SELF_URI = "mimir://self"
        const val POLICY_URI = "mimir://policy"
        const val PLAN_AUDIT_URI = "mimir://plan-audit"
        const val TOOLS_URI = "mimir://tools"
        const val LOGS_URI = "mimir://logs"

        /** 批准策略的机器可读陈述；唯一事实来源仍是 tools/ApprovalPolicy.kt。 */
        private val POLICY_TEXT: String = buildJsonObject {
            put(
                "how_it_works",
                "需要批准的操作第一次调用不会执行，返回 code=approval_required 与 action/arguments/approval_token；" +
                    "外部 AI 审阅后带 confirm:\"<approval_token>\" 且参数完全一致地再调一次才执行。令牌 5 分钟过期、用一次即失效。" +
                "注意：审批令牌是服务端的防误触/防参数漂移机制，不是「人类已批准」的协议保证——" +
                "任何能调用本服务的客户端都可以自行带 confirm 完成自批准。需要人类在环时，由客户端自身对高风险操作加人工确认。",
            )
            putJsonObject("always_allowed") {
                put("note", "只读查询，直接执行")
                put(
                    "tools",
                    buildJsonArray {
                        listOf(
                            "diagnose", "logcat", "env", "app_info", "net", "wait", "screen", "ui",
                            "mcp_apps", "file[op=read|list|stat]", "pkg_list", "settings[op=get]",
                            "shell_ro", "clipboard_get", "undo[op=list]", "crash", "perf", "activity",
                        ).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    },
                )
            }
            putJsonObject("requires_approval") {
                put("note", "会改变设备状态，必须外部 AI 明确批准")
                put(
                    "tools",
                    buildJsonArray {
                        listOf(
                            "shell", "su_shell", "file[op=write|delete]", "pkg_manage",
                            "settings[op=put]", "input", "monkey", "job[op=start|kill]", "clipboard_set", "undo[op=apply]",
                            "forward[op=add|remove]",
                        ).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    },
                )
            }
            put(
                "not_a_sandbox",
                "这是「降低误操作」的审批闸门，不是权限沙箱；root shell 一旦批准即可做任何事，批准前请读 arguments。",
            )
        }.toString()
    }

    /**
     * 版本协商：客户端 `params.protocolVersion` 在 [JsonRpc.SUPPORTED_PROTOCOL_VERSIONS] 里，
     * 就回客户端要的那个版本（双方都支持即互相兼容）；否则回 [JsonRpc.PROTOCOL_VERSION]。
     *
     * 注意「否则」这一支：新版 SDK 的 legacy 握手会先拿它的首选老版本（2.2.0 是 `2025-11-25`）
     * 发 `initialize`，然后要求服务端回复出现在它自己的支持列表里。回一个它不认识的版本会直接
     * 抛 "Server's protocol version is not supported"，所以这里只能回我们真支持的 2025-06-18。
     */
    private fun negotiateProtocolVersion(requested: String?): String {
        val r = requested?.trim()
        if (r != null && r in JsonRpc.SUPPORTED_PROTOCOL_VERSIONS) return r
        // 客户端要的是它自己的老版本（如 2.2.0 的 2025-11-25）：只能回 2025-06-18。
        // 回 MODERN（2026-07-28）不在客户端的 legacy 支持列表里，会被判
        // "Server's protocol version is not supported" 直接断开。
        // initialize 本身就是 legacy 握手（现代客户端走 server/discover），所以非现代请求一律回 legacy。
        return if (r == JsonRpc.MODERN_PROTOCOL_VERSION) JsonRpc.PROTOCOL_VERSION else JsonRpc.LEGACY_PROTOCOL_VERSION
    }

    /** 服务的 capabilities；`initialize` 与 `server/discover` 共用同一份，避免两处漂移。 */
    private fun capabilities(): JsonObject = buildJsonObject {
        putJsonObject("tools") { put("listChanged", false) }
        putJsonObject("resources") {
            put("subscribe", false)
            put("listChanged", false)
        }
    }

    /** 服务的 instructions；`initialize` 与 `server/discover` 共用同一份。 */
    private fun instructions(): String =
        "Android 整机 MCP 网关；同时支持 2026-07-28 无状态协议与 2025-06-18 会话协议（现代请求走参数里的 _meta 信封，legacy 请求带 Mcp-Session-Id）。" +
            "自身状态用 diagnose 工具或 mimir://self 资源读取，无需外部探针；" +
            "自身运行日志用只读资源 mimir://logs 读取（支持 level / since_ms / limit 过滤）。" +
            "并发能力（三个数不要混用）：① 最多同时处理 ${HttpGatewayServer.MAX_CONNECTIONS} 个 MCP 请求（连接级，排队队列为无，超出直接拒绝）；" +
            "② shell 命令最多同时执行 ${ShellRunner.MAX_CONCURRENCY} 条，任何一个走特权 shell 的工具调用都占一个槽位，" +
            "占满后新的 shell 请求 3 秒内拿不到槽位即返回 busy=true（不排队），单条命令超时后该槽位被放弃并换新 worker；" +
            "③ 单次工具调用超时 ${ToolRegistry.TOOL_TIMEOUT_MS}ms。机器可读版本见 mimir://self 的 limits 段。"

    /**
     * `server/discover`（2026-07-28 必备方法）：客户端连接的第一步，无会话、无副作用。
     *
     * 双 era 下它对现代与 legacy 客户端都可用；现代客户端据此判定 era，legacy 客户端
     * （旧 SDK 不会调它）不受影响。
     */
    private fun discoverResult(): JsonObject = buildJsonObject {
        put("supportedVersions", protocolVersionArray())
        put("capabilities", capabilities())
        put("instructions", instructions())
        put("ttlMs", 3_600_000)
        put("cacheScope", "public")
    }

    /** 现代协议要求 tools/list、resources/list、resources/read 带缓存元数据；0 = 每次重新获取。 */
    private fun withCacheFields(result: JsonElement): JsonElement {
        val obj = result as? JsonObject ?: return result
        return JsonObject(
            obj + mapOf(
                "ttlMs" to JsonPrimitive(0),
                "cacheScope" to JsonPrimitive("private"),
            )
        )
    }

    private fun serverInfo(): JsonObject = buildJsonObject {
        put("name", "mimir")
        put("version", serverVersion)
    }

    private fun protocolVersionArray() = buildJsonArray {
        JsonRpc.SUPPORTED_PROTOCOL_VERSIONS.forEach { add(JsonPrimitive(it)) }
    }

    private fun initializeResult(protocolVersion: String): JsonObject = buildJsonObject {
        put("protocolVersion", protocolVersion)
        put("capabilities", capabilities())
        putJsonObject("serverInfo") {
            put("name", "mimir")
            put("version", serverVersion)
        }
        put("instructions", instructions())
    }
}
