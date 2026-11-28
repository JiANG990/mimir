package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap

/**
 * `perf` —— mem/gfx/cpu/threads 性能摘要。
 *
 * TODO(M5)：按 docs/design.md 对应章节实现；实现后把 `implemented` 改为 true
 * 并补全 inputSchema（参数见设计文档工具清单）。
 *
 * M1 占位：`implemented = false`，默认不会出现在 tools/list，避免客户端调用必然失败。
 */
object PerfTool : HeimdallTool {
    override val name: String = "perf"
    override val description: String = "mem/gfx/cpu/threads 性能摘要（M1 未实现）"
    override val pkg: ToolPackage = ToolPackage.DEBUG
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.PERF)
    override val implemented: Boolean = false
}
