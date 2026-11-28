package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap

/**
 * `env` —— 返回 SDK/ABI/屏幕密度/locale/机型等环境事实。
 *
 * TODO(M4)：按 docs/design.md 对应章节实现；实现后把 `implemented` 改为 true
 * 并补全 inputSchema（参数见设计文档工具清单）。
 *
 * M1 占位：`implemented = false`，默认不会出现在 tools/list，避免客户端调用必然失败。
 */
object EnvTool : HeimdallTool {
    override val name: String = "env"
    override val description: String = "返回 SDK/ABI/屏幕密度/locale/机型等环境事实（M1 未实现）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.ENV)
    override val implemented: Boolean = false
}
