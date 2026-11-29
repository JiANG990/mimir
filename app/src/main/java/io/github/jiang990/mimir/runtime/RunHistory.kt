package io.github.jiang990.mimir.runtime

import android.content.Context
import android.os.SystemClock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 记录网关服务每次运行的起止时间。
 *
 * 目的很具体：被厂商电量策略杀掉时，onDestroy 不会执行，事后只能看到「进程没了」。
 * 把「上次运行正常结束过吗」留下来，[io.github.jiang990.mimir.tools.DiagnoseTool]
 * 才能区分「进程被杀」和「网关线程卡住」——这两者的排查方向完全不同。
 */
object RunHistory {

    private const val PREFS = "mimir_run_history"
    private const val KEY_PREV_START = "prev_start"
    private const val KEY_PREV_STOP = "prev_stop"
    private const val KEY_START = "start"
    private const val KEY_STOP = "stop"

    fun onServiceStart(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val start = p.getLong(KEY_START, 0L)
        val stop = p.getLong(KEY_STOP, 0L)
        p.edit()
            // 上一次的 start/stop 整体后移一位；本次开始时间覆盖当前
            .putLong(KEY_PREV_START, start)
            .putLong(KEY_PREV_STOP, stop)
            .putLong(KEY_START, now)
            .putLong(KEY_STOP, 0L)
            .apply()
    }

    fun onServiceStop(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong(KEY_STOP, System.currentTimeMillis()).apply()
    }

    fun summary(context: Context): JsonObject {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prevStart = p.getLong(KEY_PREV_START, 0L)
        val prevStop = p.getLong(KEY_PREV_STOP, 0L)
        val start = p.getLong(KEY_START, 0L)
        val stop = p.getLong(KEY_STOP, 0L)
        return buildJsonObject {
            put("current_run_started_at", start.takeIf { it > 0 }?.let { JsonPrimitive(it) } ?: JsonNull)
            put("previous_run_started_at", prevStart.takeIf { it > 0 }?.let { JsonPrimitive(it) } ?: JsonNull)
            put("previous_run_stopped_at", prevStop.takeIf { it > 0 }?.let { JsonPrimitive(it) } ?: JsonNull)
            // prevStop < prevStart 说明上一轮没走过 onDestroy：被杀/崩溃，而不是用户停止
            put(
                "previous_run_ended_cleanly",
                if (prevStart == 0L) JsonNull else JsonPrimitive(prevStop >= prevStart),
            )
            put("elapsed_realtime_ms", SystemClock.elapsedRealtime())
            put(
                "note",
                "previous_run_ended_cleanly=false 表示上次进程是被系统或崩溃终止的（onDestroy 未执行）；" +
                    "ColorOS 高耗电策略的杀进程不会留下 crash/tombstone，只能从这里看出来",
            )
        }
    }
}
