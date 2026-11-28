package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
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
 * `pkg`（core / sensitive）——应用包管理（design.md §6.4 + §0.1 扩展）。
 *
 * `list` 读第三方包与 APK 路径；`install` 支持本地 `apk_path` 与远程 `url`
 * （先下载到 `cacheDir` 再交给 `pm install`）；`uninstall`/`stop`/`disable`/
 * `enable` 走对应的 `pm`/`am` 命令。`clear=true` 时追加一次 `pm clear`。
 *
 * 所有特权动作统一经 [ToolContext.shell]，不直接调用进程 API；危险操作
 * （uninstall/disable/clear）在返回 JSON 的 `commands` 字段回显实际命令，便于审计。
 */
object PkgTool : MimirTool {

    override val name: String = "pkg"
    override val description: String = "应用包管理：列出已装应用、安装 APK（本地路径或 URL）、卸载、停止、禁用、启用"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.PKG)

    /** 包名白名单：避免参数拼进 shell 时被注入。 */
    private val PACKAGE_PATTERN = Regex("^[A-Za-z0-9_][A-Za-z0-9_.]*$")

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "操作类型")
                put("enum", buildJsonArray {
                    listOf("list", "install", "uninstall", "stop", "disable", "enable").forEach {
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
                put("description", "为 true 时在 uninstall/stop/disable 之后追加 pm clear，重置应用数据")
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

        return when (op) {
            "list" -> list(ctx, timeoutMs)
            "install" -> install(ctx, args, timeoutMs)
            "uninstall" -> {
                if (!isValidPackage(pkgName)) return ToolResult.error("缺少或非法参数 package")
                val cmds = mutableListOf("pm uninstall ${quote(pkgName)}")
                if (clear) cmds += "pm clear ${quote(pkgName)}"
                runCommands(ctx, op, cmds, timeoutMs)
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
            else -> ToolResult.error("未知 op：$op（支持 list/install/uninstall/stop/disable/enable）")
        }
    }

    /** `pm list packages -3 -f` 输出 `package:/data/app/.../base.apk=com.example`。 */
    private suspend fun list(ctx: ToolContext, timeoutMs: Int): ToolResult {
        val result = ctx.shell.run("pm list packages -3 -f", timeoutMs)
        if (result.timedOut) return ToolResult.error("列包超时（${timeoutMs}ms）")
        if (result.exitCode != 0) {
            return ToolResult.error("列包失败：${result.stderr.ifBlank { "exit=${result.exitCode}" }}")
        }
        val entries = result.stdout.lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("package:")) return@mapNotNull null
            val body = trimmed.removePrefix("package:")
            val eq = body.lastIndexOf('=')
            if (eq <= 0) null else buildJsonObject {
                put("package", body.substring(eq + 1))
                put("apk_path", body.substring(0, eq))
            }
        }.toList()

        val text = buildJsonObject {
            put("op", "list")
            put("count", entries.size)
            put("packages", buildJsonArray { entries.forEach { add(it) } })
        }.toString()
        return ToolResult.ok(text)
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
        val success = !result.timedOut && result.exitCode == 0 &&
            !result.stdout.contains("Failure") && !result.stderr.contains("Failure")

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
    ): ToolResult {
        val executed = mutableListOf<String>()
        val outputs = mutableListOf<JsonObject>()
        var failed = false

        for (command in commands) {
            executed += command
            val result = ctx.shell.run(command, timeoutMs)
            val ok = !result.timedOut && result.exitCode == 0 &&
                !result.stdout.contains("Failure") && !result.stderr.contains("Failure")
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
        }.toString()
        return ToolResult(text, isError = failed)
    }

    private fun isValidPackage(value: String): Boolean =
        value.isNotEmpty() && PACKAGE_PATTERN.matches(value)

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
