package io.github.jiang990.mimir.update

import io.github.jiang990.mimir.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/**
 * 一次可用的版本更新信息。
 *
 * @param versionName 语义版本（来自 tag，去掉前缀 `v`），例如 `0.10.0`
 * @param versionCode 优先取 Release 文本里显式写出的 versionCode；没有时由语义版本推导
 * @param tag 原始 tag，例如 `v0.10.0`
 * @param notes Release 正文，可能为空
 * @param apkUrl Release assets 里 APK 的 browser_download_url
 * @param apkSizeBytes APK 字节数；GitHub 未提供时为 0，下载时跳过大小校验
 * @param publishedAt 发布时间（ISO 8601 字符串）
 */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val tag: String,
    val notes: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val publishedAt: String,
)

/** 检查更新的失败原因：UI 按枚举给出可操作文案，不直接展示底层异常。 */
enum class UpdateFailure {
    /** DNS 把 GitHub 解析到 198.18.0.0/15 保留段，本机无法连通 */
    RESERVED_ADDRESS,

    /** 普通网络不可达（无网络、DNS、TLS、超时） */
    NETWORK,

    /** GitHub 接口返回非 200（含匿名访问被限流的 403） */
    HTTP,

    /** 响应不是预期的 JSON 结构 */
    PARSE,

    /** 最新 Release 没有 APK 资产 */
    NO_APK,

    /** 下载安装包失败（供 UI 归类，不在检查阶段抛出） */
    DOWNLOAD,

    /** 其它未归类错误 */
    UNKNOWN,
}

/** 带可枚举原因的检查更新异常；[message] 是脱敏后的固定文案，不含 IP/host/URL。 */
class UpdateCheckException(
    val failure: UpdateFailure,
    message: String,
) : IOException(message)

/**
 * 从 GitHub Releases 检查更新。
 *
 * 只读、匿名调用，不携带任何凭据；网络或解析失败一律抛 [IOException]，
 * 绝不把失败静默当成「已是最新」。
 */
object UpdateChecker {

    private const val RELEASES_URL = "https://api.github.com/repos/JiANG990/mimir/releases?per_page=10"
    private const val TIMEOUT_MS = 10_000
    private const val USER_AGENT = "mimir-android-updater"
    private const val HOST = "api.github.com"

    private const val RESERVED_ADDRESS_MESSAGE =
        "GitHub 被 DNS 解析到 198.18.0.0/15 保留地址，本机无法连通；请改用可用的网络或代理，或用浏览器手动下载"
    private const val NETWORK_MESSAGE = "无法连接 GitHub，请检查网络或代理设置后重试"
    private const val PARSE_MESSAGE = "GitHub 返回的数据无法解析，请稍后重试或用浏览器手动下载"

    /** 显式 versionCode 的匹配式，例如正文里的 `versionCode: 67`。 */
    private val VERSION_CODE_PATTERN = Regex("(?i)version[ _-]?code\\s*[:=]?\\s*(\\d+)")

    /** 完整语义版本；容忍 `v` 前缀，不接受 `0.10` 这类缺项写法。 */
    private val SEMVER_PATTERN = Regex("^[vV]?(\\d+)\\.(\\d+)\\.(\\d+)$")

    /**
     * @return 比 [currentVersionCode] 更新的版本；没有更新返回 null
     * @throws IOException 网络失败、HTTP 非 200、响应解析失败、最新 Release 没有 APK 资产
     */
    suspend fun check(currentVersionCode: Int): UpdateInfo? = withContext(Dispatchers.IO) {
        val releases = fetchReleases()
        // 只考虑已发布（非 draft）且 tag 可解析的 Release，取 tag 数字最大的一条
        val latest = releases
            .filterNot { it.optBoolean("draft", false) }
            .mapNotNull { release ->
                val tag = release.optString("tag_name").trim()
                val semver = parseSemVer(tag) ?: return@mapNotNull null
                Triple(semver, tag, release)
            }
            .maxByOrNull { it.first }
            ?: return@withContext null

        val (semver, tag, release) = latest
        val asset = findApkAsset(release)
            ?: throw UpdateCheckException(UpdateFailure.NO_APK, "最新版本没有可安装的 APK 资产，请稍后重试或用浏览器手动下载")

        val body = release.optString("body")
        val explicitCode = parseExplicitVersionCode(release.optString("name"), body)
        val info = UpdateInfo(
            versionName = semver.toString(),
            versionCode = explicitCode ?: semver.toVersionCode(),
            tag = tag,
            notes = body,
            apkUrl = asset.optString("browser_download_url"),
            apkSizeBytes = asset.optLong("size", 0L).coerceAtLeast(0L),
            publishedAt = release.optString("published_at"),
        )

        val newer = if (explicitCode != null) {
            // Release 里写了真实 versionCode：直接和本机比较
            info.versionCode > currentVersionCode
        } else {
            // 兜底：Release 没写 versionCode，用语义版本和当前 App 的 versionName 比
            val current = parseSemVer(BuildConfig.VERSION_NAME)
                ?: throw UpdateCheckException(
                    UpdateFailure.UNKNOWN,
                    "无法比较版本：Release 未提供 versionCode，且当前版本不是语义版本",
                )
            semver > current
        }
        if (newer) info else null
    }

    private fun fetchReleases(): List<JSONObject> {
        val connection = (URL(RELEASES_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/vnd.github+json")
            instanceFollowRedirects = true
        }
        try {
            val status = try {
                connection.responseCode
            } catch (e: IOException) {
                // 连接层失败：DNS 解析到保留段时单独提示，否则归为普通网络失败
                val failure = if (resolvedToReservedAddress()) UpdateFailure.RESERVED_ADDRESS else UpdateFailure.NETWORK
                val message = if (failure == UpdateFailure.RESERVED_ADDRESS) RESERVED_ADDRESS_MESSAGE else NETWORK_MESSAGE
                throw UpdateCheckException(failure, message)
            }
            if (status != HttpURLConnection.HTTP_OK) {
                val hint = if (status == HttpURLConnection.HTTP_FORBIDDEN) "（匿名访问可能触发限流）" else ""
                throw UpdateCheckException(
                    UpdateFailure.HTTP,
                    "GitHub 接口返回 HTTP $status$hint，请稍后重试或用浏览器手动下载",
                )
            }
            val body = try {
                connection.inputStream.bufferedReader().use { it.readText() }
            } catch (e: IOException) {
                throw UpdateCheckException(UpdateFailure.NETWORK, NETWORK_MESSAGE)
            }
            val array = try {
                JSONArray(body)
            } catch (t: Throwable) {
                throw UpdateCheckException(UpdateFailure.PARSE, PARSE_MESSAGE)
            }
            return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        } finally {
            connection.disconnect()
        }
    }

    /** 解析当前系统 DNS 结果里是否出现 198.18.0.0/15 保留段地址。 */
    private fun resolvedToReservedAddress(): Boolean = try {
        InetAddress.getAllByName(HOST).any { address ->
            val bytes = address.address
            if (bytes.size != 4) return@any false
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            first == 198 && (second == 18 || second == 19)
        }
    } catch (t: Throwable) {
        false
    }

    private fun findApkAsset(release: JSONObject): JSONObject? {
        val assets = release.optJSONArray("assets") ?: return null
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (asset.optString("browser_download_url").isBlank()) continue
            return asset
        }
        return null
    }

    private fun parseExplicitVersionCode(name: String, body: String): Int? {
        for (text in listOf(name, body)) {
            if (text.isBlank()) continue
            val match = VERSION_CODE_PATTERN.find(text) ?: continue
            val code = match.groupValues[1].toIntOrNull() ?: continue
            if (code > 0) return code
        }
        return null
    }

    private fun parseSemVer(raw: String): SemVer? {
        val match = SEMVER_PATTERN.find(raw.trim()) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        return SemVer(major, minor, patch)
    }

    private data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
        override fun compareTo(other: SemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            return patch.compareTo(other.patch)
        }

        override fun toString(): String = "$major.$minor.$patch"

        /** 仅在 Release 没写真实 versionCode 时用于展示；比较走语义版本兜底。 */
        fun toVersionCode(): Int = major * 10_000 + minor * 100 + patch
    }
}
