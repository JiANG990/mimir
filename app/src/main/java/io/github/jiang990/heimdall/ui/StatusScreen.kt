package io.github.jiang990.heimdall.ui

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.jiang990.heimdall.HeimdallApp
import io.github.jiang990.heimdall.privilege.BackendManager
import io.github.jiang990.heimdall.privilege.BackendMode
import io.github.jiang990.heimdall.privilege.RootState
import io.github.jiang990.heimdall.privilege.ShizukuBackend
import io.github.jiang990.heimdall.privilege.ShizukuState
import io.github.jiang990.heimdall.service.GatewayService
import io.github.jiang990.heimdall.settings.GatewaySettings
import io.github.jiang990.heimdall.settings.MAX_GATEWAY_PORT
import io.github.jiang990.heimdall.settings.MIN_GATEWAY_PORT
import io.github.jiang990.heimdall.settings.isValidGatewayPort
import io.github.jiang990.heimdall.state.GatewayState
import kotlinx.coroutines.launch

/**
 * 状态页（design.md §8 ①）：大开关 + 指标 + 特权后端选择。
 * 连接信息卡与「复制 JSON 配置」放在令牌页，M1 不重复呈现。
 */
@Composable
fun StatusScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as HeimdallApp
    val scope = rememberCoroutineScope()

    val running by GatewayState.running.collectAsState()
    val address by GatewayState.listenAddress.collectAsState()
    val backend by GatewayState.backendLabel.collectAsState()
    val backendDetail by GatewayState.backendDetail.collectAsState()
    val sessionCount by GatewayState.sessionCount.collectAsState()
    val callCount by GatewayState.callCount.collectAsState()
    val lastError by GatewayState.lastError.collectAsState()
    val httpSelfCheck by GatewayState.httpSelfCheck.collectAsState()
    val httpBindInfo by GatewayState.httpBindInfo.collectAsState()

    // UI 与服务共用同一个 BackendManager，服务未运行时也能主动请求授权
    val manager = remember { BackendManager.get(context) }
    val settings by app.settings.settings.collectAsState(initial = GatewaySettings())
    val rootState by manager.rootState.collectAsState()
    val shizukuState by manager.shizukuState.collectAsState()
    val detecting by manager.detecting.collectAsState()

    // 端口输入框：仅当生效值变化时重置文本，避免输入中被状态刷新覆盖
    var portText by remember(settings.port) { mutableStateOf(settings.port.toString()) }
    var portError by remember { mutableStateOf<String?>(null) }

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
                MetricRow("监听地址", address ?: "未运行")
                MetricRow("当前后端", if (backendDetail.isBlank()) backend else "$backend（$backendDetail）")
                MetricRow("实际监听", httpBindInfo ?: "未运行")
                MetricRow("已连接会话", sessionCount.toString())
                MetricRow("本次调用", callCount.toString())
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

        // ---- 监听端口 ----
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("监听端口", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = {
                            portText = it
                            portError = null
                        },
                        label = { Text("端口 $MIN_GATEWAY_PORT–$MAX_GATEWAY_PORT") },
                        singleLine = true,
                        isError = portError != null,
                        modifier = Modifier.weight(1f),
                    )
                    Button(onClick = {
                        val value = portText.trim().toIntOrNull()
                        portError = when {
                            value == null -> "端口必须是数字"
                            !isValidGatewayPort(value) -> "端口需在 $MIN_GATEWAY_PORT–$MAX_GATEWAY_PORT 之间"
                            else -> null
                        }
                        if (portError == null && value != null) {
                            scope.launch {
                                app.settings.setPort(value)
                                Toast.makeText(context, "端口已保存为 $value", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) {
                        Text("保存")
                    }
                }
                portError?.let { message ->
                    Text(
                        text = message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = "当前生效：${settings.port}；网关运行中修改会自动重启监听。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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

        httpSelfCheck?.let { message ->
            // 成功时该行是「AF_INET 实际监听 …（自检通过）」；失败文案以【开头，才用红字
            val failed = message.startsWith("【")
            Text(
                text = if (failed) "监听异常：$message" else message,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        lastError?.let { message ->
            Text(
                text = "最近错误：$message",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (running && address?.startsWith("0.0.0.0") == true) {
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
private fun MetricRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}
