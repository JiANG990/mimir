package io.github.jiang990.mimir.shell

import android.content.Context
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.PrivBackend
import io.github.jiang990.mimir.privilege.ShellResult
import android.os.SystemClock
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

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

    /**
     * shell 工作线程：每次超时被放弃后整体换新，绝不把后续调用排在僵死线程后面。
     *
     * 为什么不能用 `withTimeout { backend.shell(...) }`：libsu 的 `exec()` 是阻塞且
     * **不可中断**的，协程取消对它无效；旧实现里一次挂住的命令会永久持有 Mutex，
     * 之后所有 shell 类工具全部排队，客户端表现为「全员超时」。
     */
    private val worker = AtomicReference(newWorker())

    private val stuckWorkers = AtomicInteger(0)

    private fun newWorker(): ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mimir-shell-worker").apply { isDaemon = true }
    }

    suspend fun run(cmd: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS, cwd: String? = null): ShellResult {
        val backend = backendProvider()
            ?: return ShellResult("", "当前没有可用的特权后端", -1, 0)
        if (Cap.SHELL !in backend.capabilities()) {
            return ShellResult("", "当前后端（${backend.level.label}）不支持 shell", -1, 0)
        }
        if (stuckWorkers.get() >= MAX_STUCK_WORKERS) {
            return ShellResult(
                "",
                "已放弃 $MAX_STUCK_WORKERS 个卡住的 shell 线程，为避免资源耗尽暂时拒绝新的 shell 调用",
                -1,
                0,
                busy = true,
            )
        }

        val command = if (!cwd.isNullOrBlank() && cwd != "/") {
            "cd ${quote(cwd)} && $cmd"
        } else {
            cmd
        }

        // 带超时的取锁：拿不到就立刻告诉调用方「通道忙」，而不是无限排队
        val acquired = withTimeoutOrNull(ACQUIRE_TIMEOUT_MS) { mutex.lock() } != null
        if (!acquired) {
            return ShellResult("", "shell 通道忙：上一条命令仍在运行，请稍后重试", -1, 0, busy = true)
        }
        val startedAt = System.nanoTime()
        try {
            val executor = worker.get()
            val future = executor.submit<ShellResult> {
                // 工作线程里同步等待后端；这是唯一允许阻塞的地方
                runBlocking { backend.shell(command, timeoutMs) }
            }
            return try {
                future.get(timeoutMs.toLong() + HARD_TIMEOUT_GRACE_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                // 放弃等待：换新 worker，旧线程留给它自己烂在那里（有上限），绝不 join
                stuckWorkers.incrementAndGet()
                worker.getAndSet(newWorker()).shutdown()
                GatewayState.shellStuckCount.value = stuckWorkers.get()
                GatewayState.lastShellStuckElapsedMs.value = SystemClock.elapsedRealtime()
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                ShellResult(
                    stdout = "",
                    stderr = "命令执行超时（${timeoutMs}ms）；已放弃等待，原命令可能仍在设备上运行",
                    exitCode = -1,
                    elapsedMs = elapsed,
                    timedOut = true,
                )
            } catch (t: Throwable) {
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                ShellResult(
                    stdout = "",
                    stderr = "命令执行异常：${t.message ?: t.javaClass.simpleName}",
                    exitCode = -1,
                    elapsedMs = elapsed,
                )
            }
        } finally {
            // 无论成败都立刻解锁：僵死线程不参与解锁，避免锁被永久占用
            mutex.unlock()
        }
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000

        /** 等锁上限：拿不到就报「通道忙」，绝不排队。 */
        private const val ACQUIRE_TIMEOUT_MS = 3_000L

        /** 硬超时的额外宽限。 */
        private const val HARD_TIMEOUT_GRACE_MS = 500L

        /** 允许放弃的僵死线程上限，超限后拒绝新调用。 */
        private const val MAX_STUCK_WORKERS = 8
        const val MAX_TIMEOUT_MS = 30_000
    }
}

/**
 * 同步 shell 输出的截断与落盘。
 *
 * 后端（libsu / Shizuku）返回的是完整字符串，没有上限；真正需要限长的是「塞进 MCP 响应」的那份。
 * 这里的规则：
 * - 单条 stdout / stderr 超过 [MAX_FIELD_CHARS] 就截断，并在截断处标注；
 * - 任意一条被截断时，把**完整** stdout + stderr（含分隔）写到 `cacheDir/shell-out-<时间戳>.txt`，
 *   返回绝对路径；
 * - 完整内容超过 [MAX_SPILL_BYTES] 就不落盘（避免把设备存储写爆），返回 null 并给出 note。
 *
 * 落盘失败（存储满、权限异常）不影响命令本身的返回，只是 `full_output_path` 为 null。
 */
object ShellOutput {

    /** 单条字段保留的最大字符数（约 64 KiB 文本）。 */
    const val MAX_FIELD_CHARS = 64 * 1024

    /** 落盘文件的大小上限：5 MB。 */
    const val MAX_SPILL_BYTES = 5L * 1024 * 1024

    /** 一次输出的渲染结果：给 MCP 响应用的字段 + 落盘路径。 */
    class Rendered(
        val stdout: String,
        val stderr: String,
        val truncated: Boolean,
        val fullOutputPath: String?,
        val note: String?,
    )

    private val seq = AtomicInteger(0)

    fun render(appContext: Context, cmd: String, stdout: String, stderr: String): Rendered {
        val outCut = stdout.length > MAX_FIELD_CHARS
        val errCut = stderr.length > MAX_FIELD_CHARS
        if (!outCut && !errCut) return Rendered(stdout, stderr, false, null, null)

        val fullText = buildString {
            append("# cmd: ").append(cmd).append('\n')
            append("=== STDOUT ===\n").append(stdout).append('\n')
            append("=== STDERR ===\n").append(stderr).append('\n')
        }

        var path: String? = null
        var note: String? = null
        if (fullText.toByteArray().size > MAX_SPILL_BYTES) {
            note = "完整输出超过 ${MAX_SPILL_BYTES / 1024 / 1024} MB 上限，未落盘"
        } else {
            path = try {
                spill(appContext, fullText)
            } catch (t: Throwable) {
                note = "完整输出落盘失败：${t.message ?: t.javaClass.simpleName}"
                null
            }
        }

        val marker = path?.let { "\n…[输出已截断，完整内容见 $it]" } ?: "\n…[输出已截断]"
        return Rendered(
            stdout = clip(stdout, marker),
            stderr = clip(stderr, marker),
            truncated = true,
            fullOutputPath = path,
            note = note,
        )
    }

    private fun clip(text: String, marker: String): String =
        if (text.length <= MAX_FIELD_CHARS) text else text.take(MAX_FIELD_CHARS) + marker

    private fun spill(appContext: Context, text: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val name = "shell-out-$stamp-${seq.incrementAndGet()}.txt"
        val file = File(appContext.cacheDir, name)
        file.writeText(text)
        return file.absolutePath
    }
}
