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

    /** 已用掉的令牌，保留 5 分钟，用来区分「用过了」和「根本不存在」。 */
    private class Used(val tool: String, val usedAt: Long)

    private val pending = ConcurrentHashMap<String, Pending>()
    private val used = ConcurrentHashMap<String, Used>()
    private val counter = AtomicLong(0)

    /** 参数指纹：工具名 + 去掉 confirm 后的规范化 JSON，取 sha256。 */
    fun fingerprint(tool: String, args: JsonObject, artifactDigest: String = ""): String {
        val body = args.entries
            .filter { it.key != "confirm" }
            .sortedBy { it.key }
            .joinToString("&") { "${it.key}=${it.value}" }
        // artifactDigest 是被操作对象的身份（见 update/UpdateArtifact）：为空时行为与以前一致，
        // 非空时「同一个包」才复用同一枚令牌，包被换掉旧令牌自动失效。
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("$tool|$body|$artifactDigest".toByteArray())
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

    /**
     * 通过返回 null；否则返回**具体**拒绝原因。
     *
     * 以前的「无效或已使用」把三种情况混成一句，调用方无法判断是重放了令牌、
     * 还是网关重启导致令牌丢失，日志里只能看到同一句话。现在分开报。
     */
    fun consume(token: String, tool: String, fingerprint: String): String? {
        val now = System.currentTimeMillis()
        used.entries.removeIf { now - it.value.usedAt > TTL_MS }
        val entry = pending.remove(token)
        if (entry == null) {
            val prior = used[token]
            return if (prior != null) {
                "批准令牌已在 ${(now - prior.usedAt) / 1000}s 前用于执行 ${prior.tool}，一次性令牌不能复用；请重新调用获取新令牌"
            } else {
                "批准令牌不存在：可能已过期、网关重启过，或从未签发；请重新调用获取新令牌"
            }
        }
        if (now > entry.expiresAt) return "批准令牌已过期（有效期 ${TTL_MS / 1000}s），请重新调用获取新令牌"
        if (entry.tool != tool) return "批准令牌属于工具 ${entry.tool}，不能用于 $tool"
        if (entry.fingerprint != fingerprint) return "参数与申请批准时不一致（令牌绑定工具名+参数指纹），请重新调用获取新令牌"
        used[token] = Used(tool, now)
        return null
    }

    /** 自检用：当前待批准数量。 */
    fun pendingCount(): Int {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now > it.value.expiresAt }
        return pending.size
    }
}
