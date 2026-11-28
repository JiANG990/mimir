package io.github.jiang990.mimir.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `clipboard`（dev / sensitive）——剪贴板读写（design.md §0.1）。
 *
 * 中文/表情只能走「set 剪贴板 + KEYCODE_PASTE」这条路，`input text` 只支持 ASCII。
 * `setPrimaryClip` 必须在主线程；Android 10+ 只有前台应用能读剪贴板，
 * 读不到时返回明确 error，而不是假装空内容。
 */
object ClipboardTool : MimirTool {

    override val name: String = "clipboard"
    override val description: String =
        "读写剪贴板：set 写入文本（可再配合 input keyevent 279 粘贴），get 读取当前文本（Android 10+ 仅前台可读）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.CLIPBOARD)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("get", "set").forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                })
                put("description", "get=读剪贴板 / set=写剪贴板")
            }
            putJsonObject("text") {
                put("type", "string")
                put("description", "set 必填：要写入的文本（支持中文与表情）")
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（get|set）")
        val manager = ctx.appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ToolResult.error("系统没有 ClipboardManager")

        return when (op) {
            "get" -> get(ctx, manager)
            "set" -> {
                val text = args.stringOrNull("text")
                if (text == null) return ToolResult.error("set 需要参数 text")
                set(manager, text)
            }
            else -> ToolResult.error("不支持的 op：$op（可选 get|set）")
        }
    }

    private suspend fun get(ctx: ToolContext, manager: ClipboardManager): ToolResult =
        withContext(Dispatchers.Main) {
            try {
                if (!manager.hasPrimaryClip()) {
                    return@withContext ToolResult.ok(
                        buildJsonObject {
                            put("text", "")
                            put("empty", true)
                        }.toString(),
                    )
                }
                val clip = manager.primaryClip
                if (clip == null || clip.itemCount == 0) {
                    return@withContext ToolResult.ok(
                        buildJsonObject {
                            put("text", "")
                            put("empty", true)
                        }.toString(),
                    )
                }
                val text = clip.getItemAt(0).coerceToText(ctx.appContext)?.toString().orEmpty()
                ToolResult.ok(
                    buildJsonObject {
                        put("text", text)
                        put("empty", text.isEmpty())
                    }.toString(),
                )
            } catch (e: SecurityException) {
                ToolResult.error("后台应用无法读取剪贴板（Android 10+ 只允许前台应用读取）：${e.message ?: "SecurityException"}")
            } catch (t: Throwable) {
                ToolResult.error("读取剪贴板失败：${t.message ?: t.javaClass.simpleName}")
            }
        }

    private suspend fun set(manager: ClipboardManager, text: String): ToolResult =
        withContext(Dispatchers.Main) {
            try {
                // 必须主线程：ClipboardManager.setPrimaryClip 在子线程调用会产生
                // 「ClipboardService 与 UI 线程竞争」的警告甚至丢内容。
                manager.setPrimaryClip(ClipData.newPlainText("mimir", text))
                ToolResult.ok(
                    buildJsonObject {
                        put("ok", true)
                        put("length", text.length)
                        put("hint", "已写入剪贴板；可执行 input keyevent 279（KEYCODE_PASTE）粘贴到焦点输入框")
                    }.toString(),
                )
            } catch (t: Throwable) {
                ToolResult.error("写入剪贴板失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
}
