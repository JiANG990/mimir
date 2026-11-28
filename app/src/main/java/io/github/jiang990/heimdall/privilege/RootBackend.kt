package io.github.jiang990.heimdall.privilege

import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import io.github.jiang990.heimdall.log.LogBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
        /** 主动探测的超时（毫秒）：KernelSU 首次授权弹窗要等用户点「允许」。 */
        private const val PROBE_TIMEOUT_MS = 20_000L

        /** 探测日志里 stderr 的截断长度。 */
        private const val LOG_SNIPPET = 200

        /** exec 是阻塞调用，放到独立线程上才能被 [withTimeoutOrNull] 的取消打断。 */
        private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * 主动探测 Root 授权（design.md §5）。
         *
         * **为什么不能只看 `Shell.getShell().isRoot`**：KernelSU 的授权弹窗是
         * 「第一次真正执行 su 时」才出现的，被动读取 `isRoot` 永远不会触发弹窗，
         * 于是永远返回 false。这里主动执行 `id`，让 libsu 真正拉起 su 进程。
         *
         * @return [RootState.GRANTED] 输出含 `uid=0`；[RootState.PENDING] 超时或被拒
         *   （用户可能还没点弹窗，可重试）；[RootState.UNAVAILABLE] su 不可用。
         */
        suspend fun probe(): RootState {
            val startedAt = SystemClock.elapsedRealtime()
            return try {
                val deferred = probeScope.async { Shell.cmd("id").exec() }
                val result = withTimeoutOrNull(PROBE_TIMEOUT_MS) { deferred.await() }
                val elapsed = SystemClock.elapsedRealtime() - startedAt

                if (result == null) {
                    // 超时不等于失败：KernelSU 弹窗可能还挂着，用户可以点允许后重试
                    LogBus.warn("Root 探测超时（${elapsed}ms）：cmd=id，等待 KernelSU 授权弹窗")
                    deferred.cancel()
                    return RootState.PENDING
                }

                val stdout = result.out.joinToString("\n")
                val stderr = result.err.joinToString("\n").take(LOG_SNIPPET)
                LogBus.info(
                    "Root 探测：cmd=id exit=${result.code} elapsed=${elapsed}ms " +
                        "stderr=${stderr.ifBlank { "（空）" }}"
                )
                when {
                    stdout.contains("uid=0") -> RootState.GRANTED
                    result.code != 0 -> RootState.PENDING // su 被拒 / 用户点了拒绝
                    else -> RootState.UNAVAILABLE // 有输出但不是 uid 0，说明没真正提权
                }
            } catch (t: Throwable) {
                // 用类名判断，避免依赖 libsu 内部异常类型的可见性
                val name = t.javaClass.simpleName
                if (name.contains("NoShell", ignoreCase = true) ||
                    name.contains("NotFound", ignoreCase = true)
                ) {
                    LogBus.warn("Root 不可用：${t.message ?: name}")
                    RootState.UNAVAILABLE
                } else {
                    // 其它异常（含命令超时）一律当作「可重试」
                    LogBus.warn("Root 探测异常（可重试）：${t.message ?: name}")
                    RootState.PENDING
                }
            }
        }
    }
}
