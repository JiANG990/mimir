package io.github.jiang990.mimir.tools

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 后台任务注册表（`job` 工具与 `shell background=true` 共用）。
 *
 * 用 [ProcessBuilder] 直接起 `sh -c`，进程内持有句柄，`status` 随时取尾部输出。
 * 注意：ProcessBuilder 起的是**应用自身身份**；即便特权后端是 Root，
 * 这里的命令也**不是** root 执行，调用方必须用 `identity:"app"` 如实标注。
 *
 * job 生命周期 = 进程生命周期：进程被杀后注册表清空，不跨重启持久化。
 */
internal object JobStore {

    /** 一次任务在某个时刻的只读快照，供工具层组装 JSON。 */
    data class Snapshot(
        val id: String,
        val cmd: String,
        val state: String,
        val exitCode: Int?,
        val elapsedMs: Long,
        val stdoutTail: String,
        val stderrTail: String,
        /** 本次调用是否真的杀掉了进程（已经是结束态时为 false）。 */
        val killed: Boolean = false,
    )

    /**
     * 起一个后台命令并立刻返回 job_id。
     *
     * [timeoutMs] 为 null 表示不限时；到点自动强杀并把 state 置为 `timeout`。
     * 启动失败（`sh` 不存在、进程数超限等）直接抛异常，由调用方转成工具错误。
     */
    fun start(cmd: String, timeoutMs: Int?): String {
        val job = create(cmd)
        val process = try {
            ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(false)
                .start()
        } catch (t: Throwable) {
            jobs.remove(job.id)
            throw t
        }
        job.process = process

        // 后台读走 stdout/stderr，避免管道写满把子进程卡死。
        pump(job, process.inputStream.bufferedReader(), job.stdout)
        pump(job, process.errorStream.bufferedReader(), job.stderr)

        Thread {
            val code = try {
                process.waitFor()
            } catch (t: Throwable) {
                -1
            }
            job.finish(code)
        }.apply { isDaemon = true; name = "mimir-job-wait-${job.id}" }.start()

        if (timeoutMs != null) {
            Thread {
                try {
                    Thread.sleep(timeoutMs.toLong())
                } catch (ignored: InterruptedException) {
                    return@Thread
                }
                if (job.state == "running") {
                    job.state = "timeout"
                    process.destroyForcibly()
                }
            }.apply { isDaemon = true; name = "mimir-job-timeout-${job.id}" }.start()
        }

        return job.id
    }

    /** null 表示没有这个 job。 */
    fun status(id: String): Snapshot? = jobs[id]?.snapshot(killed = false)

    fun list(): List<Snapshot> = jobs.values.sortedBy { it.id }.map { it.snapshot(killed = false) }

    /** null 表示没有这个 job；已经是结束态时原样返回（killed=false）。 */
    fun kill(id: String): Snapshot? {
        val job = jobs[id] ?: return null
        if (job.state != "running") return job.snapshot(killed = false)
        job.state = "killed"
        job.process?.destroyForcibly()
        return job.snapshot(killed = true)
    }

    /** 逐行读到有界缓冲；读线程结束后关掉流，避免进程退出后仍有句柄。 */
    private fun pump(job: Job, reader: java.io.BufferedReader, tail: BoundedTail) {
        Thread {
            try {
                reader.use { r ->
                    val line = StringBuilder()
                    var c = r.read()
                    while (c >= 0) {
                        line.append(c.toChar())
                        if (c == '\n'.code) {
                            tail.append(line.toString())
                            line.setLength(0)
                        }
                        c = r.read()
                    }
                    if (line.isNotEmpty()) tail.append(line.toString())
                }
            } catch (ignored: Throwable) {
                // 进程被 kill 时流会断，属预期。
            }
        }.apply { isDaemon = true; name = "mimir-job-io-${job.id}" }.start()
    }

    /** 有界尾部缓冲：只保留最后 limit 个字符（stdout/stderr 各 64 KiB）。 */
    private class BoundedTail(private val limit: Int) {
        private val sb = StringBuilder()

        @Synchronized
        fun append(text: String) {
            sb.append(text)
            if (sb.length > limit * 2) sb.delete(0, sb.length - limit)
        }

        @Synchronized
        fun text(): String =
            if (sb.length > limit) sb.substring(sb.length - limit) else sb.toString()
    }

    private class Job(val id: String, val cmd: String) {
        @Volatile var process: Process? = null
        @Volatile var state: String = "running"
        @Volatile var exitCode: Int? = null
        private val startedAt = SystemClock.elapsedRealtime()
        @Volatile private var finishedAt: Long? = null
        val stdout = BoundedTail(TAIL_CHARS)
        val stderr = BoundedTail(TAIL_CHARS)

        fun elapsedMs(): Long = (finishedAt ?: SystemClock.elapsedRealtime()) - startedAt

        fun finish(code: Int) {
            exitCode = code
            finishedAt = SystemClock.elapsedRealtime()
            // timeout / killed 是调用方的意图，不覆盖。
            if (state == "running") state = "exited"
        }

        fun snapshot(killed: Boolean): Snapshot = Snapshot(
            id = id,
            cmd = cmd,
            state = state,
            exitCode = exitCode,
            elapsedMs = elapsedMs(),
            stdoutTail = stdout.text(),
            stderrTail = stderr.text(),
            killed = killed,
        )
    }

    private val seq = AtomicInteger(0)
    private val jobs = ConcurrentHashMap<String, Job>()

    private fun create(cmd: String): Job {
        val id = "job-" + seq.incrementAndGet()
        val job = Job(id, cmd)
        jobs[id] = job
        return job
    }

    private const val TAIL_CHARS = 64 * 1024
}
