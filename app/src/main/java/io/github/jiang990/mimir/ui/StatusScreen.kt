package io.github.jiang990.mimir.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import io.github.jiang990.mimir.settings.GatewaySettings
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import io.github.jiang990.mimir.BuildConfig
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.privilege.BackendMode
import io.github.jiang990.mimir.privilege.RootState
import io.github.jiang990.mimir.privilege.ShizukuBackend
import io.github.jiang990.mimir.privilege.ShizukuState
import io.github.jiang990.mimir.service.GatewayService
import io.github.jiang990.mimir.security.IpWhitelist
import io.github.jiang990.mimir.state.GatewayState
import io.github.jiang990.mimir.update.InstallOutcome
import io.github.jiang990.mimir.update.UpdateCheckException
import io.github.jiang990.mimir.update.UpdateChecker
import io.github.jiang990.mimir.update.UpdateFailure
import io.github.jiang990.mimir.update.UpdateInfo
import io.github.jiang990.mimir.update.UpdateArtifact
import io.github.jiang990.mimir.update.UpdateInstaller
import java.io.File
import kotlinx.coroutines.launch

/**
 * 状态页（design.md §8 ①）：大开关 + 指标 + 特权后端选择。
 * 连接信息卡与「复制 JSON 配置」放在令牌页，M1 不重复呈现。
 */
@Composable
fun StatusScreen(onOpenPermissions: () -> Unit = {}) {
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

    // 指标历史：按自然小时聚合、持久化到 filesDir/metrics-hourly.json（最多 24 个桶）。
    val hourlyMetrics = rememberHourlyMetrics()

    // UI 与服务共用同一个 BackendManager，服务未运行时也能主动请求授权
    val manager = remember { BackendManager.get(context) }
    val settings by app.settings.settings.collectAsState(initial = GatewaySettings())
    val rootState by manager.rootState.collectAsState()
    val shizukuState by manager.shizukuState.collectAsState()
    val detecting by manager.detecting.collectAsState()

    // 更新检查状态机：Idle → Checking → Available/NoUpdate/Failed；Available → Downloading → Downloaded → (install)
    var updateState by remember { mutableStateOf<UpdateUiState>(UpdateUiState.Idle) }
    var silentError by remember { mutableStateOf<String?>(null) }

    /** 回落到系统安装器；失败时进入「需要允许未知来源」状态。 */
    fun launchSystemInstaller(info: UpdateInfo, file: File) {
        val ok = UpdateInstaller.install(context, file)
        updateState = if (ok) {
            UpdateUiState.Downloaded(info, file)
        } else {
            UpdateUiState.InstallBlocked(info, file)
        }
    }

    /** 已下载后的安装策略：优先特权静默安装，不可用时回落系统安装器。 */
    suspend fun applyDownloaded(info: UpdateInfo, file: File) {
        if (!settings.silentInstall) {
            silentError = null
            launchSystemInstaller(info, file)
            return
        }
        when (val outcome = UpdateInstaller.silentInstall(context, file)) {
            is InstallOutcome.InstalledSilently -> {
                silentError = null
                // 静默安装没有系统安装器这一步，事后知情只能靠通知，所以必须留痕
                runCatching {
                    val artifact = UpdateArtifact.infoFor(context, file)
                    val manager = android.app.NotificationManager::class.java
                        .let { context.getSystemService(it) }
                    val channelId = "mimir-update"
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        manager.createNotificationChannel(
                            android.app.NotificationChannel(
                                channelId,
                                "应用更新",
                                android.app.NotificationManager.IMPORTANCE_DEFAULT,
                            ),
                        )
                    }
                    manager.notify(
                        1001,
                        androidx.core.app.NotificationCompat.Builder(context, channelId)
                            .setSmallIcon(io.github.jiang990.mimir.R.drawable.ic_tile)
                            .setContentTitle("已静默安装 ${info.versionName}")
                            .setContentText(
                                "version_code=${artifact.versionCode}，" +
                                    "${artifact.sizeBytes / 1024}KB，sha256=${artifact.sha256.take(16)}…",
                            )
                            .setAutoCancel(true)
                            .build(),
                    )
                }
                Toast.makeText(context, "已静默安装，应用即将重启", Toast.LENGTH_LONG).show()
                updateState = UpdateUiState.Idle
            }

            is InstallOutcome.NeedsUser -> {
                silentError = null
                launchSystemInstaller(info, file)
            }

            is InstallOutcome.Failed -> {
                // 静默安装失败时保留已下载文件与「立即安装」按钮，用户可回落系统安装器
                silentError = "静默安装失败：${outcome.reason}"
                updateState = UpdateUiState.Downloaded(info, file)
            }
        }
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
                HourlyMetricsGrid(
                    metrics = hourlyMetrics,
                    sessionNow = sessionCount,
                    callNow = callCount,
                    connNow = connectionCount,
                )
                MetricRow("最近来源", lastPeer ?: "—")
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

        // ---- 权限入口 ----
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("权限", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Text(
                    text = "通知、电池优化、安装未知应用、Root 与 Shizuku 都在这一页；已授予的只显示状态，未授予的直接给入口。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onOpenPermissions) { Text("打开权限页") }
            }
        }

        // ---- 检查更新 / OTA ----
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("检查更新", style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("自动更新", style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = settings.autoUpdate,
                            onCheckedChange = { enabled ->
                                scope.launch { app.settings.setAutoUpdate(enabled) }
                            },
                        )
                    }
                }
                HorizontalDivider()
                Text(
                    text = "当前版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (val state = updateState) {
                    is UpdateUiState.Idle -> {
                        Button(onClick = {
                            updateState = UpdateUiState.Checking
                            scope.launch {
                                val info = try {
                                    UpdateChecker.check(BuildConfig.VERSION_CODE)
                                } catch (t: Throwable) {
                                    // 只暴露可枚举原因，不把含 host/IP 的底层异常原样展示给用户
                                    updateState = UpdateUiState.Failed(
                                        (t as? UpdateCheckException)?.failure ?: UpdateFailure.UNKNOWN,
                                    )
                                    return@launch
                                }
                                if (info == null) {
                                    updateState = UpdateUiState.NoUpdate
                                    return@launch
                                }
                                if (!settings.autoUpdate) {
                                    updateState = UpdateUiState.Available(info)
                                    return@launch
                                }
                                // 自动更新只做「下载」：安装必须由用户点击，或由设置里的
                                // 静默安装开关显式授权，不能一条链路同时绕过系统安装器与审批
                                silentError = null
                                updateState = UpdateUiState.Downloading(info, 0f)
                                try {
                                    val file = UpdateInstaller.download(info) { progress ->
                                        updateState = UpdateUiState.Downloading(
                                            info,
                                            progress.coerceIn(0f, 1f),
                                        )
                                    }
                                    updateState = UpdateUiState.Downloaded(info, file)
                                    if (settings.silentInstall) applyDownloaded(info, file)
                                } catch (t: Throwable) {
                                    updateState = UpdateUiState.Failed(UpdateFailure.DOWNLOAD)
                                }
                            }
                        }) { Text("检查更新") }
                    }

                    is UpdateUiState.Checking -> {
                        Button(onClick = {}, enabled = false) { Text("检查中…") }
                    }

                    is UpdateUiState.NoUpdate -> {
                        Text("已是最新版本", style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { updateState = UpdateUiState.Idle }) { Text("重新检查") }
                    }

                    is UpdateUiState.Available -> {
                        Text(
                            text = "发现新版本 ${state.info.versionName}（${state.info.versionCode}）",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val summary = shortNotes(state.info.notes)
                        if (summary.isNotBlank()) {
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(onClick = {
                            updateState = UpdateUiState.Downloading(state.info, 0f)
                            scope.launch {
                                try {
                                    val file = UpdateInstaller.download(state.info) { progress ->
                                        updateState = UpdateUiState.Downloading(
                                            state.info,
                                            progress.coerceIn(0f, 1f),
                                        )
                                    }
                                    updateState = UpdateUiState.Downloaded(state.info, file)
                                } catch (t: Throwable) {
                                    updateState = UpdateUiState.Failed(UpdateFailure.DOWNLOAD)
                                }
                            }
                        }) { Text("下载并安装") }
                    }

                    is UpdateUiState.Downloading -> {
                        Text(
                            text = "正在下载 ${(state.progress * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    is UpdateUiState.Downloaded -> {
                        Text("已下载完成，可以安装", style = MaterialTheme.typography.bodyMedium)
                        silentError?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Button(onClick = {
                            scope.launch { applyDownloaded(state.info, state.file) }
                        }) { Text("立即安装") }
                    }

                    is UpdateUiState.InstallBlocked -> {
                        Text(
                            text = "需要允许本应用安装未知来源的应用；点「去允许」跳到系统设置，返回后再点重试。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { openUnknownSourcesSettings(context) }) {
                                Text("去允许")
                            }
                            Button(onClick = {
                                scope.launch { applyDownloaded(state.info, state.file) }
                            }) { Text("重试安装") }
                        }
                    }

                    is UpdateUiState.Failed -> {
                        Text(
                            text = updateFailureText(state.failure),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { updateState = UpdateUiState.Idle }) { Text("重试") }
                            OutlinedButton(onClick = { openManualDownload(context) }) { Text("手动下载") }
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

/** 更新卡片状态机（UI 层本地状态，不跨页共享）。 */
private sealed interface UpdateUiState {
    object Idle : UpdateUiState
    object Checking : UpdateUiState
    object NoUpdate : UpdateUiState
    data class Available(val info: UpdateInfo) : UpdateUiState
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateUiState
    data class Downloaded(val info: UpdateInfo, val file: File) : UpdateUiState
    data class InstallBlocked(val info: UpdateInfo, val file: File) : UpdateUiState
    data class Failed(val failure: UpdateFailure) : UpdateUiState
}

/** 手动下载兜底地址：GitHub Releases 的 latest 页，由浏览器负责下载/安装。 */
private const val MANUAL_DOWNLOAD_URL = "https://github.com/JiANG990/mimir/releases/latest"

/** 失败原因 → 用户可操作的文案（不展示底层异常、IP、host）。 */
private fun updateFailureText(failure: UpdateFailure): String = when (failure) {
    UpdateFailure.RESERVED_ADDRESS ->
        "检查更新失败：GitHub 被 DNS 解析到 198.18.0.0/15 保留地址，本机连不上。" +
            "请换一个网络或开启可用代理后重试，也可以点「手动下载」用浏览器下载。"
    UpdateFailure.NETWORK ->
        "检查更新失败：无法连接 GitHub。请检查网络或代理设置后重试，或点「手动下载」。"
    UpdateFailure.HTTP ->
        "检查更新失败：GitHub 接口暂时不可用（可能触发了匿名访问限流），请稍后重试或点「手动下载」。"
    UpdateFailure.PARSE ->
        "检查更新失败：GitHub 返回的数据无法解析，请稍后重试或点「手动下载」。"
    UpdateFailure.NO_APK ->
        "最新版本没有可安装的 APK 资产，请稍后重试或点「手动下载」。"
    UpdateFailure.DOWNLOAD ->
        "下载安装包失败：请检查网络后重试，或点「手动下载」用浏览器下载。"
    UpdateFailure.UNKNOWN ->
        "检查更新失败：请稍后重试，或点「手动下载」用浏览器下载。"
}

/** 用系统浏览器打开 Releases 页面；失败时给一条短提示，不影响页面其它操作。 */
private fun openManualDownload(context: android.content.Context) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(MANUAL_DOWNLOAD_URL))
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, "没有可打开浏览器的应用", Toast.LENGTH_SHORT).show()
    }
}

/** release notes 只取前几行非空内容，避免把整段更新日志塞进状态页。 */
private fun shortNotes(notes: String): String =
    notes.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString("\n").take(300)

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
