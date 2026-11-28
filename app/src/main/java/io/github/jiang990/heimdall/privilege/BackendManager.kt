package io.github.jiang990.heimdall.privilege

import android.content.Context
import io.github.jiang990.heimdall.log.LogBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * 后端探测与切换（design.md §5「选择策略」）。
 *
 * M1 的探测顺序固定为 Root > Shizuku > 受限；ADB 档在 M6 接入。
 * 当前后端通过 [current] 暴露给 ShellRunner / ToolRegistry，变化时 [changes] 通知 UI。
 */
class BackendManager(private val context: Context) {

    private val _current = MutableStateFlow<PrivBackend?>(null)
    val current: StateFlow<PrivBackend?> = _current

    private val _detecting = MutableStateFlow(false)
    val detecting: StateFlow<Boolean> = _detecting

    private val _message = MutableStateFlow("尚未探测")
    val message: StateFlow<String> = _message

    private val _changes = MutableSharedFlow<PrivBackend?>(extraBufferCapacity = 4)
    val changes: SharedFlow<PrivBackend?> = _changes

    /** 触发一次完整探测；结果同时写入 [current] 并广播到 [changes]。 */
    suspend fun detect(): PrivBackend? {
        _detecting.value = true
        return try {
            val backend = withContext(Dispatchers.IO) {
                when {
                    RootBackend.probe() -> {
                        _message.value = "Root 已授权（uid 0）"
                        RootBackend()
                    }

                    ShizukuBackend.isInstalled(context) -> {
                        _message.value = "检测到 Shizuku（M5 接入，当前无可用特权工具）"
                        ShizukuBackend()
                    }

                    else -> {
                        _message.value = "未检测到 Root / Shizuku，已降级为受限档"
                        RestrictedBackend()
                    }
                }
            }
            _current.value = backend
            _changes.tryEmit(backend)
            LogBus.info("特权后端探测结果：${backend.level.label}（${_message.value}）")
            backend
        } finally {
            _detecting.value = false
        }
    }

    fun shutdown() {
        _current.value = null
        _changes.tryEmit(null)
    }
}
