package io.github.jiang990.heimdall.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.jiang990.heimdall.HeimdallApp
import io.github.jiang990.heimdall.log.LogBus
import io.github.jiang990.heimdall.net.NetInfo
import io.github.jiang990.heimdall.security.IpWhitelist
import io.github.jiang990.heimdall.settings.DEFAULT_GATEWAY_PORT
import io.github.jiang990.heimdall.settings.GatewaySettings
import io.github.jiang990.heimdall.settings.MAX_GATEWAY_PORT
import io.github.jiang990.heimdall.settings.MIN_GATEWAY_PORT
import io.github.jiang990.heimdall.settings.isValidGatewayPort
import kotlinx.coroutines.launch

/**
 * 令牌与连接信息页（design.md §8 ③ 的前置部分）：
 * 掩码令牌、复制 MCP 客户端配置、监听档位、网段白名单、重置令牌。
 *
 * 令牌明文只在内存里，UI 只展示掩码；「复制配置」会复制完整令牌，日志里不落明文。
 */
@Composable
fun TokenScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val app = context.applicationContext as HeimdallApp

    var token by remember { mutableStateOf<String?>(null) }
    var settings by remember { mutableStateOf<GatewaySettings?>(null) }
    var subnetText by remember { mutableStateOf("") }
    var subnetErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var portText by remember { mutableStateOf("") }
    var portError by remember { mutableStateOf<String?>(null) }
    var showResetDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val snapshot = app.settings.snapshot()
        settings = snapshot
        subnetText = snapshot.subnets.joinToString("\n")
        portText = snapshot.port.toString()
        token = app.tokenStore.initialize()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("访问令牌", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Text(
                    text = maskToken(token),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "每次请求需带 `Authorization: Bearer <token>`；令牌用 Keystore AES-GCM 加密存储。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { copyMcpConfig(context, settings, token) }) {
                    Text("复制 MCP 客户端配置")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("监听范围", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        if (settings?.bindLan == true) "局域网（0.0.0.0:${settings?.port}）" else "仅本机（127.0.0.1:${settings?.port}）",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(
                        checked = settings?.bindLan == true,
                        onCheckedChange = { value ->
                            settings = settings?.copy(bindLan = value)
                            scope.launch { app.settings.setBindLan(value) }
                        },
                    )
                }
                Text(
                    text = "切换后正在运行的服务会自动重启监听。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                // 端口与监听范围同属「对外暴露方式」，放在同一张卡里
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
                                settings = settings?.copy(port = value)
                            }
                        }
                    }) {
                        Text("保存端口")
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
                    text = "当前生效：${settings?.port ?: DEFAULT_GATEWAY_PORT}；网关运行中修改会自动重启监听。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("网段白名单", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Text(
                    text = "仅 CIDR，每行一条，最多 ${IpWhitelist.MAX_RULES} 条；拒绝 /0。匹配只取 TCP 来源地址，不信任任何代理头。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = subnetText,
                    onValueChange = { subnetText = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    placeholder = { Text("192.168.31.0/24") },
                )
                subnetErrors.forEach { error ->
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("回环地址免检", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings?.allowLoopback ?: true,
                        onCheckedChange = { value ->
                            settings = settings?.copy(allowLoopback = value)
                            scope.launch { app.settings.setAllowLoopback(value) }
                        },
                    )
                }
                Button(
                    onClick = {
                        val lines = subnetText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        val result = IpWhitelist.build(lines, settings?.allowLoopback ?: true)
                        subnetErrors = result.errors
                        subnetText = result.accepted.joinToString("\n")
                        scope.launch { app.settings.setSubnets(result.accepted) }
                    },
                ) {
                    Text("保存白名单")
                }
            }
        }

        TextButton(onClick = { showResetDialog = true }, modifier = Modifier.fillMaxWidth()) {
            Text("重置令牌（踢掉所有会话）", color = MaterialTheme.colorScheme.error)
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("重置令牌？") },
            text = { Text("所有已连接的 MCP 客户端都会立即失效，需要重新复制配置。") },
            confirmButton = {
                TextButton(onClick = {
                    showResetDialog = false
                    scope.launch {
                        token = app.tokenStore.rotate()
                        LogBus.warn("已手动重置令牌")
                    }
                }) { Text("重置") }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) { Text("取消") }
            },
        )
    }
}

private fun maskToken(token: String?): String {
    if (token.isNullOrEmpty()) return "加载中…"
    if (token.length <= 12) return token
    return token.take(4) + "……" + token.takeLast(4)
}

private fun copyMcpConfig(context: Context, settings: GatewaySettings?, token: String?) {
    val port = settings?.port ?: DEFAULT_GATEWAY_PORT
    val host = if (settings?.bindLan == true) (NetInfo.localIpv4() ?: "0.0.0.0") else "127.0.0.1"
    val json = """
        {
          "mcpServers": {
            "heimdall": {
              "type": "http",
              "url": "http://$host:$port/mcp",
              "headers": {
                "Authorization": "Bearer ${token ?: ""}"
              }
            }
          }
        }
    """.trimIndent()
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(ClipData.newPlainText("Heimdall MCP 配置", json))
    LogBus.info("已复制 MCP 客户端配置（含令牌明文，请勿外泄）")
}
