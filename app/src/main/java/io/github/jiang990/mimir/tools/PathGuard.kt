package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 受保护路径判定的唯一入口。
 *
 * 历史上 `/download`、`file delete`、`file write` 各写了一遍路径检查，其中 write 漏了
 * 一轮，`/data/adb`（KernelSU 模块目录）在签发批准令牌前没有被拦下。根因不是某一处写错，
 * 而是「同一份策略存在三份实现」。这里把「哪个工具、哪个 op 要判定」也收成一处，
 * 由 [ToolRegistry] 在签发令牌之前统一调用；各工具自己的 validate() 只作为二次防线。
 */
internal object PathGuard {

    /** 工具名 → 需要判定的 op；`*` 表示该工具所有请求都判定（没有 op 参数）。 */
    private val WRITE_OPS: Map<String, Set<String>> = mapOf(
        "file" to setOf("write", "delete"),
        // download 没有 op 参数，任何请求都会落盘
        "download" to setOf("*"),
    )

    /**
     * 返回 null 表示放行；否则返回「错误码: 说明」，由调用方结构化输出。
     *
     * 判定必须在签发批准令牌之前：令牌只是参数的摘要，同一个指纹恒等，
     * 先签发再拒绝会让审阅者收到一张本该不存在的审批卡片。
     */
    fun check(tool: String, args: JsonObject): String? {
        val path = args.stringOrNull("path")?.trim().orEmpty()
        if (path.isEmpty()) return null
        val ops = WRITE_OPS[tool] ?: return null
        val op = args.stringOrNull("op")?.trim()?.lowercase().orEmpty()
        if ("*" !in ops && op !in ops) return null
        val verb = if (tool == "download" || op == "write") "写入" else "删除"
        val force = args.booleanOrNull("force") == true
        return PathPolicy.checkWritable(path, force, verb)
    }

    /**
     * 写入入口表的只读副本，供自检枚举。
     *
     * 复制一份而不是直接暴露 [WRITE_OPS]：自检只应该读，不能改到网关的判定策略；
     * 迭代顺序保留声明顺序，审计清单里因此稳定输出 file.write,file.delete,download。
     */
    internal fun writeEntries(): Map<String, Set<String>> = WRITE_OPS.mapValues { it.value.toSet() }
}
