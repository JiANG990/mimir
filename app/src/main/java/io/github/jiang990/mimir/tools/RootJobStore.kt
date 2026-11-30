package io.github.jiang990.mimir.tools

import android.os.SystemClock
import io.github.jiang990.mimir.shell.ShellRunner
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * root 身份的后台任务（`job op=start root=true`）。
 *
 * 为什么不复用 [JobStore]：那个模型的句柄是应用自己的 `Process`，而 root 命令由特权后端执行，
 * 本进程拿不到任何句柄，只能靠「pid + 输出文件」间接管理。两种生命周期管理方式差异太大，
 * 混在一个类里会让 kill/timeout 的语义变得含混，因此分成两个注册表、由 [JobTool] 统一对外。
 *
 * 诚实边界（未在真机全量验证，返回体里也标注）：
 * - pid 来自 `sh -c '... & echo $!'`，是那一层 sh 的 pid；命令内部若再 fork，`kill <pid>`
 *   只终止外层。（`nohup sh -c` 一般会让命令成为该 pid 的进程组首领，但不做额外假设。）
 * - 输出靠轮询 `tail -c`，两次轮询之间被覆盖的内容不可恢复；超过 64 KiB 只保留尾部。
 */
internal object RootJobStore {

    data class Snapshot(
        val id: String,
        val cmd: String,
        val pid: Int,
        val state: String,
        val exitCode: Int?,
        val elapsedMs: Long,
        val stdoutTail: String,
        val stderrTail: String,
        val killed: Boolean = false,
    )

    private const val TAIL_BYTES = 65536
    private const val MARK = "###MIMIR-PROBE###"

    private class Job(
        val id: String,
        val cmd: String,
        val pid: Int,
        val outPath: String,
        val codePath: String,
        val timeoutMs: Int?,
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        @Volatile var state: String = "running"
        @Volatile var exitCode: Int? = null
        @Volatile var finishedAt: Long? = null
        @Volatile var lastStdout: String = ""
        @Volatile var lastStderr: String = ""

        fun elapsedMs(): Long = (finishedAt ?: SystemClock.elapsedRealtime()) - startedAt
    }

    private val seq = AtomicInteger(0)
    private val jobs = ConcurrentHashMap<String, Job>()

    /** 启动；失败直接抛异常，由工具层转成明确错误码（不假装成功）。 */
    suspend fun start(cmd: String, timeoutMs: Int?, runner: ShellRunner, dir: File): String {
        val id = "job-r" + seq.incrementAndGet()
        val out = File(dir, "$id.out")
        val code = File(dir, "$id.code")
        val launch = buildString {
            append("nohup sh -c ")
            append(quote("$cmd ; echo \$? > ${quote(code.absolutePath)}"))
            append(" > ").append(quote(out.absolutePath)).append(" 2>&1 & echo \$!")
        }
        val result = runner.run(launch, timeoutMs = 10_000)
        if (result.timedOut || result.exitCode != 0) {
            throw IllegalStateException(
                "root 启动失败：" + result.stderr.trim().ifBlank { "exit=${result.exitCode}" }.take(200),
            )
        }
        val pid = result.stdout.lineSequence()
            .mapNotNull { it.trim().toIntOrNull() }
            .lastOrNull()
            ?: throw IllegalStateException("root 启动失败：拿不到 pid（输出：${result.stdout.trim().take(120)}）")
        jobs[id] = Job(id, cmd, pid, out.absolutePath, code.absolutePath, timeoutMs)
        return id
    }

    /** 刷新一次真实状态。pid 不存在时按退出码文件判定；两者都没有才报 unknown。 */
    suspend fun status(id: String, runner: ShellRunner): Snapshot? {
        val job = jobs[id] ?: return null
        if (job.state != "running") return snapshot(job, killed = false)
        val probe = buildString {
            append("tail -c ").append(TAIL_BYTES).append(' ').append(quote(job.outPath))
            append(" 2>/dev/null; echo; echo ").append(MARK).append(';')
            append(" cat ").append(quote(job.codePath)).append(" 2>/dev/null; echo; echo ").append(MARK).append(';')
            append(" kill -0 ").append(job.pid).append(" 2>/dev/null && echo RUNNING || echo DEAD")
        }
        val result = runner.run(probe, timeoutMs = 10_000)
        if (result.timedOut || result.exitCode != 0) {
            // 探测失败不改变状态：不知道就是不知道，别编一个 exited 出来
            return snapshot(job, killed = false)
        }
        val parts = result.stdout.split(MARK)
        job.lastStdout = parts.getOrNull(0).orEmpty().trimEnd('\n')
        val codeText = parts.getOrNull(1).orEmpty().trim().lineSequence().lastOrNull()?.trim().orEmpty()
        val alive = parts.getOrNull(2).orEmpty().contains("RUNNING")
        if (!alive) {
            job.exitCode = codeText.toIntOrNull()
            job.state = if (job.state == "running") "exited" else job.state
            job.finishedAt = SystemClock.elapsedRealtime()
        } else if (job.timeoutMs != null && job.elapsedMs() >= job.timeoutMs) {
            runner.run("kill ${job.pid} 2>/dev/null; kill -9 ${job.pid} 2>/dev/null", timeoutMs = 8_000)
            job.state = "timeout"
            job.finishedAt = SystemClock.elapsedRealtime()
        }
        return snapshot(job, killed = false)
    }

    suspend fun list(runner: ShellRunner): List<Snapshot> {
        for (id in jobs.keys) status(id, runner)
        return jobs.values.sortedBy { it.id }.map { snapshot(it, killed = false) }
    }

    suspend fun kill(id: String, runner: ShellRunner): Snapshot? {
        val job = jobs[id] ?: return null
        if (job.state != "running") return snapshot(job, killed = false)
        runner.run("kill ${job.pid} 2>/dev/null; kill -9 ${job.pid} 2>/dev/null", timeoutMs = 8_000)
        job.state = "killed"
        job.finishedAt = SystemClock.elapsedRealtime()
        return snapshot(job, killed = true)
    }

    private fun snapshot(job: Job, killed: Boolean): Snapshot = Snapshot(
        id = job.id,
        cmd = job.cmd,
        pid = job.pid,
        state = job.state,
        exitCode = job.exitCode,
        elapsedMs = job.elapsedMs(),
        stdoutTail = job.lastStdout,
        stderrTail = job.lastStderr,
        killed = killed,
    )

    private fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
}
