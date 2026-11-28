package io.github.jiang990.mimir

import android.app.Application
import com.topjohnwu.superuser.Shell
import io.github.jiang990.mimir.security.TokenStore
import io.github.jiang990.mimir.settings.SettingsStore

/**
 * 进程级单例入口：只放「全进程共享、无 Android 组件生命周期」的对象。
 * 服务与 Compose UI 同进程，因此直接通过 [instance] 取设置与令牌。
 */
class MimirApp : Application() {

    lateinit var settings: SettingsStore
        private set

    lateinit var tokenStore: TokenStore
        private set

    override fun onCreate() {
        super.onCreate()
        // 最先设置：让 JVM/NIO 在建任何 socket 之前就看到该属性（Ktor、libsu 之后才初始化）。
        // 注意：Android libcore 的 PlainSocketImpl 硬编码 AF_INET6，此属性不保证改变 socket 族，
        // 保留它是为了排除「JDK 层 IPv4 偏好」这一变量，并在 LogBus 里确认实际监听表。
        System.setProperty("java.net.preferIPv4Stack", "true")
        instance = this

        // 日志同时落盘：/sdcard/Android/data/io.github.jiang990.mimir/files/mimir.log
        // 出问题时可绕过 UI 直接读，排查不依赖用户截图。
        val logDir = getExternalFilesDir(null) ?: filesDir
        io.github.jiang990.mimir.log.LogBus.attachFileSink(java.io.File(logDir, "mimir.log"))

        settings = SettingsStore(this)
        tokenStore = TokenStore(settings.dataStore)

        // libsu：统一 root shell 的初始化方式。
        // FLAG_REDIRECT_STDERR 让 `stderr` 进入 Result.err 而不是混进 stdout；
        // 10 秒是 shell 启动/退出的超时（命令本身的超时由 ShellRunner 负责）。
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_REDIRECT_STDERR)
                .setTimeout(10)
        )
    }

    companion object {
        /** Application.onCreate 之后才可用；UI 与服务都在同一进程。 */
        lateinit var instance: MimirApp
            private set
    }
}
