package io.github.jiang990.mimir.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 静默安装的结果：已装、需要用户介入（回落到系统安装器）、或失败。 */
sealed class InstallOutcome {
    /** 特权通道执行 pm install 成功 */
    data object InstalledSilently : InstallOutcome()

    /** 当前没有可用的特权后端，或后端不支持 shell；调用方应回落到 [UpdateInstaller.install] */
    data object NeedsUser : InstallOutcome()

    /** 复制安装包或 pm install 失败；[reason] 已截断，可直接展示 */
    data class Failed(val reason: String) : InstallOutcome()
}

/**
 * 下载 APK 并拉起系统安装器。
 *
 * 下载走应用私有缓存 `cacheDir/update/`，该目录是 FileProvider 唯一暴露的子目录；
 * 先写 `.part`，大小校验通过后再原子重命名，任何失败都会清掉残留文件。
 */
object UpdateInstaller {

    private const val TIMEOUT_MS = 10_000
    private const val AUTHORITY_SUFFIX = ".update"
    private const val MIME_APK = "application/vnd.android.package-archive"
    private const val USER_AGENT = "mimir-android-updater"
    private const val BUFFER_SIZE = 64 * 1024

    /**
     * 下载 [info] 指向的 APK。
     *
     * @param onProgress 0..1 的进度回调；在 IO 线程触发
     * @return 下载完成的 APK 文件
     * @throws IOException 网络失败、大小校验失败、落盘失败
     */
    suspend fun download(info: UpdateInfo, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        if (info.apkUrl.isBlank()) throw IOException("更新包下载地址为空")

        val cacheRoot = MimirApp.instance.cacheDir
        val updateDir = File(cacheRoot, "update")
        if (!updateDir.exists() && !updateDir.mkdirs()) {
            throw IOException("无法创建更新缓存目录：${updateDir.absolutePath}")
        }
        val target = File(updateDir, "mimir-${info.versionCode}.apk")
        val part = File(updateDir, target.name + ".part")
        if (part.exists()) part.delete()

        val connection = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/octet-stream")
            instanceFollowRedirects = true
        }

        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                throw IOException("下载 APK 失败：HTTP $status")
            }

            val expected = info.apkSizeBytes
            val contentLength = connection.contentLengthLong
            if (expected > 0 && contentLength > 0 && contentLength != expected) {
                throw IOException("APK 大小校验失败：服务端声明 $contentLength 字节，Release 记录 $expected 字节")
            }

            var copied = 0L
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (expected > 0) {
                            onProgress((copied.toFloat() / expected).coerceIn(0f, 1f))
                        }
                    }
                    output.flush()
                }
            }

            if (expected > 0 && copied != expected) {
                throw IOException("APK 大小校验失败：期望 $expected 字节，实际下载 $copied 字节")
            }
            if (target.exists() && !target.delete()) {
                throw IOException("无法覆盖旧的更新包：${target.absolutePath}")
            }
            if (!part.renameTo(target)) {
                throw IOException("更新包重命名失败：${part.absolutePath}")
            }
            onProgress(1f)
            target
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            throw IOException("下载 APK 失败：${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            connection.disconnect()
            if (part.exists()) part.delete()
        }
    }

    /**
     * 尝试用当前特权后端（Root / Shizuku）静默安装。
     *
     * 流程：APK 复制到 `/data/local/tmp/mimir-update.apk` → `pm install -r -d` → 清理临时文件。
     * 安装成功后系统会杀掉并重启本应用，这里不主动退出进程。
     */
    suspend fun silentInstall(context: Context, file: File): InstallOutcome = withContext(Dispatchers.IO) {
        // 验签前置：静默安装绕过系统安装器，是唯一能整体替换应用的路径，
        // 因此必须确认「这个包是本应用官方签名的」，而不是只看文件存在。
        val artifact = UpdateArtifact.infoFor(context, file)
        if (!artifact.signerMatchesInstalled) {
            return@withContext InstallOutcome.Failed(
                "安装包签名与本机当前版本不一致，已拒绝安装（签名 ${artifact.signerSha256.take(16)}）",
            )
        }

        if (!file.isFile || file.length() <= 0L) {
            return@withContext InstallOutcome.Failed("安装包不存在或为空")
        }
        val manager = BackendManager.get(context)
        val backend = manager.current.value
        if (backend == null || backend.level == Level.RESTRICTED || Cap.SHELL !in backend.capabilities()) {
            return@withContext InstallOutcome.NeedsUser
        }
        val shell = ShellRunner { manager.current.value }
        val remote = "/data/local/tmp/mimir-update.apk"

        try {
            val copy = shell.run(
                "cp ${quote(file.absolutePath)} '$remote' && chmod 644 '$remote'",
                30_000,
            )
            if (copy.timedOut || copy.busy || copy.exitCode != 0) {
                return@withContext InstallOutcome.Failed("复制安装包失败：${summarize(copy.stderr, copy.stdout, copy.exitCode)}")
            }

            val result = shell.run("pm install -r -d '$remote'", 120_000)
            val output = (result.stdout + "\n" + result.stderr).trim()
            val success = !result.timedOut &&
                !result.busy &&
                result.exitCode == 0 &&
                (output.contains("Success") || !output.contains("Failure", ignoreCase = true))
            if (!success) {
                return@withContext InstallOutcome.Failed("静默安装失败：${summarize(result.stderr, result.stdout, result.exitCode)}")
            }
            InstallOutcome.InstalledSilently
        } finally {
            // 无论安装成败都清掉临时 APK，避免在 /data/local/tmp 留下安装包；
            // 清理失败不能覆盖安装结果，也不能让协程取消失败
            runCatching { shell.run("rm -f '$remote'", 10_000) }
        }
    }

    /** 失败原因截断：优先 stderr，其次 stdout，都没有时退回 exit_code。 */
    private fun summarize(stderr: String, stdout: String, exitCode: Int): String {
        val text = stderr.trim().ifBlank { stdout.trim() }
        if (text.isBlank()) return "exit_code=$exitCode"
        val compact = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        return compact.take(200)
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * 用 FileProvider 把 [apk] 交给系统安装器。
     *
     * @return false 表示没有「安装未知来源应用」权限、文件不存在或系统没有可处理的应用；
     *         UI 应据 false 引导用户去设置页授权，而不是静默失败。
     */
    fun install(context: Context, apk: File): Boolean {
        if (!apk.isFile || apk.length() <= 0L) return false
        // minSdk 26，canRequestPackageInstalls 从 Android 8 起可用
        if (!context.packageManager.canRequestPackageInstalls()) return false
        return try {
            val uri: Uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, MIME_APK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            false
        }
    }
}
