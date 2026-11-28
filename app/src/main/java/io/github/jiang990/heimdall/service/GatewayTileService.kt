package io.github.jiang990.heimdall.service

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
        // 锁屏上点击也要生效
        unlockAndRun {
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
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.state = if (GatewayState.running.value) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "守桥人"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_gateway)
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
