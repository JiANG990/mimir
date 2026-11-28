package io.github.jiang990.mimir.tools

import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 高危操作的二次确认闸门（服务端强制）。
 *
 * 规则：需要批准的操作，第一次调用**不执行**，只返回 `approval_required` 与一枚一次性
 * 批准令牌、以及「将要执行什么」的摘要；外部 AI（调用方）审阅摘要后，带
 * `confirm: "<令牌>"` 再调用一次才真正执行。
 *
 * 令牌绑定「工具名 + 参数指纹」，5 分钟过期、用一次即失效。参数有任何改动都必须重新申请，
 * 避免拿 A 的批准去执行 B。
 */
object ApprovalGate {

    private const val TTL_MS = 5 * 60_000L
    private const val MAX_PENDING = 64

    private class Pending(val tool: String, val fingerprint: String, val action: String, val expiresAt: Long)

    private val pending = ConcurrentHashMap<String, Pending>()
    private val counter = AtomicLong(0)

    /** 参数指纹：工具名 + 去掉 confirm 后的规范化 JSON，取 sha256。 */
    fun fingerprint(tool: String, args: JsonObject): String {
        val body = args.entries
            .filter { it.key != "confirm" }
            .sortedBy { it.key }
            .joinToString("&") { "${it.key}=${it.value}" }
        val bytes = MessageDigest.getInstance("SHA-256").digest("$tool|$body".toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 发一枚令牌；同一工具+参数重复申请时复用未过期的那枚。 */
    fun issue(tool: String, fingerprint: String, action: String): String {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now > it.value.expiresAt }
        pending.entries.firstOrNull { it.value.tool == tool && it.value.fingerprint == fingerprint }
            ?.let { return it.key }
        if (pending.size >= MAX_PENDING) {
            pending.entries.minByOrNull { it.value.expiresAt }?.let { pending.remove(it.key) }
        }
        val token = "apv-" + counter.incrementAndGet() + "-" + fingerprint.take(12)
        pending[token] = Pending(tool, fingerprint, action, now + TTL_MS)
        return token
    }

    /** 通过返回 null；否则返回拒绝原因（令牌不存在/过期/参数不符）。 */
    fun consume(token: String, tool: String, fingerprint: String): String? {
        val entry = pending.remove(token) ?: return "批准令牌无效或已使用，请重新申请"
        if (System.currentTimeMillis() > entry.expiresAt) return "批准令牌已过期，请重新申请"
        if (entry.tool != tool) return "批准令牌属于工具 ${entry.tool}，不能用于 $tool"
        if (entry.fingerprint != fingerprint) return "参数与申请批准时不一致，请重新申请"
        return null
    }

    /** 自检用：当前待批准数量。 */
    fun pendingCount(): Int {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now > it.value.expiresAt }
        return pending.size
    }
}
