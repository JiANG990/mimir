package io.github.jiang990.mimir.tools

import android.os.SystemClock
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * `job`（dev / sensitive）——异步长命令，绕开同步接口的 30s 上限（design.md §0.1）。
 *
 * 用 [ProcessBuilder] 直接起 `sh -c`，进程内持有句柄，`status` 随时取尾部输出。
 * 注意：ProcessBuilder 起的是**应用自身身份**；即便特权后端是 Root，
 * 这里的命令也**不是** root 执行，返回里用 `identity:"app"` 如实标注。
 */
object JobTool : MimirTool {

    override val name: String = "job"
    override val description: String =
        "异步执行长命令：start 返回 job_id，status 轮询尾部输出，list 列出全部，kill 强杀；以应用身份运行（非 root）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.JOB)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("start", "status", "list", "kill").forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                })
                put("description", "start=起一个命令 / status=查一个 job / list=列出全部 / kill=强杀")
            }
            putJsonObject("cmd") {
                put("type", "string")
                put("description", "start 必填：交给 `sh -c` 的命令串")
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "start 可选：超过该时长自动强杀，默认不限")
                put("minimum", 100)
            }
            putJsonObject("job_id") {
                put("type", "string")
                put("description", "status / kill 必填：start 返回的 job_id")
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（start|status|list|kill）")
        return when (op) {
            "start" -> start(ctx, args)
            "status" -> status(args)
            "list" -> list()
            "kill" -> kill(args)
            else -> ToolResult.error("不支持的 op：$op（可选 start|status|list|kill）")
        }
    }

    private suspend fun start(ctx: ToolContext, args: JsonObject): ToolResult {
        val cmd = args.stringOrNull("cmd")
        if (cmd.isNullOrBlank()) return ToolResult.error("start 需要参数 cmd")
        val timeoutMs = args.intOrNull("timeout_ms")?.takeIf { it > 0 }?.toLong()

        val job = JobStore.create(cmd)
        val process = try {
            withContext(Dispatchers.IO) {
                ProcessBuilder("sh", "-c", cmd)
                    .redirectErrorStream(false)
                    .start()
            }
        } catch (t: Throwable) {
            JobStore.remove(job.id)
            return ToolResult.error("启动失败：${t.message ?: t.javaClass.simpleName}")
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
                    Thread.sleep(timeoutMs)
                } catch (ignored: InterruptedException) {
                    return@Thread
                }
                if (job.state == "running") {
                    job.state = "timeout"
                    process.destroyForcibly()
                }
            }.apply { isDaemon = true; name = "mimir-job-timeout-${job.id}" }.start()
        }

        return ToolResult.ok(
            buildJsonObject {
                put("job_id", job.id)
                put("state", job.state)
                put("cmd", cmd)
                put("identity", "app")
                put("backend", ctx.backend.level.label)
                put("note", "ProcessBuilder 以应用自身身份执行，不是 ${ctx.backend.level.label} 身份；需特权请用 shell 工具")
            }.toString(),
        )
    }

    private fun status(args: JsonObject): ToolResult {
        val id = args.stringOrNull("job_id")?.trim()
        if (id.isNullOrBlank()) return ToolResult.error("status 需要参数 job_id")
        val job = JobStore.get(id) ?: return ToolResult.error("找不到 job：$id")
        return ToolResult.ok(
            buildJsonObject {
                put("job_id", job.id)
                put("state", job.state)
                val code = job.exitCode
                if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                put("elapsed_ms", job.elapsedMs())
                put("stdout_tail", job.stdout.text())
                put("stderr_tail", job.stderr.text())
                put("cmd", job.cmd)
            }.toString(),
        )
    }

    private fun list(): ToolResult = ToolResult.ok(
        buildJsonObject {
            put("jobs", buildJsonArray {
                JobStore.all().forEach { job ->
                    add(buildJsonObject {
                        put("job_id", job.id)
                        put("state", job.state)
                        val code = job.exitCode
                        if (code == null) put("exit_code", JsonNull) else put("exit_code", code)
                        put("elapsed_ms", job.elapsedMs())
                        put("cmd", job.cmd)
                    })
                }
            })
        }.toString(),
    )

    private fun kill(args: JsonObject): ToolResult {
        val id = args.stringOrNull("job_id")?.trim()
        if (id.isNullOrBlank()) return ToolResult.error("kill 需要参数 job_id")
        val job = JobStore.get(id) ?: return ToolResult.error("找不到 job：$id")
        if (job.state != "running") {
            return ToolResult.ok(
                buildJsonObject {
                    put("job_id", job.id)
                    put("state", job.state)
                    put("note", "job 已结束，未执行 kill")
                }.toString(),
            )
        }
        job.state = "killed"
        job.process?.destroyForcibly()
        return ToolResult.ok(
            buildJsonObject {
                put("job_id", job.id)
                put("state", job.state)
                put("killed", true)
            }.toString(),
        )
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
    }

    /** 进程内单例注册表：job 生命周期 = 进程生命周期。 */
    private object JobStore {
        private val seq = AtomicInteger(0)
        private val jobs = ConcurrentHashMap<String, Job>()

        fun create(cmd: String): Job {
            val id = "job-" + seq.incrementAndGet()
            val job = Job(id, cmd)
            jobs[id] = job
            return job
        }

        fun get(id: String): Job? = jobs[id]

        fun remove(id: String) {
            jobs.remove(id)
        }

        fun all(): List<Job> = jobs.values.sortedBy { it.id }
    }

    private const val TAIL_CHARS = 64 * 1024
}
