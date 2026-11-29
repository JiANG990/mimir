package io.github.jiang990.mimir.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 网关层的 schema 兜底校验。
 *
 * 以前 `required` / `type` / `enum` / 数值与长度边界这些「schema 里已经写清楚」的
 * 声明要靠每个工具的 `validate` 再手写一遍，新增工具漏写就会带着缺参/类型错的参数
 * 静默走到审批。这里只校验 schema 里实际声明了的关键字，没声明的项一律跳过，
 * 避免误伤各工具自己的语义校验。
 *
 * 当前支持的子集：`required`、`properties[].type`（string/integer/number/boolean/
 * array/object，含 type 数组与 null 类型）、`enum`、`minimum`/`maximum`、
 * `minLength`/`maxLength`。`pattern`、`oneOf`、`items` 等关键字目前没有任何工具的
 * schema 使用，因此不解释。
 *
 * 另外认一个非标准关键字 `x-error-hint`：违反该字段声明时，把里面的提示附在报错后面，
 * 让调用方从报错本身就能看出正确的调用方式，不必回查 tools/list。
 */
internal object SchemaGuard {

    /** 整数字面量（不含小数点），用于区分 `integer` 与 `number`。 */
    private val INTEGER_PATTERN = Regex("^-?(0|[1-9][0-9]*)$")

    /**
     * 校验一次工具调用的参数是否满足 schema 的显式声明。
     *
     * @return 违反 schema 声明的说明；null = 通过。返回文案不含错误码前缀，
     *   由调用方统一包装成 `code=invalid_arguments`。
     */
    @Suppress("UNUSED_PARAMETER")
    fun check(toolName: String, schema: JsonObject, args: JsonObject): String? {
        // required：显式 null 也算缺失，避免「字段在、值是 null」混过审批。
        val missing = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
            ?.filter { key -> args[key] == null || args[key] is JsonNull }
            .orEmpty()
        if (missing.isNotEmpty()) return "缺少必需参数：${missing.joinToString(",")}"

        // 逐项校验 properties 里真正声明了约束的字段。
        val properties = schema["properties"] as? JsonObject ?: return null
        for ((key, rawDecl) in properties) {
            val decl = rawDecl as? JsonObject ?: continue
            val value = args[key] ?: continue
            val declaredTypes = typesOf(decl)

            if (value is JsonNull) {
                if ("null" in declaredTypes) continue
                val declared = declaredTypes.filter { it != "null" }
                if (declared.isEmpty()) continue
                return "参数 $key 需为 ${declared.joinToString("|")}（当前为 null）"
            }

            typeError(key, declaredTypes, value)?.let { return withHint(decl, it) }
            enumError(key, decl, value)?.let { return withHint(decl, it) }
            numberRangeError(key, decl, value)?.let { return withHint(decl, it) }
            stringLengthError(key, decl, value)?.let { return withHint(decl, it) }
        }
        return null
    }

    /** schema 声明的类型列表；`type` 可以是字符串或数组。 */
    private fun typesOf(decl: JsonObject): List<String> = when (val type = decl["type"]) {
        is JsonPrimitive -> listOf(type.content)
        is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.content }
        else -> emptyList()
    }

    /** 实际类型名，与 JSON Schema 的类型名对齐。 */
    private fun actualType(value: JsonElement): String = when (value) {
        is JsonNull -> "null"
        is JsonObject -> "object"
        is JsonArray -> "array"
        is JsonPrimitive -> when {
            value.isString -> "string"
            value.content == "true" || value.content == "false" -> "boolean"
            INTEGER_PATTERN.matches(value.content) -> "integer"
            value.content.toDoubleOrNull() != null -> "number"
            else -> "scalar"
        }
    }

    /** `number` 接受整数与小数；`integer` 只接受不含小数点的字面量。 */
    private fun satisfies(declared: String, actual: String): Boolean = when (declared) {
        actual -> true
        "number" -> actual == "integer" || actual == "number"
        else -> false
    }

    private fun typeError(key: String, declaredTypes: List<String>, value: JsonElement): String? {
        val declared = declaredTypes.filter { it != "null" }
        if (declared.isEmpty()) return null
        val actual = actualType(value)
        if (declared.any { satisfies(it, actual) }) return null
        return "参数 $key 需为 ${declared.joinToString("|")}（当前为 $actual）"
    }

    private fun enumError(key: String, decl: JsonObject, value: JsonElement): String? {
        val options = decl["enum"] as? JsonArray ?: return null
        val allowed = options.mapNotNull { it as? JsonPrimitive }
        if (allowed.isEmpty()) return null
        val raw = value as? JsonPrimitive
        // 字符串 enum 与数字 enum 分开比较，避免 "1" 命中 1。
        if (raw != null && allowed.any { it.content == raw.content && it.isString == raw.isString }) {
            return null
        }
        val current = display(value)
        return "参数 $key 非法：$current（可选 ${options.joinToString("|") { display(it) }}）"
    }

    private fun numberRangeError(key: String, decl: JsonObject, value: JsonElement): String? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val current = primitive.content.toDoubleOrNull() ?: return null
        val minRaw = (decl["minimum"] as? JsonPrimitive)?.content
        val maxRaw = (decl["maximum"] as? JsonPrimitive)?.content
        val min = minRaw?.toDoubleOrNull()
        val max = maxRaw?.toDoubleOrNull()
        val minText = formatBound(minRaw)
        val maxText = formatBound(maxRaw)
        return when {
            min != null && max != null && (current < min || current > max) ->
                "参数 $key 需在 $minText..$maxText 之间（当前 ${primitive.content}）"
            min != null && max == null && current < min ->
                "参数 $key 最小值为 $minText（当前 ${primitive.content}）"
            max != null && min == null && current > max ->
                "参数 $key 最大值为 $maxText（当前 ${primitive.content}）"
            else -> null
        }
    }

    private fun stringLengthError(key: String, decl: JsonObject, value: JsonElement): String? {
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val min = (decl["minLength"] as? JsonPrimitive)?.content?.toIntOrNull()
        val max = (decl["maxLength"] as? JsonPrimitive)?.content?.toIntOrNull()
        return when {
            min != null && max != null && text.length !in min..max ->
                "参数 $key 长度需在 $min..$max 之间（当前 ${text.length}）"
            min != null && max == null && text.length < min ->
                "参数 $key 长度不得小于 $min（当前 ${text.length}）"
            max != null && min == null && text.length > max ->
                "参数 $key 长度不得超过 $max（当前 ${text.length}）"
            else -> null
        }
    }

    /** 错误文案里展示枚举值/当前值：字符串按原文，其它按 JSON 字面量。 */
    private fun display(value: JsonElement): String = when (value) {
        is JsonPrimitive -> value.content
        else -> value.toString()
    }

    /**
     * 边界值展示：整数值不写成 `1.0`，让报错里的区间可以直接照着调用。
     * 非整数（如 scrim 的 0.1..1.0）保持 schema 里的原始字面量。
     */
    private fun formatBound(raw: String?): String {
        if (raw == null) return ""
        val number = raw.toDoubleOrNull() ?: return raw
        val integral = number.isFinite() && number % 1.0 == 0.0 &&
            number >= -9.0e15 && number <= 9.0e15
        return if (integral) number.toLong().toString() else raw
    }

    /**
     * 属性声明可选 `x-error-hint`：越界时补一句「该怎么调用」，
     * 让调用方不必再翻 tools/list 就能自己纠正参数。
     */
    private fun withHint(decl: JsonObject, message: String): String {
        val hint = (decl["x-error-hint"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: return message
        return "$message；$hint"
    }
}
