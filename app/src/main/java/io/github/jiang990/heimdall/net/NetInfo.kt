package io.github.jiang990.heimdall.net

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * 局域网地址探测：只用于 UI 展示「连接信息」，不参与绑定决策。
 * 绑定仍然是 0.0.0.0（局域网）或 127.0.0.1（仅本机）。
 */
object NetInfo {

    fun localIpv4(): String? = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    } catch (t: Throwable) {
        null
    }
}
