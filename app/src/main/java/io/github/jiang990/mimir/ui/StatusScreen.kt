package io.github.jiang990.mimir.ui

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.jiang990.mimir.settings.GatewaySettings
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.privilege.BackendMode
import io.github.jiang990.mimir.privilege.RootState
import io.github.jiang990.mimir.privilege.ShizukuBackend
import io.github.jiang990.mimir.privilege.ShizukuState
import io.github.jiang990.mimir.service.GatewayService
import io.github.jiang990.mimir.security.IpWhitelist
import io.github.jiang990.mimir.state.GatewayState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 状态页（design.md §8 ①）：大开关 + 指标 + 特权后端选择。
 * 连接信息卡与「复制 JSON 配置」放在令牌页，M1 不重复呈现。
 */
@Composable
fun StatusScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as MimirApp
    val scope = rememberCoroutineScope()

    val running by GatewayState.running.collectAsState()
    val backend by GatewayState.backendLabel.collectAsState()
    val sessionCount by GatewayState.sessionCount.collectAsState()
    val callCount by GatewayState.callCount.collectAsState()
    val connectionCount by GatewayState.connectionCount.collectAsState()
    val lastPeer by GatewayState.lastPeer.collectAsState()
    val lastError by GatewayState.lastError.collectAsState()
    val httpSelfCheck by GatewayState.httpSelfCheck.collectAsState()

    // 指标采样历史：每 500ms 采一次，按 2s 时间桶聚合成 K 线（最多保留 30 个桶）。
    val metricSamples = rememberMetricSamples()
    val sessionCandles = remember(metricSamples) { buildCandles(metricSamples) { it.session } }
    val callCandles = remember(metricSamples) { buildCandles(metricSamples) { it.call } }
    val connCandles = remember(metricSamples) {
        buildCandles(metricSamples, cumulative = true) { it.conn }
    }

    // UI 与服务共用同一个 BackendManager，服务未运行时也能主动请求授权
    val manager = remember { BackendManager.get(context) }
    val settings by app.settings.settings.collectAsState(initial = GatewaySettings())
    val rootState by manager.rootState.collectAsState()
    val shizukuState by manager.shizukuState.collectAsState()
    val detecting by manager.detecting.collectAsState()

    // 电池优化豁免状态；从系统设置返回后点「刷新」重查
    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var batteryExempt by remember {
        mutableStateOf(
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text("网关开关", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (running) "运行中" else "已停止",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = running,
                    onCheckedChange = { enabled ->
                        if (enabled) GatewayService.start(context) else GatewayService.stop(context)
                    },
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("运行指标", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                MetricRow("监听模式", if (settings.bindLan) "网段白名单模式" else "本机回环模式")
                MetricRow("当前后端", backend)
                val listen = listenStatus(httpSelfCheck, running, settings.port)
                MetricRow(
                    "实际监听",
                    listen.text,
                    when {
                        listen.error == true -> MaterialTheme.colorScheme.error
                        listen.error == false -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                CandleMetric("已连接会话", sessionCount, sessionCandles)
                CandleMetric("本次调用", callCount, callCandles)
                CandleMetric("累计连接", connectionCount, connCandles, cumulative = true)
                MetricRow("最近来源", lastPeer ?: "—")
            }
        }

        // ---- 保持后台运行（电池优化豁免） ----
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("保持后台运行", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Text(
                    text = if (batteryExempt) {
                        "已豁免电池优化：切到后台后网关更不容易被冻结。"
                    } else {
                        "未豁免电池优化：切到后台一段时间后系统可能冻结进程，导致外部连接超时。建议加入豁免名单。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (batteryExempt) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}"),
                            )
                            try {
                                context.startActivity(intent)
                            } catch (t: Throwable) {
                                Toast.makeText(
                                    context,
                                    "无法打开电池优化设置：${t.message ?: t.javaClass.simpleName}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        },
                    ) {
                        Text(if (batteryExempt) "查看设置" else "去豁免")
                    }
                    TextButton(onClick = {
                        batteryExempt = powerManager
                            ?.isIgnoringBatteryOptimizations(context.packageName) ?: false
                    }) {
                        Text("刷新状态")
                    }
                }
            }
        }

        // ---- 特权后端选择 ----
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("特权后端", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()

                Text(
                    text = "后端模式",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BackendMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.backendMode == mode,
                            onClick = { scope.launch { app.settings.setBackendMode(mode) } },
                            label = { Text(mode.label) },
                        )
                    }
                }

                HorizontalDivider()

                // Root 档：实时状态 + 主动请求授权（触发 KernelSU 弹窗）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Root", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = rootStateText(rootState),
                            style = MaterialTheme.typography.bodySmall,
                            color = statusColor(rootState),
                        )
                    }
                    OutlinedButton(
                        enabled = !detecting,
                        onClick = {
                            scope.launch {
                                val result = manager.requestRootAuthorization()
                                if (result == RootState.GRANTED) {
                                    Toast.makeText(context, "Root 已授权", Toast.LENGTH_SHORT).show()
                                } else if (result == RootState.PENDING) {
                                    Toast.makeText(
                                        context,
                                        "等待 root 授权，请在弹出的窗口点允许",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        },
                    ) {
                        Text(if (detecting) "探测中…" else "请求授权")
                    }
                }

                HorizontalDivider()

                // Shizuku 档：未激活时给跳转入口
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Shizuku", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = shizukuStateText(shizukuState),
                            style = MaterialTheme.typography.bodySmall,
                            color = statusColor(shizukuState),
                        )
                    }
                    if (shizukuState != ShizukuState.ACTIVE) {
                        TextButton(
                            onClick = {
                                val intent = context.packageManager
                                    .getLaunchIntentForPackage(ShizukuBackend.SHIZUKU_PACKAGE)
                                if (intent == null) {
                                    Toast.makeText(
                                        context,
                                        "未安装 Shizuku，请先从官网或应用商店安装",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                } else {
                                    try {
                                        context.startActivity(intent)
                                    } catch (t: Throwable) {
                                        Toast.makeText(
                                            context,
                                            "无法打开 Shizuku：${t.message ?: t.javaClass.simpleName}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                }
                            },
                        ) {
                            Text("去激活")
                        }
                    }
                }
            }
        }

        lastError?.let { message ->
            Text(
                text = "最近错误：$message",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (running && settings.bindLan) {
            Text(
                text = "当前按局域网监听，但未探测到本机局域网 IP；请确认已连接 WiFi。",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (backend == "待授权") {
            Text(
                text = "等待 root 授权，请在弹出的窗口点允许（此状态不是「受限」，授权后会自动升级）。",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (running && backend == "受限") {
            Text(
                text = "当前为受限档：没有可用的特权工具。请授予 Root，或安装并激活 Shizuku。",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!running) {
            Text(
                text = "提示：默认仅监听 127.0.0.1；要让 iPhone 连接，请在「令牌」页切换为局域网并添加网段白名单。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Root 实时可用性文案。 */
private fun rootStateText(state: RootState?): String = when (state) {
    RootState.GRANTED -> "可用（uid 0）"
    RootState.PENDING -> "未授权：等待 root 授权，请在弹出的窗口点允许"
    RootState.UNAVAILABLE -> "未安装：未检测到可用的 su"
    null -> "未探测"
}

/** Shizuku 实时可用性文案。 */
private fun shizukuStateText(state: ShizukuState?): String = when (state) {
    ShizukuState.ACTIVE -> "可用（已激活）"
    ShizukuState.NOT_ACTIVE -> "未激活：需安装并激活 Shizuku"
    ShizukuState.NOT_INSTALLED -> "未安装：需安装并激活 Shizuku"
    null -> "未探测"
}

@Composable
private fun statusColor(state: RootState?): Color = when (state) {
    RootState.GRANTED -> MaterialTheme.colorScheme.primary
    RootState.PENDING -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun statusColor(state: ShizukuState?): Color = when (state) {
    ShizukuState.ACTIVE -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun MetricRow(label: String, value: String, valueColor: Color? = null) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor ?: MaterialTheme.colorScheme.onSurface,
        )
    }
}

private data class ListenUi(val text: String, val error: Boolean?)

/** 只给用户看结论：正常 / 异常：简短原因；诊断细节一律只进 LogBus。 */
private fun listenStatus(state: String?, running: Boolean, port: Int): ListenUi = when {
    !running -> ListenUi("未运行", null)
    state == null -> ListenUi("检测中…", null)
    state.contains("被占用") || state.startsWith("【绑定失败】") -> {
        val reason = if (state.contains("被占用")) "端口 $port 被占用" else "绑定失败"
        ListenUi("异常：$reason", true)
    }
    state.startsWith("【") -> {
        val stage = state.removePrefix("【").substringBefore("】")
        ListenUi("异常：${stage.ifBlank { "监听失败" }}", true)
    }
    else -> ListenUi("正常", false)
}


// ---------------------------------------------------------------------------
// 指标 K 线：UI 侧固定间隔采样 + 2s 时间桶聚合，Canvas 手绘，不引入图表库。
// ---------------------------------------------------------------------------

/** 采样间隔：500ms。桶是 2s，一个桶内 4 个采样点，才可能有真实的最高/最低。 */
private const val SAMPLE_INTERVAL_MS = 500L

/** 时间桶宽度：2s。 */
private const val BUCKET_MS = 2_000L

/** 最多保留多少个桶（30 个桶 = 最近 60s）。 */
private const val MAX_BUCKETS = 30

/** 图表高度：紧凑，不前铺满屏。 */
private val CHART_HEIGHT = 40.dp

/** 一次采样的三个计数快照。 */
private data class MetricSample(
    val session: Int,
    val call: Int,
    val conn: Int,
    val atMs: Long,
)

/** 一根蜡烛：开盘/收盘/最高/最低（单位与指标一致）。 */
private data class Candle(val open: Float, val close: Float, val high: Float, val low: Float)

/**
 * 每 500ms 读一次 [GatewayState] 的三个计数，交给时间桶聚合。
 * 放在 remember + LaunchedEffect 里：离开页面自动取消，不泄漏协程；
 * 页面重建会从空白重新采集（不会因历史序列缺失而崩）。
 */
@Composable
private fun rememberMetricSamples(): List<MetricSample> {
    val samples = remember { mutableStateOf<List<MetricSample>>(emptyList()) }
    LaunchedEffect(Unit) {
        val buffer = ArrayDeque<MetricSample>()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            buffer.addLast(
                MetricSample(
                    session = GatewayState.sessionCount.value,
                    call = GatewayState.callCount.value,
                    conn = GatewayState.connectionCount.value,
                    atMs = now,
                ),
            )
            // 按时间裁掉超出窗口的旧采样，内存有界。
            val cutoff = now - (MAX_BUCKETS + 2) * BUCKET_MS
            while (buffer.isNotEmpty() && buffer.first().atMs < cutoff) buffer.removeFirst()
            samples.value = buffer.toList()
            delay(SAMPLE_INTERVAL_MS)
        }
    }
    return samples.value
}

/**
 * 把采样序列按绝对时间桶（[BUCKET_MS]）聚合，取最近 [MAX_BUCKETS] 个桶。
 *
 * 普通指标：open=桶首采样、close=桶末采样、high/low=桶内极值。
 * 累计量（[cumulative]=true）：直接用桶末-桶首的「每桶增量」画蜡烛，
 * 开盘点在 0，涨绿跌红；否则累计曲线永远单调上升，K 线没有信息量。
 *
 * 少于两个采样点时返回空列表，由调用方显示占位，不伪造数据。
 */
private fun buildCandles(
    samples: List<MetricSample>,
    cumulative: Boolean = false,
    selector: (MetricSample) -> Int,
): List<Candle> {
    if (samples.size < 2) return emptyList()
    return samples
        .groupBy { it.atMs / BUCKET_MS }
        .toSortedMap()
        .values
        .map { bucket ->
            val first = selector(bucket.first()).toFloat()
            val last = selector(bucket.last()).toFloat()
            if (cumulative) {
                val delta = last - first
                Candle(open = 0f, close = delta, high = maxOf(0f, delta), low = minOf(0f, delta))
            } else {
                val values = bucket.map(selector)
                Candle(
                    open = first,
                    close = last,
                    high = values.max().toFloat(),
                    low = values.min().toFloat(),
                )
            }
        }
        .takeLast(MAX_BUCKETS)
}

/** 一组指标：标题 + 当前值（累计量附「每 2s 增量」小字）+ 紧凑蜡烛图。 */
@Composable
private fun CandleMetric(
    title: String,
    value: Int,
    candles: List<Candle>,
    cumulative: Boolean = false,
) {
    val rising = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)
    val falling = MaterialTheme.colorScheme.error
    val flat = MaterialTheme.colorScheme.outlineVariant
    val axis = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(96.dp),
            )
            Text(
                text = value.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (cumulative) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "每 2s 增量",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
        if (candles.isEmpty()) {
            // 刚打开 / 还不到两个采样点：灰线 + 文案占位，不画假数据。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CHART_HEIGHT),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawLine(
                        color = axis,
                        start = Offset(0f, size.height / 2f),
                        end = Offset(size.width, size.height / 2f),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
                Text(
                    text = "采集中…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CHART_HEIGHT),
            ) {
                val top = 2.dp.toPx()
                val bottom = size.height - 2.dp.toPx()
                val minValue = candles.minOf { it.low }
                val maxValue = candles.maxOf { it.high }
                val range = (maxValue - minValue).takeIf { it > 0f } ?: 1f
                fun y(value: Float): Float = top + (maxValue - value) / range * (bottom - top)

                // 累计增量图的 0 轴：绿柱在上、红柱在下。
                if (cumulative) {
                    val zeroY = y(0f)
                    drawLine(
                        color = axis,
                        start = Offset(0f, zeroY),
                        end = Offset(size.width, zeroY),
                        strokeWidth = 1.dp.toPx(),
                    )
                }

                val slot = size.width / candles.size
                val bodyWidth = (slot * 0.55f).coerceAtLeast(1.dp.toPx())
                val wickWidth = 1.dp.toPx()
                val minBody = 0.5.dp.toPx()
                candles.forEachIndexed { index, candle ->
                    val centerX = slot * (index + 0.5f)
                    val color = when {
                        candle.close > candle.open -> rising
                        candle.close < candle.open -> falling
                        else -> flat
                    }
                    drawLine(
                        color = color,
                        start = Offset(centerX, y(candle.high)),
                        end = Offset(centerX, y(candle.low)),
                        strokeWidth = wickWidth,
                    )
                    val bodyTop = y(maxOf(candle.open, candle.close))
                    val bodyHeight = (y(minOf(candle.open, candle.close)) - bodyTop)
                        .coerceAtLeast(minBody)
                    drawRect(
                        color = color,
                        topLeft = Offset(centerX - bodyWidth / 2f, bodyTop),
                        size = Size(bodyWidth, bodyHeight),
                    )
                }
            }
        }
    }
}
