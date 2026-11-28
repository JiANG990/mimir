package io.github.jiang990.heimdall.log

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class LogLevel { INFO, WARN, ERROR }

/**
 * 一条审计/运行日志。工具调用日志必须经过 [io.github.jiang990.heimdall.security.Redactor] 脱敏。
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
 * 内存日志环形缓冲：最近 200 条，同时写一份到 logcat（tag=heimdall）。
 * UI 日志页直接订阅 [entries]。
 */
object LogBus {

    private const val MAX_ENTRIES = 200
    private const val TAG = "heimdall"

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries

    fun add(entry: LogEntry) {
        when (entry.level) {
            LogLevel.INFO -> Log.i(TAG, render(entry))
            LogLevel.WARN -> Log.w(TAG, render(entry))
            LogLevel.ERROR -> Log.e(TAG, render(entry))
        }
        _entries.update { current -> (listOf(entry) + current).take(MAX_ENTRIES) }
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
