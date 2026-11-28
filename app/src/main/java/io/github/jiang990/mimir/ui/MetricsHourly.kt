package io.github.jiang990.mimir.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 状态页指标的小时聚合 + 持久化 + 仪表卡片曲线。
 *
 * 每个自然小时一个桶（`now / 3_600_000`），桶值取该小时内的最大值；
 * 横轴固定 24 个槽，没有数据的槽画 0，保证等距。数据写
 * `filesDir/metrics-hourly.json`，先写 `.tmp` 再 rename，节流为「桶变化时写一次」。
 */

/** 一小时毫秒数。 */
internal const val HOUR_MS = 3_600_000L

/** 曲线上保留多少个自然小时（24 槽，最后一槽是当前小时）。 */
internal const val HOUR_SLOTS = 24

/** 采样间隔：每分钟刷新一次当前小时桶就够了。 */
private const val SAMPLE_INTERVAL_MS = 60_000L

/** 持久化文件名（位于 filesDir 下）。 */
private const val STORE_FILE = "metrics-hourly.json"

/** 曲线高度（紧凑，约占卡片高度的 40%）。 */
private val CHART_HEIGHT = 90.dp

/**
 * 24 个自然小时的指标快照，列表按时间从旧到新，最后一槽是当前小时。
 *
 * `session` / `call` 是该小时内的最大值；`conn` 是「本小时新增连接数」，
 * `connBase` 是本小时开始时的累计连接数，用来算差分。
 */
internal data class HourlyMetrics(
    val hour: Long,
    val session: List<Int>,
    val call: List<Int>,
    val conn: List<Int>,
    val connBase: Int,
) {
    companion object {
        fun empty(hour: Long, connBase: Int = 0): HourlyMetrics = HourlyMetrics(
            hour = hour,
            session = List(HOUR_SLOTS) { 0 },
            call = List(HOUR_SLOTS) { 0 },
            conn = List(HOUR_SLOTS) { 0 },
            connBase = connBase,
        )
    }
}

/** 把 time 之前 shift 个槽丢掉、前面补 0，保持 24 槽。 */
private fun shiftLeft(values: List<Int>, shift: Int): List<Int> = List(HOUR_SLOTS) { index ->
    val source = index + shift
    if (source < HOUR_SLOTS && source < values.size) values[source] else 0
}

/**
 * 用一次实时采样更新当前小时桶：
 * - 同一小时：槽 23 取 max（会话/调用），连接数槽取「当前累计 - 本小时基准」；
 * - 跨小时：整体左移 gap 个槽，新槽写当前值，连接数基准重置为当前累计；
 * - 时钟回拨或跨度过大：直接重开 24 槽，不拼接错乱数据。
 */
internal fun HourlyMetrics.sample(
    nowMs: Long,
    sessionNow: Int,
    callNow: Int,
    connNow: Int,
): HourlyMetrics {
    val currentHour = nowMs / HOUR_MS
    val lastIndex = HOUR_SLOTS - 1
    if (currentHour == hour) {
        val connDelta = connNow - connBase
        return if (connDelta < 0) {
            // 进程重启后累计计数归零：保留已记录的桶值，只重置基准，避免曲线插水。
            copy(
                connBase = connNow,
                session = session.toMutableList().also { it[lastIndex] = maxOf(it[lastIndex], sessionNow) },
                call = call.toMutableList().also { it[lastIndex] = maxOf(it[lastIndex], callNow) },
            )
        } else {
            copy(
                session = session.toMutableList().also { it[lastIndex] = maxOf(it[lastIndex], sessionNow) },
                call = call.toMutableList().also { it[lastIndex] = maxOf(it[lastIndex], callNow) },
                conn = conn.toMutableList().also { it[lastIndex] = connDelta },
            )
        }
    }

    val shift = (currentHour - hour).toInt()
    val rolledSession = if (shift in 1 until HOUR_SLOTS) shiftLeft(session, shift) else List(HOUR_SLOTS) { 0 }
    val rolledCall = if (shift in 1 until HOUR_SLOTS) shiftLeft(call, shift) else List(HOUR_SLOTS) { 0 }
    val rolledConn = if (shift in 1 until HOUR_SLOTS) shiftLeft(conn, shift) else List(HOUR_SLOTS) { 0 }
    return HourlyMetrics(
        hour = currentHour,
        session = rolledSession.toMutableList().also { it[lastIndex] = sessionNow },
        call = rolledCall.toMutableList().also { it[lastIndex] = callNow },
        conn = rolledConn.toMutableList().also { it[lastIndex] = 0 },
        connBase = connNow,
    )
}

/** 从磁盘读回后对齐到当前小时：同一小时原样用，跨小时左移补 0，过期则清空。 */
private fun HourlyMetrics.alignToCurrentHour(currentHour: Long): HourlyMetrics {
    if (hour == currentHour) return this
    val shift = (currentHour - hour).toInt()
    if (shift !in 1 until HOUR_SLOTS) return HourlyMetrics.empty(currentHour)
    return HourlyMetrics(
        hour = currentHour,
        session = shiftLeft(session, shift),
        call = shiftLeft(call, shift),
        conn = shiftLeft(conn, shift),
        // 进程重启后累计连接计数会归零，基准交给首次采样重新确定。
        connBase = 0,
    )
}

/** 24 桶的原子读写：先写 `.tmp` 再 rename，坏文件按空数据处理。 */
private class HourlyMetricsStore(context: Context) {

    private val file = File(context.filesDir, STORE_FILE)

    fun load(): HourlyMetrics {
        val currentHour = System.currentTimeMillis() / HOUR_MS
        return try {
            if (!file.exists()) return HourlyMetrics.empty(currentHour)
            val json = JSONObject(file.readText())
            val saved = HourlyMetrics(
                hour = json.optLong("hour", currentHour),
                session = readSlots(json.optJSONArray("session")),
                call = readSlots(json.optJSONArray("call")),
                conn = readSlots(json.optJSONArray("conn")),
                connBase = json.optInt("connBase", 0),
            )
            saved.alignToCurrentHour(currentHour)
        } catch (t: Throwable) {
            HourlyMetrics.empty(currentHour)
        }
    }

    fun save(metrics: HourlyMetrics) {
        try {
            val json = JSONObject().apply {
                put("hour", metrics.hour)
                put("session", JSONArray(metrics.session))
                put("call", JSONArray(metrics.call))
                put("conn", JSONArray(metrics.conn))
                put("connBase", metrics.connBase)
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
        } catch (t: Throwable) {
            // 持久化失败不影响页面展示。
        }
    }

    private fun readSlots(array: JSONArray?): List<Int> =
        List(HOUR_SLOTS) { index -> array?.optInt(index, 0) ?: 0 }
}

/**
 * 页面上唯一的采样入口：立刻取一次，然后每 60s 更新当前小时桶；
 * 桶有变化就落盘（最多每分钟一次，不会每秒写盘）。
 */
@Composable
internal fun rememberHourlyMetrics(): HourlyMetrics {
    val context = LocalContext.current
    val store = remember(context) { HourlyMetricsStore(context.applicationContext) }
    var metrics by remember {
        mutableStateOf(HourlyMetrics.empty(System.currentTimeMillis() / HOUR_MS))
    }
    LaunchedEffect(store) {
        var state = withContext(Dispatchers.IO) { store.load() }
        state = state.sample(
            nowMs = System.currentTimeMillis(),
            sessionNow = GatewayState.sessionCount.value,
            callNow = GatewayState.callCount.value,
            connNow = GatewayState.connectionCount.value,
        )
        metrics = state
        withContext(Dispatchers.IO) { store.save(state) }
        while (true) {
            delay(SAMPLE_INTERVAL_MS)
            val next = state.sample(
                nowMs = System.currentTimeMillis(),
                sessionNow = GatewayState.sessionCount.value,
                callNow = GatewayState.callCount.value,
                connNow = GatewayState.connectionCount.value,
            )
            if (next != state) {
                state = next
                metrics = next
                withContext(Dispatchers.IO) { store.save(next) }
            }
        }
    }
    return metrics
}

/** 三张指标卡：前两张并排，累计连接独占一行（曲线更长）。 */
@Composable
internal fun HourlyMetricsGrid(
    metrics: HourlyMetrics,
    sessionNow: Int,
    callNow: Int,
    connNow: Int,
) {
    val sessionPeak = metrics.session.maxOrNull() ?: 0
    val callPeak = metrics.call.maxOrNull() ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricCard(

                title = "已连接会话",
                value = sessionNow,
                subtitle = "峰值 $sessionPeak",
                series = metrics.session,
                modifier = Modifier.weight(1f),
            )
            MetricCard(

                title = "本次调用",
                value = callNow,
                subtitle = "峰值 $callPeak",
                series = metrics.call,
                modifier = Modifier.weight(1f),
            )
        }
        MetricCard(

            title = "累计连接",
            value = connNow,
            subtitle = "累计 $connNow 次",
            series = metrics.conn,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 单张仪表卡：图标标题 / 大数字 / 副标题 / 底部面积曲线。 */
@Composable
private fun MetricCard(
    title: String,
    value: Int,
    subtitle: String,
    series: List<Int>,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = value.toString(),
                style = MaterialTheme.typography.headlineMedium,
                fontSize = 32.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            HourlyAreaChart(
                values = series,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CHART_HEIGHT),
            )
        }
    }
}

/**
 * 面积图：折线 + 下方纵向渐变填充，无坐标轴/网格/动画。
 * 全 0 时只画一条贴底平线并显示「暂无数据」，不伪造曲线。
 */
@Composable
private fun HourlyAreaChart(values: List<Int>, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val emptyColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    val isEmpty = values.all { it <= 0 }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (isEmpty) {
                drawLine(
                    color = emptyColor,
                    start = Offset(0f, size.height - 1.dp.toPx()),
                    end = Offset(size.width, size.height - 1.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                )
                return@Canvas
            }

            val peak = (values.maxOrNull() ?: 0).coerceAtLeast(1).toFloat()
            val bottom = size.height
            val stepX = if (values.size > 1) size.width / (values.size - 1) else size.width
            val points = values.mapIndexed { index, value ->
                val x = stepX * index
                val y = bottom - (value / peak) * (bottom - 2.dp.toPx()) - 1.dp.toPx()
                Offset(x, y)
            }

            val area = Path().apply {
                moveTo(points.first().x, bottom)
                points.forEach { lineTo(it.x, it.y) }
                lineTo(points.last().x, bottom)
                close()
            }
            drawPath(
                path = area,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        primary.copy(alpha = 0.30f),
                        primary.copy(alpha = 0.02f),
                    ),
                ),
            )

            val line = Path().apply {
                moveTo(points.first().x, points.first().y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
            }
            drawPath(
                path = line,
                color = primary,
                style = Stroke(width = 2.dp.toPx()),
            )
        }
        if (isEmpty) {
            Text(
                text = "暂无数据",
                style = MaterialTheme.typography.labelSmall,
                color = emptyColor,
            )
        }
    }
}
