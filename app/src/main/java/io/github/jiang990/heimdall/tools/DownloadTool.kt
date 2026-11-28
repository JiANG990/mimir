package io.github.jiang990.heimdall.tools

import io.github.jiang990.heimdall.privilege.Cap

/**
 * `download` —— 从 URL 下载文件到应用目录，用于拉取 CI 产物。
 *
 * TODO(M4)：按 docs/design.md 对应章节实现；实现后把 `implemented` 改为 true
 * 并补全 inputSchema（参数见设计文档工具清单）。
 *
 * M1 占位：`implemented = false`，默认不会出现在 tools/list，避免客户端调用必然失败。
 */
object DownloadTool : HeimdallTool {
    override val name: String = "download"
    override val description: String = "从 URL 下载文件到应用目录，用于拉取 CI 产物（M1 未实现）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.DOWNLOAD)
    override val implemented: Boolean = false
}
