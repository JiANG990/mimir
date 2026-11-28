package io.github.jiang990.mimir.service

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.jiang990.mimir.MainActivity
import io.github.jiang990.mimir.R
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.state.GatewayState

/**
 * 通知栏快捷设置磁贴：点一下打开 App；网关没在跑就顺手拉起来。
 *
 * 磁贴状态不另存布尔值，一律读 [GatewayState.running]（与服务、状态页同源）；
 * 网关状态变化时由 [GatewayService] 调用 [refresh] 主动刷新。
 *
 * 停止网关请用 App 内的开关：从控制中心点一下只能看到「没反应」，看不出关的是服务。
 */
class GatewayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val action = {
            if (!GatewayState.running.value) {
                LogBus.info("磁贴：启动网关并打开 App")
                // 幂等：GatewayService.ensureStarted 对重复启动有 startJob 保护
                GatewayService.start(this)
            } else {
                LogBus.info("磁贴：打开 App")
            }
            openApp()
            updateTile()
        }
        // 只有锁屏时才需要先解锁；否则直接执行，避免无谓的系统解锁弹窗
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            unlockAndRun { action() }
        } else {
            action()
        }
    }

    /** 收起通知面板并拉起主界面；Android 14 起必须用 PendingIntent 版本。 */
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.onFailure {
            LogBus.warn("磁贴打开 App 失败：${it.message ?: it.javaClass.simpleName}")
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val running = GatewayState.running.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        // 运行/停止用两张图（系统会统一着色，单色图看不出开关）
        tile.icon = Icon.createWithResource(
            this,
            if (running) R.drawable.ic_tile else R.drawable.ic_tile_off,
        )
        tile.updateTile()
    }

    companion object {
        /** 网关启停后调用，让磁贴重走 onStartListening 刷新状态。 */
        fun refresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, GatewayTileService::class.java))
            }
        }
    }
}
