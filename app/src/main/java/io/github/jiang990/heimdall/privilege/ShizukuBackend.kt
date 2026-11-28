package io.github.jiang990.heimdall.privilege

import android.content.Context
import android.content.pm.PackageManager

/**
 * Shizuku 后端 —— **M1 占位实现**（design.md §5，正式接入在 M5）。
 *
 * TODO(M5)：
 *  1. 在 app/build.gradle.kts 增加 `dev.rikka.shizuku:api` 与 `:provider`；
 *  2. Manifest 声明 `rikka.shizuku.ShizukuProvider`；
 *  3. 申请 Shizuku 权限后，用 `ShizukuBinderWrapper(SystemServiceHelper.getSystemService("activity"))`
 *     之类的 Binder 包装拿到 uid 2000 的能力；
 *  4. 用 `Shizuku.newProcess` 或 `IPackageManager` / `IActivityManager` 实现 [shell] 与各工具；
 *  5. 接入后把 [canRun] 改回 true。
 */
class ShizukuBackend : PrivBackend {

    override val level: Level = Level.SHIZUKU

    /** 目标能力集（接入后生效）；当前 [canRun] 一律 false，所以不会出现在 tools/list。 */
    override fun capabilities(): Set<Cap> = setOf(
        Cap.SHELL,
        Cap.PKG,
        Cap.FILE,
        Cap.SETTINGS,
        Cap.SCREEN,
        Cap.INPUT,
        Cap.LOGCAT,
        Cap.UI_DUMP,
        Cap.CRASH,
        Cap.PERF,
        Cap.ACTIVITY,
        Cap.MONKEY,
        Cap.NET,
        Cap.WAIT,
    )

    override fun canRun(tool: String): Boolean = false

    override suspend fun shell(cmd: String, timeoutMs: Int): ShellResult = ShellResult(
        stdout = "",
        stderr = "Shizuku 后端尚未实现（M5）；当前请使用 Root 或等待后续版本",
        exitCode = -1,
        elapsedMs = 0,
    )

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

        fun isInstalled(context: Context): Boolean = try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }
}
