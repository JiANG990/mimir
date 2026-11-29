package io.github.jiang990.mimir.runtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 「上一次进程是谁杀的」的取证逻辑。
 *
 * 厂商（ColorOS / MIUI 等）杀进程不走崩溃路径：没有 tombstone、没有 ANR、onDestroy 不执行，
 * 事后只剩 [RunHistory] 里一句「上次没干净结束」。真正的原因只留在 `logcat -b events`
 * 的 `am_kill` 里，例如：
 *
 * ```
 * am_kill : [0,11141,io.github.jiang990.mimir,200,200,o-kill(2010) K|C:[6]|M:94,51 ... FastClear[2010]]
 * am_kill : [0,28019,io.github.jiang990.mimir,50,50,o-kill(40) K|null with swipe up]
 * ```
 *
 * 这里只做**解析与归类**：抓日志由调用方（[io.github.jiang990.mimir.tools.DiagnoseTool]）
 * 通过特权 shell 完成，纯函数部分不依赖 Android，便于单独核对。
 */
object ProcessDeath {

    /** `am_kill : [user, pid, pkg, adj, adj2, reason]` */
    private val KILL_RE = Regex(
        """am_kill\s*:\s*\[\s*\d+\s*,\s*(\d+)\s*,\s*([^,\]]+?)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(.*?)\s*\]\s*$""",
    )

    /** logcat -b events 的行首时间戳：`11-30 01:36:30.991` */
    private val TIME_RE = Regex("""^(\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})""")

    data class Kill(val pid: Int, val at: String, val adj: Int, val kind: String, val raw: String)

    /**
     * 归类杀进程原因。归类只做**观测**，不改变任何策略；
     * 认不出来的原样保留在 [Kill.raw] 里，不会假装知道。
     */
    fun classify(reason: String): String = when {
        reason.contains("FastClear", ignoreCase = true) -> "fast_clear"
        reason.contains("swipe", ignoreCase = true) -> "recents_swipe"
        reason.contains("highpower", ignoreCase = true) -> "high_power_policy"
        reason.contains("low memory", ignoreCase = true) ||
            reason.contains("lmk", ignoreCase = true) -> "low_memory"
        reason.contains("o-kill", ignoreCase = true) -> "oem_policy"
        reason.contains("anr", ignoreCase = true) -> "anr"
        reason.contains("crash", ignoreCase = true) -> "crash"
        reason.contains("stop", ignoreCase = true) -> "force_stop"
        else -> "unknown"
    }

    /** 从 logcat 行里挑出目标包名的 am_kill 记录，按出现顺序返回。 */
    fun parseKills(lines: List<String>, pkg: String): List<Kill> {
        val result = ArrayList<Kill>()
        for (line in lines) {
            val m = KILL_RE.find(line) ?: continue
            if (m.groupValues[2].trim() != pkg) continue
            val pid = m.groupValues[1].toIntOrNull() ?: continue
            val adj = m.groupValues[3].toIntOrNull() ?: 0
            val reason = m.groupValues[5]
            val at = TIME_RE.find(line)?.groupValues?.get(1) ?: ""
            result.add(Kill(pid, at, adj, classify(reason), reason))
        }
        return result
    }

    fun killJson(kill: Kill): JsonObject = buildJsonObject {
        put("pid", kill.pid)
        put("at", kill.at)
        put("adj", kill.adj)
        put("kind", kill.kind)
        put("reason_raw", kill.raw)
        put(
            "kind_note",
            when (kill.kind) {
                "fast_clear" -> "ColorOS 清理（FastClear），与 freezer 冻结无关"
                "recents_swipe" -> "多任务划掉卡片"
                "high_power_policy" -> "高耗电策略（highpower）"
                "low_memory" -> "系统低内存回收"
                "oem_policy" -> "厂商 o-kill 策略"
                "anr" -> "ANR 被系统杀死"
                "crash" -> "崩溃"
                "force_stop" -> "被 force-stop"
                else -> "未能识别，见 reason_raw"
            },
        )
    }

    /**
     * 组装 `diagnose.process_death`。`kills` 为 null 表示拿不到特权 shell（后端不可用），
     * 此时如实说明不可用，绝不编造「没有被杀过」。
     */
    fun report(
        currentPid: Int,
        currentUid: Int,
        uptimeMs: Long,
        kills: List<Kill>?,
        unavailableReason: String?,
        freezeEvents: List<String>,
    ): JsonObject = buildJsonObject {
        put("current_pid", currentPid)
        put("current_uid", currentUid)
        put("uptime_ms", uptimeMs)
        if (kills == null) {
            put("source", "unavailable")
            put("source_error", unavailableReason ?: "特权后端不可用")
            put("last_kill", JsonNull)
            put("recent_kills", JsonArray(emptyList()))
        } else {
            put("source", "logcat -b events")
            // 最近一次（同一 pid 可能被记录多次，取最后一条）
            val last = kills.lastOrNull()
            put("last_kill", last?.let { killJson(it) } ?: JsonNull)
            put(
                "recent_kills",
                buildJsonArray { kills.takeLast(3).forEach { add(killJson(it)) } },
            )
        }
        put(
            "freeze_events",
            buildJsonObject {
                put("count", freezeEvents.size)
                put("last", freezeEvents.lastOrNull()?.let { JsonPrimitive(it) } ?: JsonNull)
                put(
                    "note",
                    "来自本进程日志里 watchdog 自检到的「进程疑似被系统冻结」；冻结不产生 am_kill，两者要分开看",
                )
            },
        )
        put(
            "note",
            "am_kill 的 reason 是厂商自己写的文本，本工具只解析不推断；" +
                "last_kill 的 at 为设备本地时间（logcat 原样），跨天/跨年请注意",
        )
    }
}
