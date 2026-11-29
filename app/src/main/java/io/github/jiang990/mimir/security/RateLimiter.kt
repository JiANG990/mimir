package io.github.jiang990.mimir.security

/**
 * 限速与失败冷却（design.md §4.3）。
 *
 * - 每 IP 滑动窗口 60 req/min（内存）；
 * - 连续 5 次 401 → 该 IP 冷却 10 分钟，期间直接 403；
 * - 所有方法都是同步的（@Synchronized），调用方在 Ktor 的请求协程里执行，临界区非常短。
 */
class RateLimiter(
    private val maxPerWindow: Int = 60,
    private val windowMs: Long = 60_000L,
    private val failureThreshold: Int = 5,
    private val cooldownMs: Long = 10 * 60_000L,
) {

    private val windows = HashMap<String, ArrayDeque<Long>>()
    private val failures = HashMap<String, Int>()
    private val cooldowns = HashMap<String, Long>()

    /** @return true = 放行；false = 触发限速 */
    @Synchronized
    fun tryAcquire(ip: String, now: Long = System.currentTimeMillis()): Boolean {
        prune(now)
        val hits = windows.getOrPut(ip) { ArrayDeque() }
        while (hits.isNotEmpty() && now - hits.first() >= windowMs) {
            hits.removeFirst()
        }
        if (hits.size >= maxPerWindow) return false
        hits.addLast(now)
        return true
    }

    /** 距离该 IP 限速窗口释放还有多少毫秒（0 表示当前未限速）。只读已有窗口状态，不新增状态。 */
    @Synchronized
    fun retryAfterMs(ip: String, now: Long = System.currentTimeMillis()): Long {
        val hits = windows[ip] ?: return 0L
        val oldest = hits.firstOrNull() ?: return 0L
        return (oldest + windowMs - now).coerceAtLeast(0L)
    }

    @Synchronized
    fun cooldownRemainingMs(ip: String, now: Long = System.currentTimeMillis()): Long {
        val until = cooldowns[ip] ?: return 0L
        return (until - now).coerceAtLeast(0L)
    }

    /**
     * 记录一次 401。
     * @return >0 表示本次触发了冷却（值为冷却时长毫秒），调用方应记红日志。
     */
    @Synchronized
    fun recordAuthFailure(ip: String, now: Long = System.currentTimeMillis()): Long {
        val count = (failures[ip] ?: 0) + 1
        if (count >= failureThreshold) {
            failures.remove(ip)
            // 冷却期间不再累计窗口，冷却结束后重新计数
            windows.remove(ip)
            cooldowns[ip] = now + cooldownMs
            return cooldownMs
        }
        failures[ip] = count
        return 0L
    }

    @Synchronized
    fun clearFailures(ip: String) {
        failures.remove(ip)
    }

    /** 定期清理过期状态，防止被大量随机 IP 撑爆内存。 */
    private fun prune(now: Long) {
        val cooldownIterator = cooldowns.entries.iterator()
        while (cooldownIterator.hasNext()) {
            if (cooldownIterator.next().value <= now) cooldownIterator.remove()
        }
        if (windows.size > MAX_TRACKED_IPS) {
            val iterator = windows.entries.iterator()
            while (iterator.hasNext()) {
                val hits = iterator.next().value
                if (hits.isEmpty() || now - hits.last() >= windowMs) iterator.remove()
            }
        }
    }

    private companion object {
        const val MAX_TRACKED_IPS = 512
    }
}
