package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.log.LogLevel
import io.github.jiang990.mimir.security.Redactor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `mimir://logs` 只读资源：网关自身运行日志（[LogBus] 内存环形缓冲，最近 [LogBus.MAX_ENTRIES] 条）。
 *
 * 可选过滤参数（与 `mimir://tools` 的 `only` 一样从 `resources/read` 的 params 读）：
 * - `level`：`INFO` / `WARN` / `ERROR`，字符串（逗号或空格分隔）或字符串数组，大小写不敏感；
 * - `since_ms`：epoch 毫秒，只返回该时间及之后的条目；
 * - `limit`：最多返回多少条，默认 [DEFAULT_LIMIT]，范围 1..[LogBus.MAX_ENTRIES]。
 *
 * 按时间正序（旧 → 新）返回最近匹配的 `limit` 条；`truncated=true` 表示匹配数超过 limit 被截尾。
 * 日志只存在进程内，重启即清空；完整落盘文件是 `filesDir/mimir.log`，不属于本资源。
 */
object LogsResource {

    const val DEFAULT_LIMIT = 50

    fun render(params: JsonObject? = null): String {
        val all = LogBus.entries.value
        val levels = parseLevels(params?.get("level"))
        val sinceMs = longParam(params, "since_ms")
        val limit = (intParam(params, "limit") ?: DEFAULT_LIMIT)
            .coerceIn(1, LogBus.MAX_ENTRIES)
        val matched = all.filter { entry ->
            (levels == null || entry.level in levels) &&
                (sinceMs == null || entry.time >= sinceMs)
        }
        // entries 的存储顺序是新 → 旧；返回最近 limit 条并翻成时间正序，便于阅读
        val selected = matched.take(limit).reversed()
        return buildJsonObject {
            put("count", selected.size)
            put("matched", matched.size)
            put("limit", limit)
            put("total_in_memory", all.size)
            put("max_entries", LogBus.MAX_ENTRIES)
            put("truncated", matched.size > selected.size)
            putJsonObject("filter") {
                if (levels != null) {
                    put("level", buildJsonArray { levels.forEach { add(JsonPrimitive(it.name)) } })
                }
                if (sinceMs != null) put("since_ms", sinceMs)
            }
            put(
                "note",
                "LogBus 内存环形缓冲（最近 ${LogBus.MAX_ENTRIES} 条），进程重启即清空；" +
                    "按时间正序返回最近 $limit 条匹配项。完整落盘日志见 filesDir/mimir.log。",
            )
            put("entries", buildJsonArray {
                selected.forEach { entry ->
                    add(buildJsonObject {
                        put("time", entry.time)
                        put("level", entry.level.name)
                        entry.sourceIp?.let { put("source_ip", it) }
                        entry.tool?.let { put("tool", it) }
                        entry.backend?.let { put("backend", it) }
                        entry.elapsedMs?.let { put("elapsed_ms", it) }
                        put("is_error", entry.isError)
                        put("summary", Redactor.sanitizeText(entry.summary))
                    })
                }
            })
        }.toString()
    }

    /** `level` 过滤：接受 "WARN,ERROR" 这种字符串或 ["warn","error"] 数组；未提供返回 null（不过滤）。 */
    private fun parseLevels(raw: JsonElement?): Set<LogLevel>? {
        val tokens = when (raw) {
            is JsonPrimitive -> raw.content.split(',', ' ', '|')
            is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.content }
            else -> return null
        }
        return tokens.mapNotNull { token ->
            val name = token.trim()
            if (name.isEmpty()) null else LogLevel.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }.toSet()
    }

    private fun longParam(params: JsonObject?, key: String): Long? {
        val p = params?.get(key) as? JsonPrimitive ?: return null
        return if (p.isString) null else p.content.toLongOrNull()
    }

    private fun intParam(params: JsonObject?, key: String): Int? {
        val p = params?.get(key) as? JsonPrimitive ?: return null
        return if (p.isString) null else p.content.toIntOrNull()
    }
}
