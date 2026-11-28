package io.github.jiang990.mimir.state

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 服务 → UI 的共享状态（单进程，直接用顶层 StateFlow，不引入 ViewModel）。
 * 服务负责写入，Compose 只读取。
 */
object GatewayState {

    val running = MutableStateFlow(false)

    /** 「host:port」形式的监听地址；未运行为 null */
    val listenAddress = MutableStateFlow<String?>(null)

    /** Root / Shizuku / 受限 / 未探测 */
    val backendLabel = MutableStateFlow("未探测")

    val backendDetail = MutableStateFlow("")

    val sessionCount = MutableStateFlow(0)

    val callCount = MutableStateFlow(0)

    val lastError = MutableStateFlow<String?>(null)

    /** 累计接入的 TCP 连接数（含被白名单拒绝的），用来判断外部到底有没有打进来。 */
    val connectionCount = MutableStateFlow(0)

    /** 最近一次接入的来源 IP（TCP peer，非代理头）。 */
    val lastPeer = MutableStateFlow<String?>(null)

    /** HTTP 监听自检失败原因；null = 正常。监听成功但客户端连不上时在状态页显示红字。 */
    val httpSelfCheck = MutableStateFlow<String?>(null)

    /** 实际监听信息（connector + 内核监听表），用于确认到底绑成了 IPv4 还是 v4-mapped。 */
    val httpBindInfo = MutableStateFlow<String?>(null)

    fun reset() {
        running.value = false
        listenAddress.value = null
        sessionCount.value = 0
        connectionCount.value = 0
        lastPeer.value = null
        httpSelfCheck.value = null
        httpBindInfo.value = null
    }
}
