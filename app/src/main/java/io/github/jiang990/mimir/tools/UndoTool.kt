package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `undo`（dev / sensitive）——查看与执行破坏性操作的撤销点。
 *
 * `op=list` 只读；`op=apply` 会写设备状态，因此按写操作走审批。
 */
object UndoTool : MimirTool {

    override val name: String = "undo"
    override val description: String =
        "查看/执行撤销点：list 列出仍可回滚的操作（含 undo_id、过期时间、是否真的可回滚），" +
            "apply 按 undo_id 还原（file 写/删、settings put、pkg disable）；" +
            "uninstall / pm clear 这类本就没有回滚路径的操作会标 reversible:false"
    override val shortDescription: String = "列出可回滚操作并按 ID 还原"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.FILE)

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return "缺少参数 op（list|apply）"
        if (op !in setOf("list", "apply")) return "op 非法：$op（可选 list|apply）"
        if (op == "apply") {
            val id = args.stringOrNull("undo_id")?.trim()
            if (id.isNullOrBlank()) return "op=apply 需要参数 undo_id"
            // UndoStore 生成格式：yyyyMMdd-HHmmss-<自增序号>
            if (!UNDO_ID_REGEX.matches(id)) return "undo_id 格式非法：$id（应为 YYYYMMDD-HHMMSS-N）"
            // 存在性/已执行/过期判定必须发生在签发批准令牌之前：
            // 否则不存在的 undo_id 也会得到一张 approval_required 卡片。
            // validate() 没有 ToolContext，只能拿 Application 的 cacheDir 去读撤销目录；
            // 拿不到上下文时退回原行为，由 apply() 再次兜底。
            val cacheDir = runCatching { MimirApp.instance.cacheDir }.getOrNull()
            if (cacheDir != null) {
                when (UndoStore.check(cacheDir, id)) {
                    UndoStore.UndoState.MISSING -> return "undo_not_found: 撤销记录不存在：$id"
                    UndoStore.UndoState.APPLIED -> return "undo_already_applied: 该撤销点已执行"
                    UndoStore.UndoState.EXPIRED -> return "undo_expired: 撤销点已过期（保留 24 小时）"
                    UndoStore.UndoState.OK -> Unit
                }
            }
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("list", "apply").forEach { add(JsonPrimitive(it)) }
                })
                put("description", "list=查看撤销点 / apply=执行还原")
            }
            putJsonObject("undo_id") {
                put("type", "string")
                put("description", "apply 必填：破坏性操作返回的 undo_id（格式 YYYYMMDD-HHMMSS-N）")
                put("minLength", 1)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("op")) })
    }

    private val UNDO_ID_REGEX = Regex("^\\d{8}-\\d{6}-\\d{1,6}$")

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrEmpty()) return@withContext ToolResult.error("缺少参数 op（list|apply）")
        when (op) {
            "list" -> ToolResult.ok(UndoStore.listJson(ctx))
            "apply" -> {
                val id = args.stringOrNull("undo_id")?.trim()
                if (id.isNullOrBlank()) return@withContext ToolResult.error("apply 需要参数 undo_id")
                val result = UndoStore.apply(ctx, id)
                if (result.ok) {
                    ToolResult.ok(
                        buildJsonObject {
                            put("op", "apply")
                            put("undo_id", id)
                            put("applied", true)
                        }.toString(),
                    )
                } else {
                    ToolResult.error(
                        buildJsonObject {
                            put("op", "apply")
                            put("undo_id", id)
                            put("applied", false)
                            // undo_stale 是本轮新增的第四态：
                            // 撤销点前提与设备现状不符时拒绝执行，且不消耗撤销点。
                            result.code?.let { put("code", it) }
                            put("error", result.error ?: "撤销失败")
                            result.expected?.let { put("expected", it) }
                            result.actual?.let { put("actual", it) }
                        }.toString(),
                    )
                }
            }
            else -> ToolResult.error("不支持的 op：$op（可选 list|apply）")
        }
    }
}
