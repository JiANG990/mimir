package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.stringOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

/**
 * 审批卡片与批准令牌的「绑定对象」唯一入口。
 *
 * 复审意见：卡片把 `arguments` 原样回显，file write 的 `data_b64` 会让响应体膨胀到
 * 1.4 MB；同时 `bound_to.target_digest` 恒为 null，等于「卡片上的哈希」和「令牌绑定的
 * 东西」无从核对。这里把两件事收敛到一处：
 *
 * 1. [sanitized] 生成用于回显的参数镜像：大块内容只留长度与哈希，绝不整段回显；
 * 2. [objectTarget] 给「被操作对象」算摘要（file write/delete 先落地，其余为 null）。
 *
 * 令牌本身仍由 [ApprovalGate.fingerprint] 对**原始**参数取摘要，回显只是镜像，
 * 不参与令牌计算。
 */
object ApprovalBinding {

    /** 响应体预算：审批卡片超过这个大小就无法被审阅者完整读取。 */
    const val MAX_RESPONSE_BYTES = 256 * 1024

    /**
     * 回显里不出现完整内容、只给摘要的字段。
     *
     * `cmd` / `su_shell` / `job` 的命令行，`clipboard_set` 的剪贴板内容——这些是
     * 密钥泄漏最集中的位置（`export API_KEY=`、`Authorization: Bearer`、`mysql -p`）。
     * 命令保留 40 字符预览以便审阅者认出这是什么操作，剪贴板内容一律只给摘要。
     */
    private val DIGESTED_FIELDS = setOf("data_b64", "cmd", "text")
    private const val PREVIEW_CHARS = 40

    /** 用于回显的参数镜像：`data_b64` → `data_len` / `data_sha256`。 */
    fun sanitized(args: JsonObject): JsonObject = buildJsonObject {
        args.entries.forEach { (key, value) ->
            if (key !in DIGESTED_FIELDS) {
                put(key, value)
                return@forEach
            }
            val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: run {
                put("${key}_len", JsonPrimitive(0))
                put("${key}_sha256", JsonPrimitive(sha256Hex(ByteArray(0))))
                return@forEach
            }
            if (key == "cmd") {
                put("cmd_len", JsonPrimitive(raw.length))
                put("cmd_sha256", JsonPrimitive(sha256Hex(raw.toByteArray())))
                put(
                    "cmd_preview",
                    JsonPrimitive(if (raw.length > PREVIEW_CHARS) raw.take(PREVIEW_CHARS) + "…" else raw),
                )
                return@forEach
            }
            if (key == "text") {
                put("text_len", JsonPrimitive(raw.length))
                put("text_sha256", JsonPrimitive(sha256Hex(raw.toByteArray())))
                put("text_preview", JsonPrimitive("（内容不回显）"))
                return@forEach
            }
            val bytes = try {
                android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                null
            }
            if (bytes == null) {
                put("${key}_len", JsonPrimitive(-1))
                put("${key}_sha256", JsonPrimitive("invalid_base64"))
            } else {
                put("${key}_len", JsonPrimitive(bytes.size))
                put("${key}_sha256", JsonPrimitive(sha256Hex(bytes)))
            }
        }
    }

    /**
     * 被操作对象的摘要与描述。返回 `digest` 是**审批时**对象状态的摘要，
     * 确认执行前应当重新计算并比对（[ToolRegistry] 里对 update 已有同款复算）。
     *
     * file write/delete：`sha256(normalized_path|exists|size_bytes)`。
     * 其余工具目前没有可复算的实体对象，返回 null —— 此时卡片不带 target_digest，
     * 但 `covered_fields` 会如实说明摘要只覆盖了 arguments。
     */
    fun objectTarget(tool: String, args: JsonObject): Target? {
        if (tool != "file") return null
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op != "write" && op != "delete") return null
        val path = args.stringOrNull("path")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = PathPolicy.normalize(path)
        val file = java.io.File(normalized)
        // app uid 看不到的位置（/data/adb 等）不谎报 exists=false，用 null 表示未知
        val readable = PathPolicy.isAppReadableRoot(normalized)
        val exists: Boolean? = if (readable) file.exists() else null
        val size: Long? = when {
            exists != true -> null
            else -> runCatching { file.length() }.getOrNull()
        }
        val material = "$normalized|${exists ?: "unknown"}|${size ?: "unknown"}"
        val digest = sha256Hex(material.toByteArray())
        return Target(
            json = buildJsonObject {
                put("path", normalized)
                putJsonObject("state") {
                    put("exists", exists?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                    put("size_bytes", size?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                    put("readable_by_app", readable)
                }
                put("digest", digest)
                putJsonArray("digest_material") {
                    add(JsonPrimitive(normalized))
                    add(JsonPrimitive(exists?.toString() ?: "unknown"))
                    add(JsonPrimitive(size?.toString() ?: "unknown"))
                }
            },
            digest = digest,
            coveredFields = listOf("target.path", "target.state.exists", "target.state.size_bytes"),
        )
    }

    /** 卡片上 `bound_to` 字段的整体构造，保证「覆盖了什么」与「算了什么」一致。 */
    fun boundTo(args: JsonObject, target: Target?, extraDigest: String?, extraCovered: List<String>): JsonObject =
        buildJsonObject {
            putJsonObject("arguments") {
                sanitized(args).entries.forEach { (k, v) -> put(k, v) }
            }
            put("arguments_digest", JsonPrimitive(sha256Hex(args.toString().toByteArray())))
            put("target_digest", (target?.digest ?: extraDigest)?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
            putJsonArray("covered_fields") {
                add(JsonPrimitive("arguments"))
                target?.coveredFields?.forEach { add(JsonPrimitive(it)) }
                extraCovered.forEach { add(JsonPrimitive(it)) }
            }
        }

    data class Target(val json: JsonObject, val digest: String, val coveredFields: List<String>)

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
