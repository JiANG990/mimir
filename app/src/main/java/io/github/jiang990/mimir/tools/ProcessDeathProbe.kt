package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.runtime.ProcessDeath
import io.github.jiang990.mimir.shell.ShellRunner
import android.content.Context
import android.os.Process
import android.os.SystemClock
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 把 [ProcessDeath] 需要的原始材料取回来：`logcat -b events` 与自己的日志文件。
 *
 * 放在工具层是因为它需要 [ToolContext] 的特权 shell；[ProcessDeath] 本身保持纯函数，
 * 只负责解析与归类，便于脱离设备核对。
 */
object ProcessDeathProbe {

    /** 只看最近的 events 缓冲；再多也只是把启动期噪音读进来。 */
    private const val EVENT_LINES = 6000

    /** 冻结记录来自 watchdog 自己写的日志行，扫描上限与日志体量匹配。 */
    private const val LOG_SCAN_BYTES = 256 * 1024

    suspend fun collect(shell: ShellRunner, appContext: Context): JsonObject {
        val pkg = appContext.packageName
        val result = shell.run("logcat -d -b events -t $EVENT_LINES", timeoutMs = 15_000)
        val kills = if (result.exitCode == 0 && !result.timedOut) {
            ProcessDeath.parseKills(result.stdout.lineSequence().toList(), pkg)
        } else {
            null
        }
        val unavailable = when {
            kills != null -> null
            result.timedOut -> "读取 logcat -b events 超时"
            result.exitCode != 0 -> result.stderr.ifBlank { "logcat 退出码 ${result.exitCode}" }
            else -> "特权后端不可用"
        }
        return ProcessDeath.report(
            currentPid = Process.myPid(),
            currentUid = Process.myUid(),
            uptimeMs = SystemClock.elapsedRealtime(),
            kills = kills,
            unavailableReason = unavailable,
            freezeEvents = freezeEvents(appContext.filesDir),
        )
    }

    /** 只取 watchdog 自检到的冻结记录，别的日志行一概不读进内存。 */
    private fun freezeEvents(filesDir: File): List<String> {
        val log = File(filesDir, "mimir.log")
        if (!log.isFile) return emptyList()
        val start = (log.length() - LOG_SCAN_BYTES).coerceAtLeast(0L)
        return runCatching {
            log.inputStream().use { stream ->
                if (start > 0) stream.skip(start)
                stream.bufferedReader().readLines()
                    .filter { it.contains("冻结") }
                    .takeLast(50)
            }
        }.getOrDefault(emptyList())
    }
}
