package io.github.jiang990.mimir.tools

import android.content.Context

/**
 * 屏幕逻辑尺寸缓存。
 *
 * 参数校验（`validate`）是同步的、拿不到 shell，但越界坐标必须在**签发批准令牌之前**就被拒，
 * 所以用 Context 的 displayMetrics 在启动时填一次，validate 直接读。
 */
object ScreenMetrics {

    @Volatile
    private var width: Int = 0

    @Volatile
    private var height: Int = 0

    fun init(context: Context) {
        try {
            val dm = context.resources.displayMetrics
            width = dm.widthPixels
            height = dm.heightPixels
        } catch (t: Throwable) {
            width = 0
            height = 0
        }
    }

    /** 越界返回原因，正常返回 null；尺寸未知时不做判断（宁可漏判也不误拒）。 */
    fun check(x: Int, y: Int): String? {
        if (width <= 0 || height <= 0) return null
        if (x < 0 || y < 0 || x > width || y > height) {
            return "坐标 ($x,$y) 超出屏幕范围 ${width}x$height"
        }
        return null
    }
}
