package io.github.jiang990.mimir.runtime

/**
 * 进程内记录 watchdog 自检到的「被系统冻结」区间。
 *
 * 背景：前台进程可能被厂商省电策略挂起（SIGSTOP / app_hans_limit_ 之类），
 * 这段时间本服务既不能 accept 也不能写日志，但内核仍在采集日志。只靠日志时间戳
 * 看不出「中间缺了一段」，所以 watchdog 每次检出冻结恢复时记录一个区间，
 * `logcat` / `wait` 据此告诉调用方「这份日志有没有洞」。
 *
 * 只保留最近 [MAX_GAPS] 条，环形覆盖；全部读写都在对象锁内完成。
 * 记录只存在于当前进程内，进程重启即清空——不伪造跨进程的 gap。
 */
object FreezeGaps {

    /** 一次冻结区间：起止 epoch 毫秒与时长。 */
    data class Gap(val from: Long, val to: Long, val gapMs: Long)

    private const val MAX_GAPS = 50

    private val gaps = ArrayDeque<Gap>(MAX_GAPS)

    /**
     * 记录一次冻结。[now] 是检出冻结的时刻（epoch 毫秒），
     * 区间从 `now - gapMs` 推到 `now`；非正时长直接忽略。
     */
    @Synchronized
    fun record(gapMs: Long, now: Long = System.currentTimeMillis()) {
        if (gapMs <= 0L) return
        gaps.addLast(
            Gap(
                from = (now - gapMs).coerceAtLeast(0L),
                to = now,
                gapMs = gapMs,
            ),
        )
        while (gaps.size > MAX_GAPS) gaps.removeFirst()
    }

    /** 与时间窗口 `[from, to]` 有重叠的区间，按时间先后返回；拿不到就是空列表。 */
    @Synchronized
    fun overlapping(from: Long, to: Long): List<Gap> {
        if (to < from) return emptyList()
        return gaps.filter { it.to >= from && it.from <= to }
    }

    @Synchronized
    fun clear() {
        gaps.clear()
    }
}
