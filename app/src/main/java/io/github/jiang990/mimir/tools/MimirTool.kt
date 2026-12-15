package io.github.jiang990.mimir.tools

import android.content.Context
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.PrivBackend
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 能力包：对应 design.md §0 的核心 / 开发 / 调试 / 架构补充四组。 */
enum class ToolPackage(val label: String) {
    CORE("核心"),
    DEV("开发"),
    DEBUG("调试"),
    APPS("架构补充"),
}

/** 短描述长度上限（字符数）。 */
const val SHORT_DESCRIPTION_MAX_CHARS = 40

/** 取第一句并截到 [maxChars] 内；`shortDescription` 的默认实现与旧 compact 逻辑共用。 */
internal fun shortDescriptionOf(text: String, maxChars: Int = SHORT_DESCRIPTION_MAX_CHARS): String {
    val cut = text.indexOfFirst { it == '。' || it == '.' || it == '；' || it == ';' }
    val head = if (cut > 0) text.substring(0, cut + 1) else text
    return if (head.length <= maxChars) head else head.take(maxChars - 1) + "…"
}

/** 工具风险分级（design.md §4.4），dangerous 默认关闭（M1 由能力包开关近似实现）。 */
enum class RiskLevel(val label: String) {
    SAFE("safe"),
    SENSITIVE("sensitive"),
    DANGEROUS("dangerous"),
}

class ToolResult(val text: String, val isError: Boolean = false) {
    companion object {
        fun ok(text: String): ToolResult = ToolResult(text, isError = false)

        /**
         * 失败返回。
         *
         * MCP 客户端对同一个工具必须有稳定的解析路径，所以这里统一兜底：已经是 JSON 对象的
         * 结构化错误（工具自己用 buildJsonObject 拼的）原样透传；纯文本错误一律包成
         * `{"code":"tool_error","error":"…"}`。否则同一个工具成功返回 JSON、失败返回裸字符串，
         * 调用方得写两套解析，也分不清是参数错还是执行错。
         */
        fun error(text: String): ToolResult =
            ToolResult(if (isJsonObjectText(text)) text else wrapError("tool_error", text, null), isError = true)

        /** 显式结构化错误：code 用下划线小写，hint 用于给排查命令。 */
        fun error(code: String, text: String, hint: String? = null): ToolResult =
            ToolResult(wrapError(code, text, hint), isError = true)

        private fun isJsonObjectText(text: String): Boolean {
            val t = text.trim()
            if (!t.startsWith("{") || !t.endsWith("}")) return false
            return try {
                Json.parseToJsonElement(t) is JsonObject
            } catch (_: Exception) {
                false
            }
        }

        private fun wrapError(code: String, text: String, hint: String?): String = buildJsonObject {
            put("code", code)
            put("error", text)
            if (hint != null) put("hint", hint)
        }.toString()
    }
}

/**
 * 工具执行上下文：由 [ToolRegistry] 在调用时构建，工具不持有后端引用。
 *
 * @param sourceIp 调用来源地址（`ToolRegistry.call` / `executePlanStep` 透传）；
 *   `plan` 的落盘审计用它记录每份计划/每一步是谁发起的。非 MCP 路径可为 null。
 */
class ToolContext(
    val appContext: Context,
    val backend: PrivBackend,
    val shell: ShellRunner,
    val sourceIp: String? = null,
)

/**
 * 一个 MCP 工具。
 *
 * M1 只有 `ShellTool` / `LogcatTool` 的 `implemented = true`；其余 20 个是占位实现，
 * 默认不会出现在 `tools/list` 里（见 [ToolRegistry]）。
 */
interface MimirTool {
    val name: String

    /** 完整说明，供 `mimir://tools` 资源与 `tools/list?verbose=true` 使用。 */
    val description: String

    /**
     * 短描述（≤40 字），`tools/list` 默认返回的就是它：客户端每轮都把 tools 数组带进模型请求，
     * 完整说明是每轮都在付的 token 成本，详细参数留给需要时再读 `mimir://tools`。
     *
     * 默认取 [description] 第一句并截断到 40 字；实现类应显式覆盖成一句准确的中文短句。
     */
    val shortDescription: String
        get() = shortDescriptionOf(description, SHORT_DESCRIPTION_MAX_CHARS)

    val pkg: ToolPackage
    val risk: RiskLevel
    val requiredCaps: Set<Cap>

    /** 是否已实现。占位工具必须为 false，避免客户端调用必然失败。 */
    val implemented: Boolean get() = true

    /**
     * 只读工具：只看不改，全局只读模式下仍然可用。
     *
     * 默认按风险等级推导——safe 视为只读，sensitive/dangerous 一律视为可能写入。
     * 宁可把没写能力的工具标成可写，也不能把能写的工具标成只读。
     */
    val readOnly: Boolean get() = risk == RiskLevel.SAFE

    /** 破坏性工具（会删数据/改系统），对应 MCP 的 destructiveHint。 */
    val destructive: Boolean get() = risk == RiskLevel.DANGEROUS

    /**
     * 参数语义校验（schema 之外的取值、必填组合校验），在**签发批准令牌之前**调用。
     *
     * 批准闸门的价值是「人看一眼能不能执行」，所以非法参数必须在发令牌前就被拒绝，
     * 否则非法操作会被包装成一条看起来正常的 action 送给人审阅。返回 null 表示通过。
     */
    fun validate(args: JsonObject): String? = rejectUnknownArguments(args)

    /**
     * 本次调用是否在显式 `force` 下穿透了路径保护。
     *
     * 返回被强制放行的原始路径；没有强制放行返回 null。审批层据此在动作摘要里标
     * `forced:true` 并改写 action，让审阅者看出这不是普通写入。
     */
    fun forcedPath(args: JsonObject): String? = null

    /**
     * 未声明参数的兜底拒绝。
     *
     * 网关层（ToolRegistry）在 validate 之前已按 schema 白名单拒绝一次，这里再兜一次是为了
     * 让「工具自身的契约」也成立：任何拿工具对象直接调用的路径（自检、将来别的入口）都不该
     * 静默吞掉 schema 里没有的参数。返回 `错误码: 说明` 由网关映射成结构化错误。
     */
    fun rejectUnknownArguments(args: JsonObject): String? {
        // null = schema 没声明 properties，签不出契约，不做兜底（避免误杀合法的自由参数）。
        // 空集 = 明确声明「本工具不接受任何参数」，任何参数都该拒。
        val declared = declaredPropertyKeys() ?: return null
        val unknown = args.keys - declared - setOf("confirm")
        if (unknown.isEmpty()) return null
        if (declared.isEmpty()) {
            return "invalid_arguments: 本工具不接受参数，收到：${unknown.joinToString(",")}"
        }
        val allowed = declared.sorted().joinToString("|")
        return "invalid_arguments: 未知参数：${unknown.joinToString(",")}（可选 $allowed）"
    }

    /** schema 里声明的 properties 键；`properties` 缺失或无法解析时返回 null。 */
    fun declaredPropertyKeys(): Set<String>? = try {
        when (val props = inputSchema()["properties"]) {
            null -> null
            is JsonObject -> props.keys
            else -> null
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * 本次调用是否会改变设备状态。工具级的 [readOnly] 只能说明「最坏情况」，
     * 像 `file`（read/write 混在一个工具里）必须按 op 判断，
     * 否则只读的 `file stat` 会被当成写操作、而 `file write` 反而拿不到撤销信息。
     */
    fun mutating(args: JsonObject): Boolean = !readOnly

    /** 占位工具的统一 schema；实现时覆盖。 */
    fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", "M1 占位工具，schema 在实现时补全")
    }

    suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = placeholder()

    /** 占位工具被误调用时的清晰返回（正常不可达）。 */
    fun placeholder(): ToolResult = ToolResult.error(
        "M1 骨架阶段尚未实现工具 `$name`，请查看 tools/ 目录中的 TODO",
    )
}
