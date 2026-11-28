package io.github.jiang990.mimir.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.log.LogBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 开机自启（design.md §7）：只在「上次状态为运行中」时恢复，best-effort。
 * 国产 ROM 可能拦截 BOOT_COMPLETED，UI 需要提示电池白名单（M4 的引导页）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as? MimirApp ?: return@launch
                if (app.settings.snapshot().lastRunning) {
                    LogBus.info("开机/更新后自启：上次状态为运行中，尝试恢复网关")
                    GatewayService.start(context)
                }
            } catch (t: Throwable) {
                LogBus.warn("开机/更新后自启失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
