package io.github.jiang990.heimdall.privilege

/**
 * 受限档：无 Root / Shizuku / ADB 时的兜底（design.md §5 第四档）。
 * M1 不实现无障碍与 MediaProjection，所以能力集为空：网关仍能启动、接受连接，
 * 但 `tools/list` 为空，避免返回注定失败的工具。
 */
class RestrictedBackend : PrivBackend {

    override val level: Level = Level.RESTRICTED

    override fun capabilities(): Set<Cap> = emptySet()

    override suspend fun shell(cmd: String, timeoutMs: Int): ShellResult = ShellResult(
        stdout = "",
        stderr = "当前为受限档（未获得 Root / Shizuku），不能执行 shell",
        exitCode = -1,
        elapsedMs = 0,
    )
}
