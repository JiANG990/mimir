package io.github.jiang990.mimir

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.lifecycle.lifecycleScope
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.service.GatewayService
import io.github.jiang990.mimir.state.GatewayState
import io.github.jiang990.mimir.ui.GatewayApp
import kotlinx.coroutines.launch

/**
 * 单 Activity（design.md §7）：Compose 三页（状态 / 令牌 / 日志）。
 * 与 [io.github.jiang990.mimir.service.GatewayService] 同进程，通过 GatewayState 共享状态。
 */
class MainActivity : ComponentActivity() {

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            LogBus.warn("未授予通知权限：前台服务通知可能不显示")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        restoreGatewayIfNeeded()
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                GatewayApp()
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * 进程因安装更新/被系统回收重启后，若上次是「运行中」就把网关拉回来。
     * 否则重装或重启后开关必然停在「已停止」，只能靠用户手动点一次。
     */
    private fun restoreGatewayIfNeeded() {
        lifecycleScope.launch {
            val app = application as? MimirApp ?: return@launch
            if (GatewayState.running.value) return@launch
            val lastRunning = runCatching { app.settings.snapshot().lastRunning }.getOrDefault(false)
            if (!lastRunning) return@launch
            LogBus.info("上次状态为运行中，自动恢复网关")
            GatewayService.start(this@MainActivity)
        }
    }
}
