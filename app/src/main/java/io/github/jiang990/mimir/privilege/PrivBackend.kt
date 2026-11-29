package io.github.jiang990.mimir.privilege

/**
 * 特权档位，优先级 ROOT > SHIZUKU > RESTRICTED（design.md §5）。
 *
 * 没有 ADB 档：`adb forward` 之类的动作需要主机侧 adb server，设备本机无法提供，
 * 该计划已废弃；`forward` 工具改为设备侧 socat 代理，跑在现有后端之上。
 */
enum class Level(val label: String) {
    ROOT("Root"),
    SHIZUKU("Shizuku"),
    RESTRICTED("受限"),
}

/**
 * 后端能力标签。工具声明自己需要的 cap，[io.github.jiang990.mimir.tools.ToolRegistry]
 * 会据此从 `tools/list` 中剔除当前后端跑不了的工具。
 */
enum class Cap {
    SHELL,
    ROOT_SHELL,
    PKG,
    FILE,
    SETTINGS,
    SCREEN,
    INPUT,
    LOGCAT,
    CLIPBOARD,
    ENV,
    DOWNLOAD,
    JOB,
    APP_INFO,
    FORWARD,
    UI_DUMP,
    CRASH,
    PERF,
    ACTIVITY,
    MONKEY,
    NET,
    WAIT,
    MCP_APPS,
}

data class ShellResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val elapsedMs: Long,
    val timedOut: Boolean = false,
    /** 通道被占用（上一条命令仍卡在不可中断的调用里），本次没有执行 */
    val busy: Boolean = false,
)

/**
 * 「怎么执行」与「执行什么」解耦（design.md §5）。
 */
interface PrivBackend {
    val level: Level

    fun capabilities(): Set<Cap>

    suspend fun shell(cmd: String, timeoutMs: Int): ShellResult

    /**
     * 后端自身的额外限制。常规能力过滤由 ToolRegistry 依据 [capabilities] 完成；
     * 目前只有占位中的 Shizuku 后端需要一律返回 false。
     */
    fun canRun(tool: String): Boolean = true
}
