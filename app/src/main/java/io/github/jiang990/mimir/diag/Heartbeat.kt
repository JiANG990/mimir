package io.github.jiang990.mimir.diag

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 独立心跳 + 线程快照：**不经过 LogBus、不写外部存储**，只往应用内部存储写两个小文件。
 *
 * 目的：把「进程被系统挂起」和「网络被拦」分开。
 * LogBus 的文件写盘是队列化的，队列满会静默丢日志；所以「日志不增长」不能证明进程没在跑。
 * 这个线程每 15 秒覆盖写一次时间戳，只要时间戳在走，就说明进程仍在执行 Java 代码。
 *
 * 每 4 次心跳（60 秒）把所有线程栈写进 threads.txt，后台卡住时直接看它停在哪个函数。
 * 间隔从 2 秒放宽到 15 秒：ColorOS 的「高耗电」判据看的是应用醒着的时间占比，
 * 2 秒一次写盘本身就是 1800 次/小时的唤醒，等于自己举报自己。
 */
object Heartbeat {

    private const val INTERVAL_MS = 15_000L
    private const val SNAPSHOT_EVERY = 4 // 每 4 次心跳（60 秒）抓一次线程栈
    private const val MAX_SNAPSHOT_BYTES = 256 * 1024

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var thread: Thread? = null

    fun start(dir: File) {
        if (thread != null) return
        runCatching { dir.mkdirs() }
        val beat = File(dir, "heartbeat.txt")
        val stacks = File(dir, "threads.txt")
        thread = Thread({
            var ticks = 0
            while (true) {
                val now = System.currentTimeMillis()
                val uptime = android.os.SystemClock.elapsedRealtime()
                runCatching {
                    beat.writeText("${timeFormat.format(Date(now))} uptime=${uptime}ms tick=$ticks")
                }
                if (++ticks % SNAPSHOT_EVERY == 0) dumpThreads(stacks, now)
                runCatching { Thread.sleep(INTERVAL_MS) }
            }
        }, "mimir-heartbeat").apply {
            isDaemon = true
            start()
        }
    }

    private fun dumpThreads(out: File, now: Long) {
        runCatching {
            val text = buildString {
                append("== ${timeFormat.format(Date(now))} ==\n")
                Thread.getAllStackTraces().forEach { (t, frames) ->
                    append(t.name).append(" [").append(t.state).append("]\n")
                    frames.take(12).forEach { append("    at ").append(it).append('\n') }
                }
            }
            if (text.length <= MAX_SNAPSHOT_BYTES) out.writeText(text)
        }
    }
}
