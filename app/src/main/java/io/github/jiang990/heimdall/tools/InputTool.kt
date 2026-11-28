package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap

/**
 * `input` —— 注入点击/滑动/文本/按键（input 命令或无障碍手势）。
 *
 * TODO(M4)：按 docs/design.md 对应章节实现；实现后把 `implemented` 改为 true
 * 并补全 inputSchema（参数见设计文档工具清单）。
 *
 * M1 占位：`implemented = false`，默认不会出现在 tools/list，避免客户端调用必然失败。
 */
object InputTool : HeimdallTool {
    override val name: String = "input"
    override val description: String = "注入点击/滑动/文本/按键（input 命令或无障碍手势）（M1 未实现）"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.INPUT)
    override val implemented: Boolean = false
}
