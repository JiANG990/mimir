package io.github.jiang990.mimir.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.privilege.RootState
import io.github.jiang990.mimir.privilege.ShizukuBackend
import io.github.jiang990.mimir.privilege.ShizukuState
import io.github.jiang990.mimir.update.UpdateInstaller
import kotlinx.coroutines.launch

/**
 * 权限中心（二级页）：把本项目真正需要的授权集中到一处，逐项显示状态并给出申请入口。
 *
 * 设计原则：
 * - **一项一行，状态先行**：先说「已授予 / 未授予」，再给按钮，不让用户自己猜哪里挡住了。
 * - **不申请用不到的权限**：文件读写走特权通道，不需要 MANAGE_EXTERNAL_STORAGE；
 *   前台服务、开机自启、局域网监听都是安装即授，只展示状态，不放按钮。
 * - **一键重查**：从系统设置返回后点「刷新」，状态立即同步。
 */
@Composable
fun PermissionCenter(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { BackendManager.get(context) }
    val rootState by manager.rootState.collectAsState()
    val shizukuState by manager.shizukuState.collectAsState()

    val powerManager = remember { context.getSystemService(PowerManager::class.java) }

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

    val grantedCount = listOf(
        notifyGranted,
        batteryExempt,
        installAllowed,
        rootState == RootState.GRANTED,
        shizukuState == ShizukuState.ACTIVE,
    ).count { it }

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
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text("权限", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = if (grantedCount == 5) "全部就绪（5/5）" else "已授予 $grantedCount/5，未授予的项会限制对应能力",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (grantedCount == 5) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { refresh() }) { Text("刷新") }
                TextButton(onClick = onBack) { Text("返回") }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("系统权限", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()

                PermissionRow(
                    title = "通知",
                    detail = if (notifyGranted) {
                        "已授予：前台服务通知与升级提示可见。"
                    } else {
                        "未授予：前台服务通知不显示，服务仍运行但你看不到状态。"
                    },
                    granted = notifyGranted,
                    actionLabel = "去授予",
                    onAction = {
                        // Android 13+ 由运行时弹窗申请；更低版本只能进通知设置
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                )
                            }.onFailure { toast(context, it) }
                        } else {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                )
                            }.onFailure { toast(context, it) }
                        }
                    },
                )

                HorizontalDivider()

                PermissionRow(
                    title = "忽略电池优化",
                    detail = if (batteryExempt) {
                        "已豁免：切到后台后网关更不容易被冻结。"
                    } else {
                        "未豁免：后台一段时间后系统可能冻结进程，外部连接会超时。"
                    },
                    granted = batteryExempt,
                    actionLabel = if (batteryExempt) "查看设置" else "去豁免",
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
                    detail = if (installAllowed) {
                        "已允许：应用内升级可以直接拉起系统安装器。"
                    } else {
                        "未允许：OTA 下载完成后无法安装，会停在这一步。"
                    },
                    granted = installAllowed,
                    actionLabel = if (installAllowed) "查看设置" else "去允许",
                    onAction = { openUnknownSourcesSettings(context) },
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("特权通道", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Text(
                    text = "至少需要其中一条：Root 或 Shizuku。两条都不可用时，网关只能提供只读且受限的能力。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                PermissionRow(
                    title = "Root",
                    detail = rootDetail(rootState),
                    granted = rootState == RootState.GRANTED,
                    actionLabel = if (rootState == RootState.GRANTED) "已授权" else "请求授权",
                    onAction = {
                        scope.launch {
                            when (manager.requestRootAuthorization()) {
                                RootState.GRANTED ->
                                    Toast.makeText(context, "Root 已授权", Toast.LENGTH_SHORT).show()
                                RootState.PENDING ->
                                    Toast.makeText(
                                        context,
                                        "等待 root 授权，请在弹出的窗口点允许",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                else ->
                                    Toast.makeText(
                                        context,
                                        "未拿到 root：请确认 KernelSU / Magisk 已授予本应用权限",
                                        Toast.LENGTH_LONG,
                                    ).show()
                            }
                        }
                    },
                )

                HorizontalDivider()

                PermissionRow(
                    title = "Shizuku",
                    detail = shizukuDetail(shizukuState),
                    granted = shizukuState == ShizukuState.ACTIVE,
                    actionLabel = if (shizukuState == ShizukuState.ACTIVE) "已激活" else "打开 Shizuku",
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
                            runCatching { context.startActivity(intent) }.onFailure { toast(context, it) }
                        }
                    },
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("安装即授予", style = MaterialTheme.typography.titleMedium)
                HorizontalDivider()
                Text(
                    text = "以下权限在安装时自动获得，无需手动申请；列出来是为了让整机能力来源可追溯。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MetricLikeLine("前台服务", "specialUse 常驻，用于后台保持网关")
                MetricLikeLine("开机自启", "BOOT_COMPLETED，仅在开关上次为运行中时恢复")
                MetricLikeLine("局域网监听", "INTERNET / ACCESS_NETWORK_STATE")
                MetricLikeLine("文件读写", "走特权通道（Root / Shizuku），不申请全盘存储权限")
                MetricLikeLine("安装包更新", "REQUEST_INSTALL_PACKAGES 已声明，需你在上面单独允许")
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = if (granted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
        }
        OutlinedButton(onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
private fun MetricLikeLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(text = value, style = MaterialTheme.typography.bodySmall)
    }
}

private fun notificationsEnabled(context: android.content.Context): Boolean {
    val nm = androidx.core.app.NotificationManagerCompat.from(context)
    return nm.areNotificationsEnabled()
}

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

private fun rootDetail(state: RootState?): String = when (state) {
    RootState.GRANTED -> "已授权（uid 0）：可执行 shell / file / 包管理等特权操作。"
    RootState.PENDING -> "等待授权：请在弹出的 root 管理窗口点允许。"
    RootState.UNAVAILABLE -> "不可用：未检测到 KernelSU / Magisk，或本应用未获授权。"
    null -> "未探测：点「请求授权」触发一次探测。"
}

private fun shizukuDetail(state: ShizukuState?): String = when (state) {
    ShizukuState.ACTIVE -> "已激活：可通过 Shizuku 执行特权操作。"
    ShizukuState.NOT_ACTIVE -> "已安装但服务未激活：请打开 Shizuku 启动服务，并允许本应用。"
    ShizukuState.NOT_INSTALLED -> "未安装 Shizuku：可从应用商店或官网安装。"
    null -> "未探测。"
}

private fun toast(context: android.content.Context, t: Throwable) {
    Toast.makeText(
        context,
        "无法打开设置：${t.message ?: t.javaClass.simpleName}",
        Toast.LENGTH_LONG,
    ).show()
}
