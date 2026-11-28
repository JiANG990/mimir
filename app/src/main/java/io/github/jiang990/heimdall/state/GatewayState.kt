package io.github.jiang990.heimdall.state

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

    fun reset() {
        running.value = false
        listenAddress.value = null
        sessionCount.value = 0
    }
}
