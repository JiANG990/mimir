package io.github.jiang990.mimir.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * 待安装 APK 的身份信息。
 *
 * 审批令牌默认只摘要「调用参数」，装了哪个包根本不在令牌里——缓存目录里的 APK 被换掉，
 * 审批照样通过。所以要给安装动作绑定一个 [digest]：路径、大小、内容哈希、签名指纹，
 * 四者任一变化都会让 [digest] 变，从而让旧令牌失效。
 */
data class ArtifactInfo(
    val file: File,
    val sizeBytes: Long,
    val versionCode: Long,
    /** 文件内容 SHA-256；读不出来时为空串（此时 [digest] 仍含大小与路径） */
    val sha256: String,
    /** APK 签名证书指纹 SHA-256；解析失败为空串 */
    val signerSha256: String,
    /** 签名是否与本机当前安装的包一致 */
    val signerMatchesInstalled: Boolean,
)

internal object UpdateArtifact {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fileSha256(file: File): String = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (t: Throwable) {
        ""
    }

    @Suppress("DEPRECATION")
    private fun signerOf(context: Context, path: String?): String = try {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = if (path == null) {
            pm.getPackageInfo(context.packageName, flags)
        } else {
            pm.getPackageArchiveInfo(path, flags)
        }
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info?.signingInfo?.apkContentsSigners
        } else {
            null
        } ?: info?.signatures
        val first = signatures?.firstOrNull() ?: return ""
        sha256Hex(first.toByteArray())
    } catch (t: Throwable) {
        ""
    }

    /** 缓存目录里最新的待安装包；没有则 null。 */
    fun latest(context: Context): ArtifactInfo? {
        val dir = File(context.cacheDir, "update")
        val apk = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
            ?.maxByOrNull { it.lastModified() }
            ?: return null
        return infoFor(context, apk)
    }

    /** 给指定文件算身份信息（安装前复核用）。 */
    fun infoFor(context: Context, file: File): ArtifactInfo {
        val installedSigner = signerOf(context, null)
        val apkSigner = signerOf(context, file.absolutePath)
        val archive = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull()
        return ArtifactInfo(
            file = file,
            sizeBytes = file.length(),
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                archive?.longVersionCode ?: 0L
            } else {
                @Suppress("DEPRECATION")
                archive?.versionCode?.toLong() ?: 0L
            },
            sha256 = fileSha256(file),
            signerSha256 = apkSigner,
            signerMatchesInstalled = installedSigner.isNotEmpty() && installedSigner == apkSigner,
        )
    }

    /**
     * 绑定到审批令牌的对象指纹。
     *
     * 签名证书进指纹、内容哈希也进指纹：换一个大小相同的包，哈希和签名都会变；
     * 只是重命名或更新时间戳而不改内容，指纹保持不变（这正是不该拒绝的情形）。
     */
    fun digest(info: ArtifactInfo): String = sha256Hex(
        listOf(
            info.file.absolutePath,
            info.sizeBytes.toString(),
            info.sha256,
            info.signerSha256,
        ).joinToString("|").toByteArray(),
    )

    /** 审批卡片里展示给审阅者的对象描述。 */
    fun toJson(info: ArtifactInfo): JsonObject = buildJsonObject {
        put("path", info.file.absolutePath)
        put("file_name", info.file.name)
        put("size_bytes", info.sizeBytes)
        put("version_code", info.versionCode)
        put("sha256", info.sha256)
        put("signer_sha256", info.signerSha256)
        put("signer_matches_installed", info.signerMatchesInstalled)
    }

    /** 供 ToolRegistry 在签发令牌前调用：返回（对象指纹, 展示用 JSON）。 */
    suspend fun compute(context: Context): Pair<String, JsonObject>? = withContext(Dispatchers.IO) {
        val info = latest(context) ?: return@withContext null
        digest(info) to toJson(info)
    }
}
