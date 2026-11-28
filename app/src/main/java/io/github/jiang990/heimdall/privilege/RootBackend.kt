package io.github.jiang990.heimdall.privilege

import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import io.github.jiang990.heimdall.log.LogBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Root 后端（libsu + KernelSU/Magisk 授权，实际身份 uid 0）。
 * 拥有全能力（design.md §5 矩阵第一列）。
 *
 * 注意：libsu 的 `exec()` 是阻塞调用，这里统一放到 [Dispatchers.IO]，
 * 超时与串行化由 [io.github.jiang990.heimdall.shell.ShellRunner] 负责。
 */
class RootBackend : PrivBackend {

    override val level: Level = Level.ROOT

    override fun capabilities(): Set<Cap> = Cap.entries.toSet()

    override suspend fun shell(cmd: String, timeoutMs: Int): ShellResult = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val result = Shell.cmd(cmd).exec()
            ShellResult(
                stdout = result.out.joinToString("\n"),
                stderr = result.err.joinToString("\n"),
                exitCode = result.code,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            )
        } catch (t: Throwable) {
            ShellResult(
                stdout = "",
                stderr = "root shell 执行异常：${t.message ?: t.javaClass.simpleName}",
                exitCode = -1,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            )
        }
    }

    companion object {
        /**
         * 探测是否已获得 root。已授权时 `isAppGrantedRoot()` 为 true，不再重复弹授权框；
         * 未授权时会触发一次系统 su 授权请求（服务启动时只调用一次）。
         */
        suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
            try {
                // 已授权时不会重复弹框；未授权时会触发一次系统 su 授权请求
                Shell.getShell().isRoot
            } catch (t: Throwable) {
                LogBus.warn("Root 探测失败：${t.message ?: t.javaClass.simpleName}")
                false
            }
        }
    }
}
