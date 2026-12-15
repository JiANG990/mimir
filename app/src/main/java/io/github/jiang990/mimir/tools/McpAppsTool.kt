package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.privilege.ShellResult
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `mcp_apps`（apps / sensitive）——被调试 App 自己声明的结构化端点（design.md §0.4）。
 *
 * 阶段 1 只做一件事：App 自己把状态写到约定文件
 * `/data/data/<pkg>/files/mimir_state.json`，Mimir 以特权身份**只读**该文件并回传。
 * 不存在广播调用、不存在代理路由、不存在任何写命令。
 *
 * 全量扫描（遍历所有已安装 App 的数据目录）代价过高，所以 `op=list` 只有在调用方
 * 显式给出 `package` 时才读取；不给 `package` 就返回空列表 + 说明。
 * 文件格式、错误码与示例见 `docs/app-endpoints.md`。
 */
object McpAppsTool : MimirTool {

    override val name: String = "mcp_apps"
    override val description: String =
        "读取被调试 App 自己写的结构化端点文件 /data/data/<pkg>/files/mimir_state.json（只读）。" +
            "op=list（默认）列出端点摘要；传 package 才读取该 App，不传则说明全量扫描代价过高并返回空列表。" +
            "op=read 必须传 package，返回 schema/name/collected_at_ms/stale_ms/data/bytes。" +
            "文件不存在、解析失败、schema 非 1、超过 256 KiB 时给出对应 code/reason；从不写入任何文件。"
    override val shortDescription: String = "读取被调试 App 登记的结构化端点文件"
    override val pkg: ToolPackage = ToolPackage.APPS
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.MCP_APPS)

    /** 只有 stat/test/读取与 JSON 解析，没有任何写操作。 */
    override val readOnly: Boolean = true

    /** 单个端点文件的硬上限；超限只报大小，不把内容读进内存。 */
    private const val MAX_BYTES: Long = 256L * 1024L

    private const val PROBE_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000

    private const val PATH_TEMPLATE = "/data/data/%s/files/mimir_state.json"

    /** 全量扫描的说明：与行为严格一致，调用方看这一句就知道怎么拿到数据。 */
    private const val FULL_SCAN_NOTE =
        "需要传 package 才会读取，全量扫描遍历所有 App 数据目录代价过高"

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", "op=list 列出端点摘要；op=read 读取指定 App 的端点文件内容")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "操作：list=列出端点（默认，需 package 才会实际读取）；read=读取指定 package 的端点内容")
                put("enum", buildJsonArray {
                    add(JsonPrimitive("list"))
                    add(JsonPrimitive("read"))
                })
                put("default", "list")
            }
            putJsonObject("package") {
                put("type", "string")
                put(
                    "description",
                    "要读取的 App 包名（如 com.example.app）。路径由包名派生，" +
                        "不接受任意路径；op=read 时必填，op=list 时不传则不读取任何文件",
                )
                put("maxLength", 255)
            }
        }
        put("required", buildJsonArray { })
    }

    override fun validate(args: JsonObject): String? {
        // 自检（以及将来别的直调入口）不走 ToolRegistry 的白名单，这里必须自己兜住。
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "list"
        if (op != "list" && op != "read") {
            return "invalid_arguments: 不支持的 op：$op（可选 list|read）"
        }
        if (!args.containsKey("package")) {
            if (op == "read") return "invalid_arguments: op=read 必须指定 package"
            return null
        }
        val raw = args.stringOrNull("package") ?: return "invalid_arguments: package 需为字符串"
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "invalid_arguments: package 不能为空白"
        // 包名会拼进 stat/cat 命令，先过统一字符集校验；绝不把未校验的字符串拼进 shell。
        PackageNames.validate(trimmed)?.let { return "invalid_arguments: $it" }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val op = args.stringOrNull("op")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "list"
        if (op != "list" && op != "read") {
            return@withContext ToolResult.error("invalid_arguments", "不支持的 op：$op（可选 list|read）")
        }

        val pkg = args.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }
        if (pkg != null) {
            // 二次防线：即使绕过 validate 直接调用，也不让非法包名进入命令。
            PackageNames.validate(pkg)?.let {
                return@withContext ToolResult.error("invalid_arguments", it)
            }
        }
        if (op == "read" && pkg == null) {
            return@withContext ToolResult.error("invalid_arguments", "op=read 必须指定 package")
        }

        if (op == "list" && pkg == null) {
            // 保持原有行为：不传 package 时不读任何文件。
            val text = buildJsonObject {
                put("endpoints", buildJsonArray { })
                put("note", FULL_SCAN_NOTE)
                put("gateway", gatewayObject())
            }.toString()
            return@withContext ToolResult.ok(text)
        }

        val outcome = readEndpoint(ctx, pkg!!)
        val text = if (op == "read") {
            readPayload(pkg, outcome)
        } else {
            listPayload(pkg, outcome)
        }.toString()
        ToolResult.ok(text)
    }

    // ---- 读取 ----

    /** 一次读取的结论；成功时 [data] 非空，失败时 [code] 或 [reason] 非空。 */
    private class ReadOutcome(
        val path: String,
        val present: Boolean,
        val bytes: Long?,
        val schema: Int? = null,
        val name: String? = null,
        val collectedAtMs: Long? = null,
        val data: JsonObject? = null,
        val code: String? = null,
        val reason: String? = null,
        val error: String? = null,
        val note: String? = null,
    )

    private suspend fun readEndpoint(ctx: ToolContext, pkg: String): ReadOutcome {
        val path = PATH_TEMPLATE.format(pkg)

        // 受限后端没有能力读别的 App 的私有目录；先判档位，避免把「没权限」误报成「文件不存在」。
        if (ctx.backend.level == Level.RESTRICTED) {
            return ReadOutcome(
                path = path,
                present = false,
                bytes = null,
                code = "backend_not_privileged",
                reason = "backend_not_privileged",
                note = "当前后端为受限模式，无法读取其他 App 的私有目录（需要 Root 或可读 /data/data 的特权后端）",
            )
        }

        // 先 stat：一次拿到「是否存在 / 类型 / 大小」，避免把大文件整个读进内存。
        val probe = ctx.shell.run("stat -c '%F|%s' ${quote(path)}", PROBE_TIMEOUT_MS)
        if (probe.busy || probe.timedOut || probe.exitCode != 0) {
            val reason = probeFailureReason(probe)
            val err = probe.stderr.trim().take(200).takeIf { it.isNotEmpty() }
            return ReadOutcome(
                path = path,
                present = false,
                bytes = null,
                reason = reason,
                // 只有「既不是不存在也不是没权限」的 stat 失败才附带原始错误，
                // 常见原因已在 note 里说清楚，不必再塞一段英文。
                error = if (reason == "probe_failed") err else null,
                note = probeFailureNote(reason, pkg),
            )
        }

        val fields = probe.stdout.trim().split('|', limit = 2)
        val typeText = fields.getOrNull(0)?.trim().orEmpty()
        val size = fields.getOrNull(1)?.trim()?.toLongOrNull()
        if (typeText.isEmpty() || size == null || size < 0L) {
            return ReadOutcome(
                path = path,
                present = false,
                bytes = null,
                reason = "probe_failed",
                error = "stat 输出无法解析：${probe.stdout.trim().take(120)}",
                note = "无法确认端点文件的状态，未读取内容",
            )
        }

        if (!typeText.contains("regular")) {
            return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                code = "not_regular_file",
                reason = "not_regular_file",
                error = "约定路径不是普通文件（当前类型：$typeText）",
                note = "符号链接 / 目录 / 设备文件一律拒绝；端点必须是 App 自己写的普通文件",
            )
        }

        if (size > MAX_BYTES) {
            return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                code = "endpoint_too_large",
                note = "文件 ${size} 字节，超过 $MAX_BYTES 字节上限，未读取内容；请让 App 缩小 data 后再试",
            )
        }

        // 用 head -c 而不是 cat：即使文件在 stat 之后被写大，内存占用仍被硬性截在上限内。
        val read = ctx.shell.run("head -c ${MAX_BYTES + 1} ${quote(path)}", READ_TIMEOUT_MS)
        if (read.busy || read.timedOut || read.exitCode != 0) {
            val reason = when {
                read.busy -> "backend_busy"
                read.timedOut -> "read_timeout"
                read.stderr.contains("Permission denied", ignoreCase = true) -> "permission_denied"
                else -> "read_failed"
            }
            return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                reason = reason,
                error = read.stderr.trim().take(200).ifBlank { "exit=${read.exitCode}" },
                note = "文件存在但内容读取失败，未返回 data",
            )
        }

        val readBytes = read.stdout.toByteArray(Charsets.UTF_8).size.toLong()
        if (readBytes > MAX_BYTES) {
            return ReadOutcome(
                path = path,
                present = true,
                bytes = maxOf(size, readBytes),
                code = "endpoint_too_large",
                note = "文件在读取过程中超过 $MAX_BYTES 字节上限，已截断，未解析内容",
            )
        }

        val root = try {
            Json.parseToJsonElement(read.stdout)
        } catch (t: Throwable) {
            return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                code = "invalid_endpoint",
                error = "JSON 解析失败：${t.message?.take(200) ?: t::class.simpleName}",
                note = "文件不是合法 JSON，未返回 data；格式见 docs/app-endpoints.md",
            )
        }
        val obj = root as? JsonObject
            ?: return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                code = "invalid_endpoint",
                error = "根节点必须是 JSON 对象（当前为 ${JsonElementType.of(root)}）",
                note = "文件不是约定的端点格式，未返回 data",
            )

        // 用 content.toIntOrNull()：只接受 JSON 数字（上面已排除字符串），不依赖额外扩展。
        val schema = (obj["schema"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
            ?: return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                code = "invalid_endpoint",
                error = "schema 字段缺失或不是整数",
                note = "schema 必须是整数 1；格式见 docs/app-endpoints.md",
            )
        if (schema != 1) {
            return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                schema = schema,
                code = "unsupported_schema",
                note = "只支持 schema=1（当前 $schema），未返回 data",
            )
        }

        val data = obj["data"] as? JsonObject
            ?: return ReadOutcome(
                path = path,
                present = true,
                bytes = size,
                schema = schema,
                code = "invalid_endpoint",
                error = if (obj["data"] == null) "缺少 data 字段" else "data 必须是 JSON 对象",
                note = "data 必须是任意 JSON 对象，不做数组/标量转换",
            )

        // epoch 毫秒远超 Int 范围，必须按 Long 解析，否则 collected_at_ms 永远是 null。
        val collectedAt = (obj["collected_at_ms"] as? JsonPrimitive)
            ?.takeIf { !it.isString }?.content?.toLongOrNull()
        val name = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.trim()?.takeIf { it.isNotEmpty() }

        return ReadOutcome(
            path = path,
            present = true,
            bytes = size,
            schema = schema,
            name = name,
            collectedAtMs = collectedAt,
            data = data,
        )
    }

    /** 时钟异常（采样时间在未来）给 null，而不是负数。 */
    private fun staleMs(collectedAtMs: Long?): Long? {
        if (collectedAtMs == null) return null
        val delta = System.currentTimeMillis() - collectedAtMs
        return if (delta < 0L) null else delta
    }

    private fun readPayload(pkg: String, outcome: ReadOutcome): JsonObject = buildJsonObject {
        put("package", pkg)
        put("path", outcome.path)
        put("present", outcome.present)
        // schema/name/时间戳/bytes 始终出现（未知为 null），客户端只需一套解析路径；
        // 只有读取成功时才带 data，解析失败/不支持 schema 时绝不返回半份内容。
        put("schema", outcome.schema?.let { JsonPrimitive(it) } ?: JsonNull)
        put("name", outcome.name?.let { JsonPrimitive(it) } ?: JsonNull)
        put("collected_at_ms", outcome.collectedAtMs)
        put("stale_ms", staleMs(outcome.collectedAtMs))
        outcome.data?.let { put("data", it) }
        put("source", "file")
        put("bytes", outcome.bytes)
        if (outcome.code != null) put("code", outcome.code)
        if (outcome.reason != null) put("reason", outcome.reason)
        if (outcome.error != null) put("error", outcome.error)
        if (outcome.note != null) put("note", outcome.note)
    }

    private fun listPayload(pkg: String, outcome: ReadOutcome): JsonObject = buildJsonObject {
        val ok = outcome.data != null && outcome.code == null && outcome.reason == null
        put("endpoints", buildJsonArray {
            if (ok) {
                add(buildJsonObject {
                    put("package", pkg)
                    put("path", outcome.path)
                    put("source", "file")
                    put("present", true)
                    put("schema", outcome.schema)
                    put("name", outcome.name?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("collected_at_ms", outcome.collectedAtMs)
                    put("stale_ms", staleMs(outcome.collectedAtMs))
                    put("bytes", outcome.bytes)
                })
            }
        })
        put("note", if (ok) "已列出端点摘要；用 op=read 读取 data 内容" else (outcome.note ?: "未读到该 App 的端点文件"))
        if (!ok) {
            put("present", outcome.present)
            put("path", outcome.path)
            if (outcome.bytes != null) put("bytes", outcome.bytes)
            if (outcome.code != null) put("code", outcome.code)
            if (outcome.reason != null) put("reason", outcome.reason)
            if (outcome.error != null) put("error", outcome.error)
        }
        put("gateway", gatewayObject())
    }

    // ---- 工具 ----

    private fun gatewayObject(): JsonObject = buildJsonObject {
        put("running", GatewayState.running.value)
        put("listen_address", GatewayState.listenAddress.value ?: "")
        put("backend", GatewayState.backendLabel.value)
    }

    private fun probeFailureReason(r: ShellResult): String = when {
        r.busy -> "backend_busy"
        r.timedOut -> "probe_timeout"
        r.stderr.contains("No such file", ignoreCase = true) -> "not_found"
        r.stderr.contains("Permission denied", ignoreCase = true) -> "permission_denied"
        else -> "probe_failed"
    }

    private fun probeFailureNote(reason: String, pkg: String): String = when (reason) {
        "not_found" ->
            "该 App 还没有写约定文件 $pkg/files/mimir_state.json；App 需要自己写这个文件（Mimir 只读）"
        "permission_denied" ->
            "没有读取 $pkg 数据目录的权限；需要可读 /data/data 的特权后端，文件本身可能正常"
        "backend_busy" -> "特权通道正被上一条命令占用，本次未执行；稍后重试"
        "probe_timeout" -> "读取文件状态超时（${PROBE_TIMEOUT_MS}ms），未能确认端点是否存在"
        else -> "无法读取 $pkg 的端点文件状态（stat 失败），未读取内容"
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

/** 只用于错误信息里的 JSON 值类型名，避免把文件内容写进报错。 */
private object JsonElementType {
    fun of(element: kotlinx.serialization.json.JsonElement): String = when (element) {
        is JsonObject -> "object"
        is kotlinx.serialization.json.JsonArray -> "array"
        is JsonNull -> "null"
        is JsonPrimitive -> if (element.isString) "string" else "scalar"
        else -> "unknown"
    }
}
