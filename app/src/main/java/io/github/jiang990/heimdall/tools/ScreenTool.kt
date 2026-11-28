package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap

/**
 * `screen` —— 截图（screencap / MediaProjection），返回文件路径与尺寸。
 *
 * TODO(M4)：按 docs/design.md 对应章节实现；实现后把 `implemented` 改为 true
 * 并补全 inputSchema（参数见设计文档工具清单）。
 *
 * M1 占位：`implemented = false`，默认不会出现在 tools/list，避免客户端调用必然失败。
 */
object ScreenTool : HeimdallTool {
    override val name: String = "screen"
    override val description: String = "截图（screencap / MediaProjection），返回文件路径与尺寸（M1 未实现）"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.SCREEN)
    override val implemented: Boolean = false
}
