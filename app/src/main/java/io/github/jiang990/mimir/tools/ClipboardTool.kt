package io.github.jiang990.mimir.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 剪贴板读写（design.md §0.1），拆成两个工具而不是一个 `op` 开关：
 *
 * - `clipboard_get`：纯读，`readOnlyHint=true`，不需要批准；
 * - `clipboard_set`：覆盖剪贴板，需要在审阅后带批准令牌执行。
 *
 * 拆开的理由：调用方按 annotations 判断读写，`op=set` 藏在只读工具里会让闸门失效。
 *
 * 中文/表情只能走「set 剪贴板 + KEYCODE_PASTE」这条路，`input text` 只支持 ASCII。
 * `setPrimaryClip` 必须在主线程；Android 10+ 只有前台应用能读剪贴板，
 * 读不到时返回明确 error，而不是假装空内容。
 */
object ClipboardGetTool : MimirTool {

    override val name: String = "clipboard_get"
    override val description: String =
        "读取当前剪贴板文本（Android 10+ 仅前台应用可读，后台调用会返回明确错误）"
    override val shortDescription: String = "读取当前剪贴板文本"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.CLIPBOARD)
    override val readOnly: Boolean = true

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val manager = ctx.appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ToolResult.error("系统没有 ClipboardManager")
        return ClipboardOps.read(ctx, manager)
    }
}

object ClipboardSetTool : MimirTool {

    /** Android 剪贴板对超大内容行为不确定（截断或 OOM），先挡住。 */
    private val maxTextChars = 65_536

    override val name: String = "clipboard_set"
    override val description: String =
        "写入剪贴板文本（支持中文与表情，可再配合 input keyevent 279 粘贴）；会覆盖原内容，需批准"
    override val shortDescription: String = "写入剪贴板文本，会覆盖原内容"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.CLIPBOARD)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("text") {
                put("type", "string")
                put("description", "要写入剪贴板的文本（支持中文与表情；上限 65536 字符）")
                put("maxLength", 65_536)
            }
        }
        put("required", kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("text"))
        })
    }

    /**
     * 参数校验必须在签发批准令牌之前。
     *
     * `text` 是 schema 里的 required + string，缺参或类型错以前会直接签出一张
     * `preview.length:0` 的白板卡片；而本工具 `reversible:false`、不备份剪贴板原文，
     * 一旦批准原文就没了——审阅者必须能分辨「显式清空」和「根本没传」。
     */
    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val raw = args["text"]
        if (raw == null || raw is JsonNull) return "invalid_arguments: 缺少参数 text（字段是必需的，可为空字符串以清空剪贴板）"
        val primitive = raw as? JsonPrimitive
            ?: return "invalid_arguments: text 需为字符串（当前为复合值）"
        if (!primitive.isString) return "invalid_arguments: text 需为字符串（当前不是字符串）"
        if (primitive.content.length > maxTextChars) {
            return "invalid_arguments: text 过长（${primitive.content.length} 字符，上限 $maxTextChars）"
        }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val text = args.stringOrNull("text")
        if (text == null) return ToolResult.error("缺少参数 text")
        val manager = ctx.appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ToolResult.error("系统没有 ClipboardManager")
        return ClipboardOps.write(manager, text)
    }
}

/** 两个剪贴板工具共用的实现。 */
private object ClipboardOps {

    suspend fun read(ctx: ToolContext, manager: ClipboardManager): ToolResult =
        withContext(Dispatchers.Main) {
            try {
                if (!manager.hasPrimaryClip()) {
                    return@withContext emptyResult()
                }
                val clip = manager.primaryClip
                if (clip == null || clip.itemCount == 0) {
                    return@withContext emptyResult()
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

    suspend fun write(manager: ClipboardManager, text: String): ToolResult =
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

    private fun emptyResult(): ToolResult = ToolResult.ok(
        buildJsonObject {
            put("text", "")
            put("empty", true)
        }.toString(),
    )
}
