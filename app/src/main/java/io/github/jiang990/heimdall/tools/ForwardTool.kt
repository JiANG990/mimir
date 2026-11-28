package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap

/**
 * `forward` —— adb forward 端口转发，调试 WebView / 本地服务。
 *
 * TODO(M6)：按 docs/design.md 对应章节实现；实现后把 `implemented` 改为 true
 * 并补全 inputSchema（参数见设计文档工具清单）。
 *
 * M1 占位：`implemented = false`，默认不会出现在 tools/list，避免客户端调用必然失败。
 */
object ForwardTool : HeimdallTool {
    override val name: String = "forward"
    override val description: String = "adb forward 端口转发，调试 WebView / 本地服务（M1 未实现）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.FORWARD)
    override val implemented: Boolean = false
}
