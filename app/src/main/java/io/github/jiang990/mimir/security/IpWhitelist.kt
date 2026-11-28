package io.github.jiang990.mimir.security

import java.net.InetAddress

/**
 * 网段白名单（design.md §4.1）。
 *
 * 硬性规则：
 * - 只接受 CIDR；裸 IP 自动补 /32（IPv4）或 /128（IPv6）；
 * - 拒绝 /0（等于放行整个互联网）；
 * - 归一化网络地址、去重、最多 [MAX_RULES] 条；
 * - 匹配只使用 TCP peer address，**本类不接触任何 HTTP 头**（尤其 X-Forwarded-For）。
 * - 回环地址按设置免检；
 * - **本机自身网卡地址**（热点网关、WLAN 地址等）视为本地连接，同样免检：
 *   它们不写进白名单（路由器 DHCP 会变），而是每次判断时从网卡实时取。
 */
class IpWhitelist private constructor(
    private val rules: List<Rule>,
    private val allowLoopback: Boolean,
) {

    private data class Rule(val network: ByteArray, val prefix: Int) {
        fun matches(address: ByteArray): Boolean {
            if (address.size != network.size) return false
            val wholeBytes = prefix / 8
            for (i in 0 until wholeBytes) {
                if (network[i] != address[i]) return false
            }
            val remainder = prefix % 8
            if (remainder == 0) return true
            val mask = (0xFF shl (8 - remainder)) and 0xFF
            return (network[wholeBytes].toInt() and mask) == (address[wholeBytes].toInt() and mask)
        }
    }

    val size: Int get() = rules.size

    val isEmpty: Boolean get() = rules.isEmpty()

    /**
     * @param rawIp TCP peer address（不要传 X-Forwarded-For）
     */
    fun allows(rawIp: String): Boolean {
        val address = parseAddress(rawIp) ?: return false
        if (allowLoopback && (isLoopback(address) || isSelfAddress(address))) return true
        return rules.any { it.matches(address) }
    }

    /** 本机自身地址（含热点 172.19.0.1 这类网关地址）。 */
    private fun isSelfAddress(address: InetAddress): Boolean = runCatching {
        java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
            .flatMap { java.util.Collections.list(it.inetAddresses) }
            .any { it.hostAddress == address.hostAddress }
    }.getOrDefault(false)

    data class BuildResult(
        val whitelist: IpWhitelist,
        val accepted: List<String>,
        val errors: List<String>,
    )

    companion object {
        const val MAX_RULES = 16

        private val IPV6_CHARS = Regex("^[0-9a-fA-F:.]+$")

        fun empty(allowLoopback: Boolean = true): IpWhitelist =
            IpWhitelist(emptyList(), allowLoopback)

        /**
         * 解析并归一化用户输入。非法条目不会中断整体解析，而是收集到 [BuildResult.errors]，
         * UI 可以原样展示给用户。
         */
        fun build(rawSubnets: List<String>, allowLoopback: Boolean): BuildResult {
            val rules = mutableListOf<Rule>()
            val accepted = mutableListOf<String>()
            val errors = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            var truncated = false

            for (item in rawSubnets) {
                val text = item.trim()
                if (text.isEmpty()) continue
                val parsed = parseCidr(text)
                if (parsed == null) {
                    errors += "不是合法 CIDR（或前缀为 /0）：$text"
                    continue
                }
                val (normalized, rule) = parsed
                if (!seen.add(normalized)) continue
                if (accepted.size >= MAX_RULES) {
                    truncated = true
                    continue
                }
                accepted += normalized
                rules += rule
            }
            if (truncated) errors += "超过上限 $MAX_RULES 条，已截断"
            return BuildResult(IpWhitelist(rules, allowLoopback), accepted, errors)
        }

        private fun parseCidr(input: String): Pair<String, Rule>? {
            val slash = input.indexOf('/')
            val hostText = if (slash >= 0) input.substring(0, slash) else input
            val prefixText = if (slash >= 0) input.substring(slash + 1) else null
            if (hostText.isBlank()) return null

            val isIpv6 = hostText.contains(':')
            val maxPrefix = if (isIpv6) 128 else 32
            val prefix = if (prefixText != null) {
                if (prefixText.isBlank()) return null
                prefixText.toIntOrNull() ?: return null
            } else {
                maxPrefix
            }
            // 拒绝 /0：白名单必须至少 /1
            if (prefix < 1 || prefix > maxPrefix) return null

            val address = if (isIpv6) parseIpv6(hostText) else parseIpv4(hostText)
            if (address == null || address.address.size * 8 != maxPrefix) return null

            val network = address.address.copyOf()
            applyMask(network, prefix)
            val normalizedHost = InetAddress.getByAddress(network).hostAddress ?: return null
            return "$normalizedHost/$prefix" to Rule(network, prefix)
        }

        private fun applyMask(bytes: ByteArray, prefix: Int) {
            val wholeBytes = prefix / 8
            val remainder = prefix % 8
            if (remainder != 0 && wholeBytes < bytes.size) {
                val mask = (0xFF shl (8 - remainder)) and 0xFF
                bytes[wholeBytes] = (bytes[wholeBytes].toInt() and mask).toByte()
            }
            val firstZero = if (remainder == 0) wholeBytes else wholeBytes + 1
            for (i in firstZero until bytes.size) bytes[i] = 0
        }

        private fun parseAddress(raw: String): ByteArray? {
            val text = raw.trim().removeSurrounding("[", "]").substringBefore('%')
            if (text.isEmpty()) return null
            return if (text.contains(':')) parseIpv6(text)?.address else parseIpv4(text)?.address
        }

        private fun isLoopback(address: ByteArray): Boolean = when (address.size) {
            4 -> address[0] == 127.toByte()
            16 -> address.take(15).all { it == 0.toByte() } && address[15] == 1.toByte()
            else -> false
        }

        /** 手工解析 IPv4，避免把非法输入当域名去做 DNS 解析。 */
        private fun parseIpv4(text: String): InetAddress? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3) return null
                if (part.any { !it.isDigit() }) return null
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                bytes[i] = value.toByte()
            }
            return InetAddress.getByAddress(bytes)
        }

        /** IPv6 文本一定按字面量解析（Java 不会对含 ':' 的文本做 DNS）。 */
        private fun parseIpv6(text: String): InetAddress? {
            if (!text.contains(':')) return null
            if (!IPV6_CHARS.matches(text)) return null
            if (text.contains(":::")) return null
            if (text.count { it == ':' } < 2) return null
            val groups = text.split("::").flatMap { section -> section.split(':') }.filter { it.isNotEmpty() }
            if (groups.size > 8) return null
            if (groups.any { it.length > 4 }) return null
            return try {
                InetAddress.getByName(text)
            } catch (e: Exception) {
                null
            }
        }
    }
}
