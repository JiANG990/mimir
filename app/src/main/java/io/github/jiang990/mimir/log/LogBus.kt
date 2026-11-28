package io.github.jiang990.mimir.log

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class LogLevel { INFO, WARN, ERROR }

/**
 * 一条审计/运行日志。工具调用日志必须经过 [io.github.jiang990.mimir.security.Redactor] 脱敏。
 *
 * @param summary 已经脱敏并截断的摘要（参数 + 结果要点），不再保存原始请求
 */
data class LogEntry(
    val time: Long = System.currentTimeMillis(),
    val level: LogLevel = LogLevel.INFO,
    val sourceIp: String? = null,
    val tool: String? = null,
    val backend: String? = null,
    val elapsedMs: Long? = null,
    val summary: String,
    val isError: Boolean = false,
)

/**
 * 内存日志环形缓冲：最近 200 条，同时写一份到 logcat（tag=mimir）。
 * UI 日志页直接订阅 [entries]。
 */
object LogBus {

    private const val MAX_ENTRIES = 200
    private const val TAG = "mimir"

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries

    /** 落盘文件：进程内日志同时写一份，出问题时不依赖 UI、可直接用 root 读。 */
    @Volatile
    private var logFile: java.io.File? = null

    private val timeFormat = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    /** 单线程写盘队列；满了就丢日志，绝不反向阻塞调用方线程。 */
    private val fileWriter = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(2_000),
        { r -> Thread(r, "mimir-log-writer").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
    )

    fun attachFileSink(file: java.io.File) {
        runCatching {
            file.parentFile?.mkdirs()
            if (file.length() > 512 * 1024) file.delete()
        }
        logFile = file
    }

    fun add(entry: LogEntry) {
        when (entry.level) {
            LogLevel.INFO -> Log.i(TAG, render(entry))
            LogLevel.WARN -> Log.w(TAG, render(entry))
            LogLevel.ERROR -> Log.e(TAG, render(entry))
        }
        _entries.update { current -> (listOf(entry) + current).take(MAX_ENTRIES) }
        // 落盘必须异步：日志文件在 /sdcard（FUSE）上，App 进后台后写操作可能长时间阻塞。
        // 以前是同步 appendText，一旦卡住就同时拖死 accept 循环和看门狗（真机复现过：
        // 端口在听、没有任何 accept、日志也不再增长）。
        val file = logFile ?: return
        val line = "${timeFormat.format(java.util.Date(entry.time))} ${entry.level} ${render(entry)}\n"
        runCatching { fileWriter.execute { runCatching { file.appendText(line) } } }
    }

    fun info(summary: String, sourceIp: String? = null, tool: String? = null, backend: String? = null) {
        add(LogEntry(level = LogLevel.INFO, summary = summary, sourceIp = sourceIp, tool = tool, backend = backend))
    }

    fun warn(summary: String, sourceIp: String? = null, tool: String? = null) {
        add(LogEntry(level = LogLevel.WARN, summary = summary, sourceIp = sourceIp, tool = tool, isError = true))
    }

    fun error(summary: String, sourceIp: String? = null, tool: String? = null) {
        add(LogEntry(level = LogLevel.ERROR, summary = summary, sourceIp = sourceIp, tool = tool, isError = true))
    }

    fun clear() {
        _entries.value = emptyList()
    }

    private fun render(entry: LogEntry): String = buildString {
        entry.sourceIp?.let { append("[").append(it).append("] ") }
        entry.tool?.let { append(it).append(" ") }
        entry.elapsedMs?.let { append(it).append("ms ") }
        append(entry.summary)
    }
}
