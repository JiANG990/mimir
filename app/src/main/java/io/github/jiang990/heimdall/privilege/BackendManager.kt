package io.github.jiang990.heimdall.privilege

import android.content.Context
import io.github.jiang990.heimdall.log.LogBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/** 用户选择的后端模式（持久化在 SettingsStore）。 */
enum class BackendMode(val label: String) {
    /** 自动：Root → Shizuku → 受限 */
    AUTO("自动"),

    /** 强制 Root：没有 root 就降级为受限，但 UI 显示「待授权」而不是「受限」 */
    ROOT_ONLY("强制 Root"),

    /** 强制 Shizuku：未装/未激活则降级为受限 */
    SHIZUKU_ONLY("强制 Shizuku"),
}

/** Root 授权三态（[RootBackend.probe] 的结果）。 */
enum class RootState(val label: String) {
    /** 已授权，`id` 输出含 uid=0 */
    GRANTED("可用"),

    /** 超时或被拒，但可以重试（等用户点 KernelSU 弹窗） */
    PENDING("未授权"),

    /** 没有可用的 su / 环境不可用 */
    UNAVAILABLE("未安装"),
}

/** Shizuku 可用性。 */
enum class ShizukuState(val label: String) {
    /** Binder 可 ping 通，已激活 */
    ACTIVE("可用"),

    /** 已安装 App，但服务未激活 */
    NOT_ACTIVE("未激活"),

    /** 未安装 Shizuku */
    NOT_INSTALLED("未安装"),
}

/**
 * 后端探测与切换（design.md §5「选择策略」）。
 *
 * 探测顺序由 [BackendMode] 决定：AUTO 为 Root > Shizuku > 受限。
 * 当前后端通过 [current] 暴露给 ShellRunner / ToolRegistry，变化时 [changes] 通知 UI；
 * UI 与服务同进程，通过 [get] 拿到同一个实例（服务未运行时 UI 也能主动请求授权）。
 */
class BackendManager private constructor(private val context: Context) {

    private val _current = MutableStateFlow<PrivBackend?>(null)
    val current: StateFlow<PrivBackend?> = _current

    private val _mode = MutableStateFlow(BackendMode.AUTO)
    val mode: StateFlow<BackendMode> = _mode

    private val _detecting = MutableStateFlow(false)
    val detecting: StateFlow<Boolean> = _detecting

    private val _message = MutableStateFlow("尚未探测")
    val message: StateFlow<String> = _message

    /** 给 UI / 通知用的展示档位：Root / Shizuku / 待授权 / 受限。 */
    private val _label = MutableStateFlow("未探测")
    val label: StateFlow<String> = _label

    private val _rootState = MutableStateFlow<RootState?>(null)
    val rootState: StateFlow<RootState?> = _rootState

    private val _shizukuState = MutableStateFlow<ShizukuState?>(null)
    val shizukuState: StateFlow<ShizukuState?> = _shizukuState

    private val _changes = MutableSharedFlow<PrivBackend?>(extraBufferCapacity = 4)
    val changes: SharedFlow<PrivBackend?> = _changes

    /** 按 [mode] 重新探测全部档位；结果写入 [current] 并广播到 [changes]。 */
    suspend fun detect(mode: BackendMode = _mode.value): PrivBackend? {
        _detecting.value = true
        return try {
            _mode.value = mode
            withContext(Dispatchers.IO) {
                // 主动执行 su（首次会拉起 KernelSU 授权弹窗）
                _rootState.value = RootBackend.probe()
                _shizukuState.value = probeShizuku()
            }
            applyStates()
        } finally {
            _detecting.value = false
        }
    }

    /**
     * 「请求授权」按钮：主动跑一次 Root 探测以触发 KernelSU 弹窗，并把结果回写状态。
     * 授权成功后按当前模式重新评估后端（无需用户再手动切一次）。
     */
    suspend fun requestRootAuthorization(): RootState? {
        _detecting.value = true
        return try {
            val state = RootBackend.probe()
            _rootState.value = state
            LogBus.info("Root 授权请求结果：${state.label}")
            applyStates()
            state
        } finally {
            _detecting.value = false
        }
    }

    /** 依据缓存的档位状态计算当前后端（不重新探测）。 */
    private fun applyStates(): PrivBackend {
        val root = _rootState.value
        val shizuku = _shizukuState.value
        val (backend, label, message) = when (_mode.value) {
            BackendMode.AUTO -> when {
                root == RootState.GRANTED -> Triple(RootBackend(), "Root", "Root 已授权（uid 0）")
                shizuku == ShizukuState.ACTIVE -> Triple(
                    ShizukuBackend(),
                    "Shizuku",
                    "Shizuku 已激活，使用 uid 2000 能力",
                )

                root == RootState.PENDING -> Triple(
                    RestrictedBackend(),
                    "待授权",
                    "等待 root 授权，请在弹出的窗口点允许",
                )

                else -> Triple(
                    RestrictedBackend(),
                    "受限",
                    "未检测到可用的 Root / Shizuku，已降级为受限档",
                )
            }

            BackendMode.ROOT_ONLY -> when (root) {
                RootState.GRANTED -> Triple(RootBackend(), "Root", "强制 Root：已授权（uid 0）")
                RootState.PENDING -> Triple(
                    RestrictedBackend(),
                    "待授权",
                    "等待 root 授权，请在弹出的窗口点允许",
                )

                else -> Triple(
                    RestrictedBackend(),
                    "受限",
                    "强制 Root：未检测到可用的 su，已降级为受限档",
                )
            }

            BackendMode.SHIZUKU_ONLY -> when (shizuku) {
                ShizukuState.ACTIVE -> Triple(
                    ShizukuBackend(),
                    "Shizuku",
                    "强制 Shizuku：已激活",
                )

                else -> Triple(
                    RestrictedBackend(),
                    "受限",
                    "强制 Shizuku：Shizuku 未安装或未激活，已降级为受限档",
                )
            }
        }
        _label.value = label
        _message.value = message
        _current.value = backend
        _changes.tryEmit(backend)
        LogBus.info("特权后端探测结果：$label（$message）")
        return backend
    }

    /** Shizuku 是否激活；未安装时 pingBinder 会抛异常，按「未安装」处理。 */
    private fun probeShizuku(): ShizukuState = try {
        if (Shizuku.pingBinder()) {
            ShizukuState.ACTIVE
        } else if (ShizukuBackend.isInstalled(context)) {
            ShizukuState.NOT_ACTIVE
        } else {
            ShizukuState.NOT_INSTALLED
        }
    } catch (t: Throwable) {
        // Shizuku 未安装时没有 Provider，pingBinder 会直接抛异常
        if (ShizukuBackend.isInstalled(context)) {
            ShizukuState.NOT_ACTIVE
        } else {
            ShizukuState.NOT_INSTALLED
        }
    }

    fun shutdown() {
        _current.value = null
        _changes.tryEmit(null)
    }

    companion object {
        @Volatile
        private var instance: BackendManager? = null

        /** 进程级单例：UI 与服务共用同一个探测状态（服务未运行时 UI 也可请求授权）。 */
        fun get(context: Context): BackendManager =
            instance ?: synchronized(this) {
                instance ?: BackendManager(context.applicationContext).also { instance = it }
            }
    }
}
