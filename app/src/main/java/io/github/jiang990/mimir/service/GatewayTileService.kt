package io.github.jiang990.mimir.service

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.jiang990.mimir.R
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.state.GatewayState

/**
 * 通知栏快捷设置磁贴：一键开关网关。
 *
 * 磁贴状态不另存布尔值，一律读 [GatewayState.running]（与服务、状态页同源）；
 * 网关状态变化时由 [GatewayService] 调用 [refresh] 主动刷新。
 *
 * 点击时先乐观置位再真正启停：服务启动是异步的（startForeground + 建监听），
 * 而 SystemUI 在 onClick 返回后才有一帧能重绘。之前读 GatewayState 就画，
 * 那一刻还是旧值，图标不会变，必须重新下拉控制中心才看到新状态。
 */
class GatewayTileService : TileService() {

    /** 用户刚点了之后的目标状态；null 表示没有待确认的点击。 */
    @Volatile
    private var pendingRunning: Boolean? = null

    override fun onStartListening() {
        super.onStartListening()
        pendingRunning = null
        paint(GatewayState.running.value)
    }

    override fun onClick() {
        super.onClick()
        val target = !GatewayState.running.value
        pendingRunning = target
        // 先画：不管服务多久起来，用户点下去立刻看到状态变化
        paint(target)

        val action = {
            if (target) {
                LogBus.info("磁贴：启动网关")
                // 幂等：GatewayService.ensureStarted 对重复启动有 startJob 保护
                GatewayService.start(this)
            } else {
                LogBus.info("磁贴：停止网关")
                GatewayService.stop(this)
            }
        }
        // 只有锁屏时才需要先解锁；否则直接执行，避免无谓的系统解锁弹窗
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            unlockAndRun { runCatching(action) }
        } else {
            runCatching(action)
        }
    }

    private fun paint(running: Boolean) {
        val tile = qsTile ?: return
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
