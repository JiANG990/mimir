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
        instance = this

        // 日志写应用内部存储（filesDir）。不写 /sdcard：外部存储是 FUSE，
        // 后台访问受限且可能长时间阻塞，属于平台明确不建议的做法。
        io.github.jiang990.mimir.log.LogBus.attachFileSink(java.io.File(filesDir, "mimir.log"))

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
