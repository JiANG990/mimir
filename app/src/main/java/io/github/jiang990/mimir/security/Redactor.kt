package io.github.jiang990.mimir.security

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * 日志脱敏（design.md §4.4）：
 * - 敏感字段名（key / password / token / secret / authorization 等）的整值替换为 `***`；
 * - 普通参数值最多保留 [MAX_VALUE_CHARS] 字符；
 * - 最终整条摘要再截断到 [MAX_TOTAL_CHARS] 字符。
 *
 * 只用于日志，不改变工具的真实入参。
 */
object Redactor {

    private const val MAX_VALUE_CHARS = 200
    private const val MAX_TOTAL_CHARS = 200

    private val SENSITIVE_KEYS = setOf(
        "key", "password", "passwd", "token", "secret", "authorization", "cookie", "credential", "apikey", "api_key",
        // 审批令牌字段名是 confirm，不带 confirm 时 apv-… 会原样落进审计摘要
        "confirm",
    )

    fun sanitize(args: JsonObject): String = truncate(redact(args).toString())

    fun sanitizeText(text: String?): String = truncate(text ?: "")

    fun truncate(text: String, max: Int = MAX_TOTAL_CHARS): String =
        if (text.length <= max) text else text.take(max) + "…(已截断)"

    private fun redact(obj: JsonObject): JsonObject = buildJsonObject {
        for ((key, value) in obj) {
            if (isSensitive(key)) {
                put(key, JsonPrimitive("***"))
            } else {
                put(key, redactValue(value))
            }
        }
    }

    private fun redactValue(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> redact(value)
        is JsonArray -> buildJsonArray { value.forEach { add(redactValue(it)) } }
        is JsonPrimitive -> if (value.isString) JsonPrimitive(truncate(value.content, MAX_VALUE_CHARS)) else value
    }

    private fun isSensitive(name: String): Boolean {
        val lower = name.lowercase()
        return lower in SENSITIVE_KEYS ||
            lower.endsWith("_key") ||
            lower.endsWith("_token") ||
            lower.endsWith("_password") ||
            lower.contains("authorization")
    }
}
