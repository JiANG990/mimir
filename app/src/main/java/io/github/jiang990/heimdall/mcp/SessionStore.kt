package io.github.jiang990.heimdall.mcp

import java.util.UUID

/**
 * 内存会话表（design.md §3）：`initialize` 生成 UUID，后续请求通过 `Mcp-Session-Id` 回填。
 *
 * - 30 分钟不活动自动过期；
 * - 最多保留 [maxSessions] 个，超出时淘汰最久未使用的；
 * - 重置令牌时整体清空，达到「踢掉所有会话」的效果。
 */
class SessionStore(
    private val ttlMs: Long = 30 * 60_000L,
    private val maxSessions: Int = 32,
) {

    private val sessions = LinkedHashMap<String, Long>()

    @Synchronized
    fun create(now: Long = System.currentTimeMillis()): String {
        prune(now)
        val id = UUID.randomUUID().toString()
        sessions[id] = now
        while (sessions.size > maxSessions) {
            val oldest = sessions.entries.firstOrNull() ?: break
            sessions.remove(oldest.key)
        }
        return id
    }

    /** @return true = 会话有效（同时刷新 lastSeen）；false = 缺失或已过期 */
    @Synchronized
    fun touch(id: String, now: Long = System.currentTimeMillis()): Boolean {
        val lastSeen = sessions[id] ?: return false
        if (now - lastSeen > ttlMs) {
            sessions.remove(id)
            return false
        }
        // 重新插入以维持 LRU 顺序
        sessions.remove(id)
        sessions[id] = now
        return true
    }

    @Synchronized
    fun count(): Int {
        prune(System.currentTimeMillis())
        return sessions.size
    }

    @Synchronized
    fun clear() {
        sessions.clear()
    }

    private fun prune(now: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > ttlMs) iterator.remove()
        }
    }
}
