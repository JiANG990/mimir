package io.github.jiang990.mimir.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.jiang990.mimir.privilege.BackendMode
import io.github.jiang990.mimir.tools.ToolPackage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** 默认端口：与 design.md 里 Bifrost 的 18080、App MCP 的 18100 错开，便于共存。 */
const val DEFAULT_GATEWAY_PORT: Int = 8848

/** 允许配置的端口范围（1024 以下需要 root 才能绑定）。 */
const val MIN_GATEWAY_PORT: Int = 1024
const val MAX_GATEWAY_PORT: Int = 65535

/** 端口是否合法；UI 与设置层共用，避免静默回退。 */
fun isValidGatewayPort(port: Int): Boolean = port in MIN_GATEWAY_PORT..MAX_GATEWAY_PORT

/** 设置与令牌共用一个 DataStore 文件，避免同文件多实例异常。 */
private val Context.mcpdDataStore: DataStore<Preferences> by preferencesDataStore(name = "mimir")

/**
 * 网关设置快照。全部带默认值，首次启动无需写入也能正常工作。
 */
data class GatewaySettings(
    /** false = 仅本机（127.0.0.1）；true = 局域网（0.0.0.0） */
    val bindLan: Boolean = false,
    val port: Int = DEFAULT_GATEWAY_PORT,
    /** 仅 CIDR；空表示「只允许回环」（局域网模式下显示黄条提示） */
    val subnets: List<String> = emptyList(),
    /** 回环地址是否免白名单检查（design.md §4.1 默认免检） */
    val allowLoopback: Boolean = true,
    // 默认开核心 + 开发 + 三层补充：不开 dev/apps 时「装、跑、看、点」闭环是断的；
    // debug 包含 monkey（会乱点、可能触发付费），保持默认关闭，需要时在能力页单独勾。
    val enabledPackages: Set<ToolPackage> = setOf(ToolPackage.CORE, ToolPackage.DEV, ToolPackage.APPS),
    /** 仅用于 BootReceiver：上次退出时网关是否处于运行中 */
    val lastRunning: Boolean = false,
    /** 特权后端模式（自动 / 强制 Root / 强制 Shizuku） */
    val backendMode: BackendMode = BackendMode.AUTO,
    /** 检查到新版本后自动下载（默认开）；是否自动安装由 silentInstall 决定 */
    val autoUpdate: Boolean = true,
    /**
     * 静默安装（默认关）。
     *
     * 开启后安装不经过系统安装器、也不经过审批令牌，等于把「替换整个应用」这条路径
     * 移出审批体系。默认必须关，只能由用户在界面上显式打开。
     */
    val silentInstall: Boolean = false,
    /**
     * 计划授权（plan 工具）开关（默认关）。
     *
     * 打开后 AI 可以把多条敏感操作合成一份清单，整份批准一次、逐条执行，
     * 逐步审批被跳过；执行前仍做完整前置检查与参数指纹绑定，首个失败即中止。
     */
    val planEnabled: Boolean = false,
)

class SettingsStore(context: Context) {

    private val appContext = context.applicationContext

    /** TokenStore 需要复用同一个 DataStore 实例。 */
    internal val dataStore: DataStore<Preferences> = appContext.mcpdDataStore

    val settings: Flow<GatewaySettings> = dataStore.data.map { prefs -> prefs.toSettings() }

    suspend fun snapshot(): GatewaySettings = settings.first()

    suspend fun setBindLan(value: Boolean) = dataStore.edit { it[KEY_BIND_LAN] = value }

    /** @throws IllegalArgumentException 端口越界（不静默回退到默认值） */
    suspend fun setPort(port: Int) {
        require(isValidGatewayPort(port)) { "端口需在 $MIN_GATEWAY_PORT–$MAX_GATEWAY_PORT 之间" }
        dataStore.edit { it[KEY_PORT] = port }
    }

    /** @param subnets 已归一化、已去重、已截断到 16 条的 CIDR 列表 */
    suspend fun setSubnets(subnets: List<String>) =
        dataStore.edit { it[KEY_SUBNETS] = subnets.take(16).toSet() }

    suspend fun setAllowLoopback(value: Boolean) =
        dataStore.edit { it[KEY_LOOPBACK] = value }

    suspend fun setEnabledPackages(packages: Set<ToolPackage>) =
        dataStore.edit { prefs -> prefs[KEY_PACKAGES] = packages.map { it.name }.toSet() }

    suspend fun setLastRunning(value: Boolean) =
        dataStore.edit { it[KEY_LAST_RUNNING] = value }

    /** 后端模式；变化由 GatewayService 监听并触发重新探测。 */
    suspend fun setBackendMode(mode: BackendMode) =
        dataStore.edit { it[KEY_BACKEND_MODE] = mode.name }

    suspend fun setAutoUpdate(value: Boolean) =
        dataStore.edit { it[KEY_AUTO_UPDATE] = value }

    suspend fun setSilentInstall(value: Boolean) =
        dataStore.edit { it[KEY_SILENT_INSTALL] = value }

    /** 计划授权开关；变化不影响已是运行中的网关（工具每次调用时读取）。 */
    suspend fun setPlanEnabled(value: Boolean) =
        dataStore.edit { it[KEY_PLAN_ENABLED] = value }

    private fun Preferences.toSettings(): GatewaySettings {
        val packages = this[KEY_PACKAGES]
            ?.mapNotNull { name -> runCatching { ToolPackage.valueOf(name) }.getOrNull() }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: setOf(ToolPackage.CORE, ToolPackage.DEV, ToolPackage.APPS)
        return GatewaySettings(
            bindLan = this[KEY_BIND_LAN] ?: false,
            port = (this[KEY_PORT] ?: DEFAULT_GATEWAY_PORT).coerceIn(MIN_GATEWAY_PORT, MAX_GATEWAY_PORT),
            subnets = (this[KEY_SUBNETS] ?: emptySet()).sorted(),
            allowLoopback = this[KEY_LOOPBACK] ?: true,
            enabledPackages = packages,
            lastRunning = this[KEY_LAST_RUNNING] ?: false,
            backendMode = this[KEY_BACKEND_MODE]
                ?.let { name -> runCatching { BackendMode.valueOf(name) }.getOrNull() }
                ?: BackendMode.AUTO,
            autoUpdate = this[KEY_AUTO_UPDATE] ?: true,
            silentInstall = this[KEY_SILENT_INSTALL] ?: false,
            planEnabled = this[KEY_PLAN_ENABLED] ?: false,
        )
    }

    private companion object {
        val KEY_BIND_LAN = booleanPreferencesKey("bind_lan")
        val KEY_PORT = intPreferencesKey("port")
        val KEY_SUBNETS = stringSetPreferencesKey("subnets")
        val KEY_LOOPBACK = booleanPreferencesKey("allow_loopback")
        val KEY_PACKAGES = stringSetPreferencesKey("enabled_packages")
        val KEY_LAST_RUNNING = booleanPreferencesKey("last_running")
        val KEY_BACKEND_MODE = stringPreferencesKey("backend_mode")
        val KEY_AUTO_UPDATE = booleanPreferencesKey("auto_update")
        val KEY_SILENT_INSTALL = booleanPreferencesKey("silent_install")
        val KEY_PLAN_ENABLED = booleanPreferencesKey("plan_enabled")
    }
}
