package io.github.jiang990.heimdall.shell

import io.github.jiang990.heimdall.privilege.Cap
import io.github.jiang990.heimdall.privilege.PrivBackend
import io.github.jiang990.heimdall.privilege.ShellResult
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * shell 执行器（design.md §10 风险「su 冷启动不可用」的缓解点）。
 *
 * - 懒加载：真正的 shell 由 [PrivBackend] 在首次 [run] 时按需获取（libsu 自身缓存）；
 * - 串行化：同一进程内所有工具共享一个 [Mutex]，避免多条命令互相踩状态；
 * - 超时：用 [withTimeout] 包装后端调用，超时返回 `timedOut=true` 的 [ShellResult]；
 * - 异常归一：任何异常都转换成 [ShellResult]，工具层只处理数据。
 *
 * 已知限制：libsu 的 `exec()` 是不可中断的阻塞调用。超时后调用方会立即返回，
 * 但被放弃的命令可能仍在设备上运行；M1 接受该限制，M2 评估用 `timeout`/进程 kill 改进。
 */
class ShellRunner(
    private val backendProvider: () -> PrivBackend?,
) {

    private val mutex = Mutex()

    suspend fun run(cmd: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS, cwd: String? = null): ShellResult {
        val backend = backendProvider()
            ?: return ShellResult("", "当前没有可用的特权后端", -1, 0)
        if (Cap.SHELL !in backend.capabilities()) {
            return ShellResult("", "当前后端（${backend.level.label}）不支持 shell", -1, 0)
        }

        val command = if (!cwd.isNullOrBlank() && cwd != "/") {
            "cd ${quote(cwd)} && $cmd"
        } else {
            cmd
        }

        return mutex.withLock {
            try {
                withTimeout(timeoutMs.toLong()) {
                    backend.shell(command, timeoutMs)
                }
            } catch (e: TimeoutCancellationException) {
                ShellResult(
                    stdout = "",
                    stderr = "命令执行超时（${timeoutMs}ms）；进程可能仍在后台运行",
                    exitCode = -1,
                    elapsedMs = timeoutMs.toLong(),
                    timedOut = true,
                )
            } catch (t: Throwable) {
                ShellResult(
                    stdout = "",
                    stderr = "命令执行异常：${t.message ?: t.javaClass.simpleName}",
                    exitCode = -1,
                    elapsedMs = 0,
                )
            }
        }
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000
        const val MAX_TIMEOUT_MS = 30_000
    }
}
