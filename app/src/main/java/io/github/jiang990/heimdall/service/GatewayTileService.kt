package io.github.jiang990.heimdall.service

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.jiang990.heimdall.R
import io.github.jiang990.heimdall.log.LogBus
import io.github.jiang990.heimdall.state.GatewayState

/**
 * 通知栏快捷设置磁贴：一键开关网关。
 *
 * 磁贴状态不另存布尔值，一律读 [GatewayState.running]（与服务、状态页同源）；
 * 网关状态变化时由 [GatewayService] 调用 [refresh] 主动刷新。
 */
class GatewayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val action = {
            val running = GatewayState.running.value
            if (running) {
                LogBus.info("磁贴：停止网关")
                GatewayService.stop(this)
            } else {
                LogBus.info("磁贴：启动网关")
                // 幂等：GatewayService.ensureStarted 对重复启动有 startJob 保护
                GatewayService.start(this)
            }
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
