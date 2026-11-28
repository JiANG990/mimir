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

    /** 累计接入的**外部** TCP 连接数（含被白名单拒绝的），用来判断外部到底有没有打进来。 */
    val connectionCount = MutableStateFlow(0)

    /**
     * 累计的**内部**探活连接数（看门狗 `probeSelf()` 与启动自检）。
     *
     * 这些连接来自回环地址、由本应用自己发起，不代表外部有客户端接入，
     * 因此不计入 [connectionCount]、也不写 [lastPeer]；单独计数便于区分
     * 「网关在 accept」和「真的有外部客户端」。
     */
    val internalConnectionCount = MutableStateFlow(0)

    /** 最近一次**外部**接入的来源 IP（TCP peer，非代理头）。 */
    val lastPeer = MutableStateFlow<String?>(null)

    /** 最近一次 accept 的单调时刻（elapsedRealtime，-1=从未）；配合 acceptThreadAlive 判断 accept 是否真在转。 */
    val lastAcceptElapsedMs = MutableStateFlow(-1L)

    /** accept 线程是否存活。端口在 listen 但线程死了，是最隐蔽的「假正常」。 */
    val acceptThreadAlive = MutableStateFlow(false)

    /** 监听启动时刻（elapsedRealtime，-1=未运行）。 */
    val listenStartedElapsedMs = MutableStateFlow(-1L)

    /** HTTP 监听自检失败原因；null = 正常。监听成功但客户端连不上时在状态页显示红字。 */
    val httpSelfCheck = MutableStateFlow<String?>(null)

    /** 实际监听信息（connector + 内核监听表），用于确认到底绑成了 IPv4 还是 v4-mapped。 */
    val httpBindInfo = MutableStateFlow<String?>(null)

    /** 进程被系统挂起（后台冻结/SIGSTOP）的次数与最近一次的静默时长。 */
    val freezeCount = MutableStateFlow(0)
    val lastFreezeGapMs = MutableStateFlow(-1L)
    val lastFreezeElapsedMs = MutableStateFlow(-1L)

    /** 被放弃的僵死 shell 线程数：超时后原命令可能仍在跑，这里只统计「已不再等它」。 */
    val shellStuckCount = MutableStateFlow(0)

    /** 当前正在执行的 shell 路数（上限 4）。 */
    val shellActiveCount = MutableStateFlow(0)
    val lastShellStuckElapsedMs = MutableStateFlow(-1L)

    fun reset() {
        running.value = false
        listenAddress.value = null
        sessionCount.value = 0
        connectionCount.value = 0
        internalConnectionCount.value = 0
        lastPeer.value = null
        lastAcceptElapsedMs.value = -1L
        acceptThreadAlive.value = false
        listenStartedElapsedMs.value = -1L
        httpSelfCheck.value = null
        httpBindInfo.value = null
        shellStuckCount.value = 0
        shellActiveCount.value = 0
        lastShellStuckElapsedMs.value = -1L
    }
}
