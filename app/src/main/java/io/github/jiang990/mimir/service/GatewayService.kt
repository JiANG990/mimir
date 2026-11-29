package io.github.jiang990.mimir.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.jiang990.mimir.BuildConfig
import io.github.jiang990.mimir.diag.Heartbeat
import io.github.jiang990.mimir.MainActivity
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.R
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.mcp.HttpGatewayServer
import io.github.jiang990.mimir.mcp.McpServer
import io.github.jiang990.mimir.mcp.SessionStore
import io.github.jiang990.mimir.net.NetInfo
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.security.IpWhitelist
import io.github.jiang990.mimir.settings.GatewaySettings
import io.github.jiang990.mimir.shell.ShellRunner
import io.github.jiang990.mimir.state.GatewayState
import io.github.jiang990.mimir.tools.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 前台服务（design.md §7）：持有 Ktor server、partial wakelock、后端探测与工具目录。
 *
 * - `START_STICKY`：被系统杀掉后尽量拉起；
 * - 绑定地址由设置决定：仅本机 → 127.0.0.1，局域网 → 0.0.0.0；
 * - 设置热更新：白名单立即生效，监听档位/端口变化时重启 HTTP；
 * - 令牌重置：清空所有 MCP 会话。
 */
class GatewayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = SessionStore()

    private var startJob: Job? = null
    private var httpServer: HttpGatewayServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private lateinit var app: MimirApp
    private lateinit var backendManager: BackendManager
    private lateinit var shellRunner: ShellRunner
    private lateinit var registry: ToolRegistry
    private lateinit var mcpServer: McpServer

    @Volatile
    private var settingsSnapshot = GatewaySettings()

    @Volatile
    private var currentWhitelist: IpWhitelist = IpWhitelist.empty()

    @Volatile
    private var shuttingDown = false

    @Volatile
    private var collectorsStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app = application as MimirApp
        // 诊断心跳：与网关运行状态无关，进程活着就在写，用来区分「进程被挂起」和「网络被拦」
        Heartbeat.start(filesDir)
        io.github.jiang990.mimir.runtime.RunHistory.onServiceStart(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            scope.launch { stopGatewayByUser() }
            return START_NOT_STICKY
        }
        // 必须在 5 秒内进入前台；真正的初始化放到后台协程。
        // Android 12+ 禁止后台启动前台服务：被拒时绝不能继续建监听——那会留下一个
        // 端口在 LISTEN、线程却被系统冻结的僵尸网关（客户端全部握手超时）。
        if (!startForegroundCompat(buildNotification("正在启动…"))) {
            GatewayState.lastError.value = "系统不允许后台启动前台服务，网关未启动；请打开 App 或点磁贴重试"
            LogBus.error("startForeground 被系统拒绝（后台启动限制），不建立监听")
            GatewayState.running.value = false
            stopSelf()
            return START_NOT_STICKY
        }
        ensureStarted()
        return START_STICKY
    }

    /** 用户从最近任务划掉时只记日志：保持网关运行，用户要停请用状态页开关。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        LogBus.info("最近任务被移除：网关保持后台运行（如需停止请在状态页关闭网关）")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        io.github.jiang990.mimir.runtime.RunHistory.onServiceStop(this)
        shuttingDown = true
        httpServer?.stop()
        httpServer = null
        releaseWakeLock()
        if (::backendManager.isInitialized) backendManager.shutdown()
        GatewayState.reset()
        GatewayTileService.refresh(this)
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureStarted() {
        if (startJob?.isActive == true) return
        startJob = scope.launch {
            try {
                startGateway()
            } catch (t: Throwable) {
                val message = t.message ?: t.javaClass.simpleName
                GatewayState.lastError.value = message
                LogBus.error("网关启动失败：$message")
                updateNotification("启动失败：$message")
            }
        }
    }

    private suspend fun startGateway() {
        shuttingDown = false
        settingsSnapshot = app.settings.snapshot()
        currentWhitelist = IpWhitelist.build(settingsSnapshot.subnets, settingsSnapshot.allowLoopback).whitelist
        app.settings.setLastRunning(true)

        // 先确保令牌可用，再开服务；否则首个请求必然 401
        app.tokenStore.initialize()

        // UI 与服务共用同一个探测状态（单例），这样「请求授权」按钮在服务运行时也生效
        backendManager = BackendManager.get(this)
        shellRunner = ShellRunner { backendManager.current.value }
        registry = ToolRegistry(
            appContext = this,
            backendProvider = { backendManager.current.value },
            enabledPackagesProvider = { settingsSnapshot.enabledPackages },
            shellRunner = shellRunner,
        )
        mcpServer = McpServer(registry, sessions, BuildConfig.VERSION_NAME)

        backendManager.detect(settingsSnapshot.backendMode)
        GatewayState.backendLabel.value = backendManager.label.value
        GatewayState.backendDetail.value = backendManager.message.value

        startHttpServer(settingsSnapshot)
        startCollectors()
        acquireWakeLock()
        keepAwakeWhileActive()

        GatewayState.running.value = true
        GatewayState.lastError.value = null
        GatewayTileService.refresh(this)
        updateNotification()
        LogBus.info("网关已启动：${GatewayState.listenAddress.value}，后端 ${GatewayState.backendLabel.value}")
    }

    private fun startHttpServer(settings: GatewaySettings) {
        httpServer?.stop()
        val bindHost = if (settings.bindLan) "0.0.0.0" else "127.0.0.1"
        val displayHost = if (settings.bindLan) (NetInfo.localIpv4() ?: "0.0.0.0") else "127.0.0.1"
        val server = HttpGatewayServer(
            host = bindHost,
            port = settings.port,
            tokenStore = app.tokenStore,
            whitelistProvider = { currentWhitelist },
            sessions = sessions,
            mcp = mcpServer,
        )
        // 先挂引用再启动：启动过程中若并发 stop/重启，能关到这个实例，避免 fd 变孤儿
        httpServer = server
        try {
            server.start()
        } catch (t: Throwable) {
            if (httpServer === server) httpServer = null
            throw t
        }
        GatewayState.listenAddress.value = "$displayHost:${settings.port}"
        if (settings.bindLan && currentWhitelist.isEmpty) {
            LogBus.warn("已开启局域网监听但白名单为空：除回环地址外的请求都会被 403")
        }
    }

    private fun startCollectors() {
        if (collectorsStarted) return
        collectorsStarted = true
        // 设置热更新
        scope.launch {
            app.settings.settings.collect { fresh ->
                val previous = settingsSnapshot
                settingsSnapshot = fresh
                currentWhitelist = IpWhitelist.build(fresh.subnets, fresh.allowLoopback).whitelist
                if (shuttingDown) return@collect
                // 后端模式变化：重新探测 → 重启 HTTP（工具目录由 ToolRegistry 动态读取，无需重建）
                if (previous.backendMode != fresh.backendMode) {
                    runCatching {
                        backendManager.detect(fresh.backendMode)
                        GatewayState.backendLabel.value = backendManager.label.value
                        GatewayState.backendDetail.value = backendManager.message.value
                        startHttpServer(fresh)
                        LogBus.info(
                            "后端模式切换为 ${fresh.backendMode.label}：" +
                                "当前后端 ${backendManager.label.value}（${backendManager.message.value}）"
                        )
                    }.onFailure { t ->
                        val message = t.message ?: t.javaClass.simpleName
                        GatewayState.lastError.value = "切换后端失败：$message"
                        LogBus.error("切换后端失败：$message")
                    }
                }
                if (previous.port != fresh.port) {
                    LogBus.info("端口已改为 ${fresh.port}，正在重启监听")
                }
                if (previous.bindLan != fresh.bindLan || previous.port != fresh.port) {
                    runCatching { startHttpServer(fresh) }.onFailure { t ->
                        val message = t.message ?: t.javaClass.simpleName
                        GatewayState.lastError.value = "重启监听失败：$message"
                        LogBus.error("重启监听失败：$message")
                    }
                }
                updateNotification()
            }
        }
        // 令牌重置 → 踢掉全部会话
        scope.launch {
            var lastToken: String? = null
            app.tokenStore.token.collect { current ->
                if (current != null && lastToken != null && current != lastToken) {
                    sessions.clear()
                    GatewayState.sessionCount.value = 0
                    LogBus.warn("令牌已重置，所有 MCP 会话已失效")
                }
                lastToken = current
            }
        }
        // 后端变化：UI 状态与通知跟随（tools/list 由 ToolRegistry 动态读取当前后端）
        scope.launch {
            backendManager.current.collect { backend ->
                if (backend != null) {
                    GatewayState.backendLabel.value = backendManager.label.value
                    GatewayState.backendDetail.value = backendManager.message.value
                    updateNotification()
                }
            }
        }
    }

    private suspend fun stopGatewayByUser() {
        shuttingDown = true
        // 取消进行中的启动，避免它在本函数之后又 bind 出一个孤儿监听
        startJob?.cancel()
        runCatching { app.settings.setLastRunning(false) }
        httpServer?.stop()
        httpServer = null
        releaseWakeLock()
        sessions.clear()
        if (::backendManager.isInitialized) backendManager.shutdown()
        GatewayState.reset()
        GatewayTileService.refresh(this)
        LogBus.info("网关已停止")
        stopSelf()
    }

    /**
     * 只在「最近有客户端活动」时持有 partial wakelock，并且带超时自动释放。
     *
     * 规范要求：wakelock 必须即用即放，长期持有可能被判为后台高耗电（真机被厂商
     * 限流/冻结过）。这里用 acquire(timeout) 兜底，加上 [keepAwakeWhileActive] 的
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mimir:gateway").apply {
            setReferenceCounted(false)
            runCatching { acquire(WAKE_TIMEOUT_MS) }
        }
    }

    /**
     * Wi-Fi 锁：Doze 期间即使持有 CPU 锁，Wi-Fi 也会因省电被挂起，表现为
     * 「TCP 能连上但从无响应」。锁屏后网关要保持可达，这两把锁缺一不可。
     */
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifi = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE)
            as? android.net.wifi.WifiManager ?: return
        wifiLock = wifi.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mimir:wifi")
            .apply {
                setReferenceCounted(false)
                runCatching { acquire() }
            }
    }

    /**
     * 只要网关在运行就无条件续期 CPU 锁与 Wi-Fi 锁。
     *
     * 以前按「最近有连接」决定是否续期：空闲 10 分钟后锁自动过期，锁屏随即被
     * 系统/厂商冻结，客户端表现是「TCP 连上但 6 秒无响应」（code=000）。
     * 对一个需要长期在线的服务，空闲恰恰是最需要保持唤醒的时候，所以取消活动门控。
     */
    private fun keepAwakeWhileActive() {
        acquireWifiLock()
        scope.launch {
            while (!shuttingDown) {
                delay(4 * 60_000L)
                acquireWakeLock()
                acquireWifiLock()
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
        wakeLock = null
        wifiLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** @return 是否真的进入前台；后台启动限制下会返回 false，调用方必须放弃启动。 */
    private fun startForegroundCompat(notification: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (t: Throwable) {
        LogBus.error("startForeground 失败：${t.javaClass.simpleName}（${t.message ?: "无信息"}）")
        false
    }

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(text: String? = null) {
        val body = text ?: buildString {
            append(GatewayState.listenAddress.value ?: "未监听")
            append(" · 后端 ")
            append(GatewayState.backendLabel.value)
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(body))
        }
    }

    companion object {
        const val ACTION_START = "io.github.jiang990.mimir.action.START"
        const val ACTION_STOP = "io.github.jiang990.mimir.action.STOP"

        private const val CHANNEL_ID = "gateway"
        private const val NOTIFICATION_ID = 8848

        /** wakelock 单次持有上限，到期自动释放（规范要求不能无限期持有）。 */
        private const val WAKE_TIMEOUT_MS = 10 * 60_000L


        fun start(context: Context) {
            val intent = Intent(context, GatewayService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, GatewayService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                // 后台限制导致无法启动服务时，直接 stopService 兜底（不会写 lastRunning）
                context.stopService(Intent(context, GatewayService::class.java))
            }
        }
    }
}
