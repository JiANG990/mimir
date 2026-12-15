package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `settings`（dev / sensitive）——读取/写入 system/secure/global 设置（design.md §6.5）。
 *
 * `ns` 走白名单，`key` 非空并做 shell 转义；`put` 必须显式给出 `value`
 * （允许空字符串，但字段不能缺）。
 */
object SettingsTool : MimirTool {

    override val name: String = "settings"
    override val description: String = "读取或写入 Android settings（system/secure/global 三个命名空间）"
    override val shortDescription: String = "读改系统设置项（system/secure/global）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.SETTINGS)

    private val NAMESPACES = setOf("system", "secure", "global")

    override fun mutating(args: JsonObject): Boolean =
        args.stringOrNull("op")?.trim()?.lowercase() == "put"

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（get|put）"
        if (op !in setOf("get","put")) return "op 非法：$op（可选 get|put）"

        // 值域校验必须在签发批准令牌之前完成：否则非法 ns/key 会被包装成
        // 一条看起来正常的「修改 xxx = xxx」申请送给人审阅。
        val ns = args.stringOrNull("ns")?.trim()
        if (ns.isNullOrEmpty()) return "缺少参数 ns（可选 system|secure|global）"
        if (ns !in NAMESPACES) return "ns 非法：$ns（可选 system|secure|global）"

        val key = args.stringOrNull("key")
        if (key.isNullOrBlank()) return "缺少参数 key（不能为空白）"

        if (op == "put") {
            if (!args.containsKey("value")) return "缺少参数 value（put 必填，可为空字符串）"
            if (args.stringOrNull("value") == null) return "value 非法：必须是字符串（可为空字符串）"
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "get 读取 / put 写入")
                put("enum", buildJsonArray {
                    add(JsonPrimitive("get"))
                    add(JsonPrimitive("put"))
                })
            }
            putJsonObject("ns") {
                put("type", "string")
                put("description", "命名空间")
                put("enum", buildJsonArray {
                    listOf("system", "secure", "global").forEach { add(JsonPrimitive(it)) }
                })
            }
            putJsonObject("key") {
                put("type", "string")
                put("description", "设置项键名，如 screen_brightness")
            }
            putJsonObject("value") {
                put("type", "string")
                put("description", "写入值；op=put 时必填（可为空字符串）")
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "命令超时毫秒，默认 15000，上限 30000")
                put("minimum", 100)
                put("maximum", ShellRunner.MAX_TIMEOUT_MS)
                put("default", ShellRunner.DEFAULT_TIMEOUT_MS)
            }
        }
        put("required", buildJsonArray {
            add(JsonPrimitive("op"))
            add(JsonPrimitive("ns"))
            add(JsonPrimitive("key"))
        })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return ToolResult.error("缺少参数 op")
        val ns = args.stringOrNull("ns")?.trim()?.lowercase()
            ?: return ToolResult.error("缺少参数 ns")
        if (ns !in NAMESPACES) {
            return ToolResult.error("ns 必须是 system/secure/global 之一")
        }
        val key = args.stringOrNull("key")
        if (key.isNullOrBlank()) return ToolResult.error("缺少参数 key")
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        return when (op) {
            "get" -> {
                val result = ctx.shell.run("settings get $ns ${quote(key)}", timeoutMs)
                if (result.timedOut) {
                    ToolResult.error("读取设置超时（${timeoutMs}ms）")
                } else if (result.exitCode != 0) {
                    ToolResult.error("读取设置失败：${result.stderr.ifBlank { "exit=${result.exitCode}" }}")
                } else {
                    // `settings get` 对不存在的键打印 "null"（或空串），和「键存在且值就是 null」
                    // 无法区分；这里显式判定为 not found，不用 value:null 假装读取成功。
                    val raw = result.stdout.trim()
                    if (raw.isEmpty() || raw == "null") {
                        val text = buildJsonObject {
                            put("op", "get")
                            put("ns", ns)
                            put("key", key)
                            put("found", false)
                            put("code", "setting_not_found")
                            put("error", "$ns/$key 不存在（settings get 返回 ${if (raw.isEmpty()) "空" else "null"}）")
                            put("hint", "该键可能未设置或被厂商覆盖；用 settings list $ns 查看真实存在的键")
                        }.toString()
                        ToolResult.error(text)
                    } else {
                        val text = buildJsonObject {
                            put("op", "get")
                            put("ns", ns)
                            put("key", key)
                            put("found", true)
                            put("value", raw)
                        }.toString()
                        ToolResult.ok(text)
                    }
                }
            }
            "put" -> {
                if (!args.containsKey("value")) return ToolResult.error("缺少参数 value")
                val value = args.stringOrNull("value") ?: ""
                val command = "settings put $ns ${quote(key)} ${quote(value)}"
                val result = ctx.shell.run(command, timeoutMs)
                val success = !result.timedOut && result.exitCode == 0
                val text = buildJsonObject {
                    put("op", "put")
                    put("ns", ns)
                    put("key", key)
                    put("value", value)
                    put("command", command)
                    put("stdout", result.stdout)
                    put("stderr", result.stderr)
                    put("exit_code", result.exitCode)
                    put("elapsed_ms", result.elapsedMs)
                    put("timed_out", result.timedOut)
                    put("success", success)
                }.toString()
                ToolResult(text, isError = !success)
            }
            else -> ToolResult.error("未知 op：$op（支持 get/put）")
        }
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
