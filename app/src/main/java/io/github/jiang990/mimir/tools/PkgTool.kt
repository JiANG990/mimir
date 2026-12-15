package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.privilege.ShellResult
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * `pkg_manage`（core / dangerous）——应用包管理（design.md §6.4 + §0.1 扩展）。
 *
 * 只读的 `list` 已拆到独立工具 `pkg_list`；本工具只做会改变设备状态的五种操作：
 * `install`（本地 `apk_path` 或远程 `url`，远程先下载到 `cacheDir`）、`uninstall`、
 * `stop`、`disable`、`enable`。`clear=true` 时额外执行一次 `pm clear` 擦除应用数据，
 * 因此整个工具标 `destructive=true`。
 *
 * 所有特权动作统一经 [ToolContext.shell]，不直接调用进程 API；危险操作
 * （uninstall/disable/clear）在返回 JSON 的 `commands` 字段回显实际命令，便于审计。
 */
object PkgTool : MimirTool {

    override val name: String = "pkg_manage"
    override val description: String =
        "应用包管理（会改变设备状态）：安装 APK（本地路径或 URL）、卸载、停止、禁用、启用；clear=true 会擦除应用数据"
    override val shortDescription: String = "安装、卸载、启停、禁用应用或清除数据"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.PKG)

    override val destructive: Boolean = true

    /** 允许 `clear=true` 的 op；其它 op 带 clear 直接报错，不静默忽略。 */
    private val CLEAR_ALLOWED_OPS = setOf("uninstall", "stop", "disable")

    /** ColorOS 预装被卸载后残留的目录前缀。 */
    private const val DEL_APP_PREFIX = "/my_stock/del-app/"

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（install|uninstall|stop|disable|enable）"
        if (op !in setOf("install", "uninstall", "stop", "disable", "enable")) {
            return "op 非法：$op（可选 install|uninstall|stop|disable|enable）"
        }
        // clear_logcat 只对 install 有意义；其它 op 传了就明确报错，不静默忽略。
        if (args.containsKey("clear_logcat")) {
            if (op != "install") return "op=$op 不支持 clear_logcat，只有 install 可用"
            if (args.booleanOrNull("clear_logcat") == null) {
                return "clear_logcat 需为布尔值（true/false）"
            }
        }
        // 包名会进审批 action 与 shell 命令，所有 op 的 package 都先过统一字符集校验：
        // 分号、$、反引号、换行、斜杠、../ 之类的注入载荷在这里就被拒绝，
        // 而不是带着它们签发批准令牌。install 允许不带 package（用 apk_path / url），
        // 但一旦提供也必须合法。
        val pkgName = args.stringOrNull("package")?.trim()
        if (!pkgName.isNullOrEmpty()) {
            PackageNames.validate(pkgName)?.let { return "invalid_arguments: $it" }
        }
        when (op) {
            "install" -> {
                val apk = args.stringOrNull("apk_path")?.trim()
                val url = args.stringOrNull("url")?.trim()
                if (apk.isNullOrBlank() && url.isNullOrBlank()) {
                    return "op=install 需要 apk_path 或 url"
                }
                if (!apk.isNullOrBlank()) {
                    if (!apk.startsWith("/")) {
                        return "invalid_arguments: apk_path 必须是绝对路径（当前 $apk）；" +
                            "相对路径不会按工作目录解析，未签发批准令牌"
                    }
                    if (!java.io.File(apk).exists()) {
                        return "APK 不存在：$apk（未签发批准令牌）"
                    }
                }
            }
            else -> {
                if (pkgName.isNullOrBlank()) return "op=$op 需要参数 package"
            }
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "操作类型（list 已移到独立工具 pkg_list）")
                put("enum", buildJsonArray {
                    listOf("install", "uninstall", "stop", "disable", "enable").forEach {
                        add(JsonPrimitive(it))
                    }
                })
            }
            putJsonObject("package") {
                put("type", "string")
                put("description", "应用包名；uninstall/stop/disable/enable 必填")
            }
            putJsonObject("apk_path") {
                put("type", "string")
                put("description", "本地 APK 绝对路径；install 时与 url 二选一")
            }
            putJsonObject("url") {
                put("type", "string")
                put("description", "APK 下载地址（http/https）；install 时与 apk_path 二选一")
            }
            putJsonObject("clear") {
                put("type", "boolean")
                put("description", "仅 uninstall/stop/disable 可用：为 true 时追加 pm clear，擦除应用数据（不可恢复）")
                put("default", false)
            }
            putJsonObject("clear_logcat") {
                put("type", "boolean")
                put(
                    "description",
                    "仅 install 可用：默认 false；为 true 时在安装成功后执行一次 logcat -c，" +
                        "清空全局 logcat buffer（含其他 App 的日志）。清理失败不影响安装结果",
                )
                put("default", false)
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "单条命令超时毫秒，默认 15000，上限 30000")
                put("minimum", 100)
                put("maximum", ShellRunner.MAX_TIMEOUT_MS)
                put("default", ShellRunner.DEFAULT_TIMEOUT_MS)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return ToolResult.error("缺少参数 op")
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)
        val pkgName = args.stringOrNull("package")?.trim().orEmpty()
        val clear = args.booleanOrNull("clear") ?: false

        // clear 只对会重置数据的三个 op 有意义；其它 op 一律报错，不静默忽略。
        if (clear && op !in CLEAR_ALLOWED_OPS) {
            return ToolResult.error("op=$op 不支持 clear，只有 uninstall/stop/disable 可以清数据")
        }

        return when (op) {
            "install" -> install(ctx, args, timeoutMs)
            "uninstall" -> {
                if (!isValidPackage(pkgName)) return ToolResult.error("缺少或非法参数 package")
                val cmds = mutableListOf("pm uninstall ${quote(pkgName)}")
                if (clear) cmds += "pm clear ${quote(pkgName)}"
                val remnant = apkPathOf(ctx, pkgName)?.startsWith(DEL_APP_PREFIX) == true
                runCommands(
                    ctx = ctx,
                    op = op,
                    commands = cmds,
                    timeoutMs = timeoutMs,
                    extraNote = if (remnant) {
                        "这是 del-app 残留（APK 在 $DEL_APP_PREFIX 下），pm uninstall 只会让它回到该残留状态，不是真删除"
                    } else {
                        null
                    },
                    extraFields = if (remnant) mapOf("del_app_remnant" to true) else emptyMap(),
                )
            }
            "stop" -> {
                if (!isValidPackage(pkgName)) return ToolResult.error("缺少或非法参数 package")
                val cmds = mutableListOf("am force-stop ${quote(pkgName)}")
                if (clear) cmds += "pm clear ${quote(pkgName)}"
                runCommands(ctx, op, cmds, timeoutMs)
            }
            "disable" -> {
                if (!isValidPackage(pkgName)) return ToolResult.error("缺少或非法参数 package")
                val cmds = mutableListOf("pm disable-user --user 0 ${quote(pkgName)}")
                if (clear) cmds += "pm clear ${quote(pkgName)}"
                runCommands(ctx, op, cmds, timeoutMs)
            }
            "enable" -> {
                if (!isValidPackage(pkgName)) return ToolResult.error("缺少或非法参数 package")
                runCommands(ctx, op, listOf("pm enable ${quote(pkgName)}"), timeoutMs)
            }
            "list" -> ToolResult.error("list 已拆成独立工具 pkg_list（只读，无需特权）")
            else -> ToolResult.error("未知 op：$op（支持 install/uninstall/stop/disable/enable）")
        }
    }

    /** 读目标包的 APK 路径；读不到（包不存在/权限不足）返回 null，不影响命令执行。 */
    private fun apkPathOf(ctx: ToolContext, pkgName: String): String? = try {
        ctx.appContext.packageManager.getPackageInfo(pkgName, 0)?.applicationInfo?.sourceDir
    } catch (t: Throwable) {
        null
    }

    private suspend fun install(ctx: ToolContext, args: JsonObject, timeoutMs: Int): ToolResult {
        val apkPath = args.stringOrNull("apk_path")?.trim().orEmpty()
        val url = args.stringOrNull("url")?.trim().orEmpty()
        if (apkPath.isEmpty() && url.isEmpty()) {
            return ToolResult.error("缺少参数 apk_path 或 url")
        }
        if (apkPath.isNotEmpty() && url.isNotEmpty()) {
            return ToolResult.error("apk_path 与 url 只能二选一")
        }

        val remote = url.isNotEmpty()
        val localPath = if (remote) {
            val downloaded = downloadToCache(ctx, url)
            if (downloaded.isError) return downloaded
            downloaded.text
        } else {
            if (!apkPath.startsWith("/")) return ToolResult.error("apk_path 必须是绝对路径")
            apkPath
        }

        val command = if (ctx.backend.level == Level.ROOT) {
            "pm install -r ${quote(localPath)}"
        } else {
            "cmd package install -r ${quote(localPath)}"
        }
        val result = ctx.shell.run(command, timeoutMs)
        val success = succeeded(result)
        val clearLogcat = args.booleanOrNull("clear_logcat") == true

        // 清 logcat 是安装成功后的可选收尾：install 失败就不清；清理失败也不否定安装结果，
        // 只用独立字段如实汇报，避免「装成功了却因为没有 logcat 权限而报整体失败」。
        var logcatCleared = false
        var logcatError: String? = null
        if (clearLogcat && success) {
            val cleared = ctx.shell.run("logcat -c", timeoutMs)
            logcatCleared = !cleared.timedOut && cleared.exitCode == 0
            if (!logcatCleared) {
                logcatError = cleared.stderr.trim().ifBlank {
                    if (cleared.timedOut) {
                        "logcat -c 超时（${timeoutMs}ms）"
                    } else {
                        "logcat -c 退出码 ${cleared.exitCode}"
                    }
                }
            }
        }
        val note = when {
            !clearLogcat -> null
            !success -> "安装失败，未清理 logcat buffer"
            logcatCleared -> "已清理全局 logcat buffer（含其他 App 的日志）"
            else -> "安装成功，但清理 logcat buffer 失败：$logcatError"
        }

        val text = buildJsonObject {
            put("op", "install")
            put("command", command)
            if (remote) put("downloaded_path", localPath)
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("exit_code", result.exitCode)
            put("elapsed_ms", result.elapsedMs)
            put("timed_out", result.timedOut)
            put("success", success)
            if (clearLogcat) {
                put("logcat_cleared", logcatCleared)
                if (logcatError != null) put("logcat_clear_error", logcatError)
            }
            note?.let { put("note", it) }
        }.toString()
        return ToolResult(text, isError = !success)
    }

    /** 下载 APK 到 `cacheDir`，返回本地绝对路径；失败返回 [ToolResult.error]。 */
    private suspend fun downloadToCache(ctx: ToolContext, url: String): ToolResult = withContext(Dispatchers.IO) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return@withContext ToolResult.error("url 只支持 http/https")
        }
        val target = File(ctx.appContext.cacheDir, "apk-${System.currentTimeMillis()}.apk")
        var connection: HttpURLConnection? = null
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }
            connection = conn
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext ToolResult.error("下载失败：HTTP $code")
            }
            conn.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.length() <= 0L) {
                target.delete()
                return@withContext ToolResult.error("下载失败：文件为空")
            }
            ToolResult.ok(target.absolutePath)
        } catch (t: Throwable) {
            target.delete()
            ToolResult.error("下载 APK 失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            connection?.disconnect()
        }
    }

    /** 顺序执行多条命令；任一失败即停止并返回已执行部分。 */
    private suspend fun runCommands(
        ctx: ToolContext,
        op: String,
        commands: List<String>,
        timeoutMs: Int,
        extraNote: String? = null,
        extraFields: Map<String, Boolean> = emptyMap(),
    ): ToolResult {
        val executed = mutableListOf<String>()
        val outputs = mutableListOf<JsonObject>()
        var failed = false

        for (command in commands) {
            executed += command
            val result = ctx.shell.run(command, timeoutMs)
            val ok = succeeded(result)
            outputs += buildJsonObject {
                put("command", command)
                put("stdout", result.stdout)
                put("stderr", result.stderr)
                put("exit_code", result.exitCode)
                put("elapsed_ms", result.elapsedMs)
                put("ok", ok)
            }
            if (!ok) {
                failed = true
                break
            }
        }

        val text = buildJsonObject {
            put("op", op)
            put("commands", buildJsonArray { executed.forEach { add(JsonPrimitive(it)) } })
            put("results", buildJsonArray { outputs.forEach { add(it) } })
            put("success", !failed)
            extraFields.forEach { (key, value) -> put(key, value) }
            extraNote?.let { put("note", it) }
        }.toString()
        return ToolResult(text, isError = failed)
    }

    /**
     * `pm` / `am` 的成功判定：非零退出、超时、Failure/Error/Exception 都算失败。
     *
     * 失败的操作会由 ToolRegistry 丢弃执行前落下的撤销点；如果这里把失败误判成功，
     * undo list 里就会留下一条与设备实际状态脱节的记录（riderMode 报告的形态）。
     */
    private fun succeeded(result: ShellResult): Boolean =
        !result.timedOut && result.exitCode == 0 &&
            !result.stdout.contains("Failure") && !result.stderr.contains("Failure") &&
            !result.stderr.contains("Error") && !result.stderr.contains("Exception")

    private fun isValidPackage(value: String): Boolean =
        value.isNotEmpty() && PackageNames.validate(value) == null

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
