package io.github.jiang990.mimir.ui

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.privilege.BackendMode
import io.github.jiang990.mimir.privilege.RootState
import io.github.jiang990.mimir.privilege.ShizukuBackend
import io.github.jiang990.mimir.privilege.ShizukuState
import io.github.jiang990.mimir.settings.GatewaySettings
import kotlinx.coroutines.launch

/**
 * 权限中心（二级页）：把本项目真正需要的授权集中到一处。
 *
 * 呈现规则：
 * - **已授予就只写「已授予」**：按钮直接显示状态并禁用，不再用小字重复一遍。
 * - **未授予才显示原因与入口**：一行红字说明缺了它会怎样，右侧给可点的按钮。
 * - 从左向右滑过屏宽 1/4 返回上一页；系统返回键也接同一个 [onBack]。
 */
@Composable
fun PermissionCenter(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { BackendManager.get(context) }
    val rootState by manager.rootState.collectAsState()
    val shizukuState by manager.shizukuState.collectAsState()
    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    val app = remember { context.applicationContext as MimirApp }
    val settings by app.settings.settings.collectAsState(initial = GatewaySettings())

    var notifyGranted by remember { mutableStateOf(notificationsEnabled(context)) }
    var batteryExempt by remember {
        mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false)
    }
    var installAllowed by remember {
        mutableStateOf(context.packageManager.canRequestPackageInstalls())
    }

    fun refresh() {
        notifyGranted = notificationsEnabled(context)
        batteryExempt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        installAllowed = context.packageManager.canRequestPackageInstalls()
    }

    BackHandler { onBack() }

    val density = LocalDensity.current
    val backThreshold = with(density) { 96.dp.toPx() }
    var dragTracker by remember { mutableFloatStateOf(0f) }

    val grantedCount = listOf(
        notifyGranted,
        batteryExempt,
        installAllowed,
        rootState == RootState.GRANTED,
        shizukuState == ShizukuState.ACTIVE,
    ).count { it }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { dragTracker = 0f },
                    onDragEnd = {
                        val triggered = dragTracker >= backThreshold
                        dragTracker = 0f
                        if (triggered) onBack()
                    },
                    onDragCancel = { dragTracker = 0f },
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        dragTracker = (dragTracker + amount).coerceAtLeast(0f)
                    },
                )
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("权限", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = if (grantedCount == 5) "全部就绪" else "已授予 $grantedCount/5",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { refresh() }) { Text("刷新") }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("系统权限", style = MaterialTheme.typography.titleMedium)
                    HorizontalDivider()

                    PermissionRow(
                        title = "通知",
                        granted = notifyGranted,
                        missingDetail = "未授予：前台服务通知不显示。",
                        actionLabel = "去授予",
                        onAction = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                )
                            }.onFailure { toast(context, it) }
                        },
                    )

                    HorizontalDivider()

                    PermissionRow(
                        title = "忽略电池优化",
                        granted = batteryExempt,
                        missingDetail = "未豁免：后台可能被冻结，外部连接会超时。",
                        actionLabel = "去豁免",
                        onAction = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }.onFailure { toast(context, it) }
                        },
                    )

                    HorizontalDivider()

                    PermissionRow(
                        title = "安装未知应用",
                        granted = installAllowed,
                        missingDetail = "未允许：OTA 下载完成后无法安装。",
                        actionLabel = "去允许",
                        onAction = { openUnknownSourcesSettings(context) },
                    )
                }
            }

            // 厂商电量策略不走 AOSP 白名单：即使已加入 doze whitelist，ColorOS 的
            // com.oplus.battery 仍会以「高耗电 + 不在最近任务」为由杀掉进程，
            // 届时网关静默失联且没有 crash 日志。这里给可操作的入口与判据。
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("后台保活（ColorOS / MIUI 等）", style = MaterialTheme.typography.titleMedium)
                    HorizontalDivider()
                    Text(
                        text = "系统自带的「高耗电清理」不看电池优化白名单。若网关偶尔失联、" +
                            "diagnose 里 run_history.previous_run_ended_cleanly=false，就是被厂商策略杀了。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "① 应用详情 → 耗电管理：允许后台运行、允许自启动\n" +
                            "② 最近任务里给 Mimir 卡片加锁\n" +
                            "③ 不要在最近任务里划掉它",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }.onFailure { toast(context, it) }
                        },
                    ) { Text("打开应用详情") }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("后端模式", style = MaterialTheme.typography.titleMedium)
                    HorizontalDivider()
                    Text(
                        text = "自动：优先 Root，其次 Shizuku；强制模式只用于排障，对应通道不可用时特权工具会直接失败。",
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
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("特权通道", style = MaterialTheme.typography.titleMedium)
                    HorizontalDivider()

                    PermissionRow(
                        title = "Root",
                        granted = rootState == RootState.GRANTED,
                        missingDetail = when (rootState) {
                            RootState.PENDING -> "等待授权：请在 root 窗口点允许。"
                            RootState.UNAVAILABLE -> "不可用：未检测到 KernelSU / Magisk。"
                            else -> "未探测：点「请求授权」触发一次。"
                        },
                        actionLabel = "请求授权",
                        onAction = {
                            scope.launch {
                                when (manager.requestRootAuthorization()) {
                                    RootState.GRANTED ->
                                        Toast.makeText(context, "Root 已授权", Toast.LENGTH_SHORT).show()
                                    RootState.PENDING ->
                                        Toast.makeText(context, "等待 root 授权，请点允许", Toast.LENGTH_LONG).show()
                                    else ->
                                        Toast.makeText(
                                            context,
                                            "未拿到 root：请确认 KernelSU / Magisk 已授权本应用",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                }
                            }
                        },
                    )

                    HorizontalDivider()

                    PermissionRow(
                        title = "Shizuku",
                        granted = shizukuState == ShizukuState.ACTIVE,
                        missingDetail = when (shizukuState) {
                            ShizukuState.NOT_ACTIVE -> "服务未激活：请打开 Shizuku 启动服务。"
                            ShizukuState.NOT_INSTALLED -> "未安装：请先安装 Shizuku。"
                            else -> "未探测。"
                        },
                        actionLabel = "打开 Shizuku",
                        onAction = {
                            val intent = context.packageManager
                                .getLaunchIntentForPackage(ShizukuBackend.SHIZUKU_PACKAGE)
                            if (intent == null) {
                                Toast.makeText(
                                    context,
                                    "未安装 Shizuku，请先从官网或应用商店安装",
                                    Toast.LENGTH_LONG,
                                ).show()
                            } else {
                                runCatching { context.startActivity(intent) }
                                    .onFailure { toast(context, it) }
                            }
                        },
                    )
                }
            }

            Text(
                text = "从左向右滑动可返回上一页。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/**
 * 一行一项：
 * - 已授予：只有标题 + 一个禁用按钮「已授予」，不重复解释
 * - 未授予：标题 + 一行红字原因 + 可点的申请按钮
 */
@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    missingDetail: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (!granted) {
                Text(
                    text = missingDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (granted) {
            Button(
                onClick = {},
                enabled = false,
                modifier = Modifier.size(width = 96.dp, height = 40.dp),
            ) { Text("已授予") }
        } else {
            OutlinedButton(
                onClick = onAction,
                modifier = Modifier.size(width = 96.dp, height = 40.dp),
            ) { Text(actionLabel) }
        }
    }
}

private fun notificationsEnabled(context: android.content.Context): Boolean =
    NotificationManagerCompat.from(context).areNotificationsEnabled()

/** 打开「安装未知应用」的系统页；部分 ROM 没有单应用页时退到列表页。 */
internal fun openUnknownSourcesSettings(context: android.content.Context) {
    val direct = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}"),
    )
    val fallback = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching { context.startActivity(fallback) }.onFailure { t -> toast(context, t) }
    }
}

private fun toast(context: android.content.Context, t: Throwable) {
    Toast.makeText(
        context,
        "无法打开设置：${t.message ?: t.javaClass.simpleName}",
        Toast.LENGTH_LONG,
    ).show()
}
