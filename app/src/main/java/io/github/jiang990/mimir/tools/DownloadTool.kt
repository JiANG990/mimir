package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.security.MessageDigest

/**
 * `download`（dev / sensitive）——把任意 http(s) URL 下到本地，用于拉 CI 产物。
 *
 * 上限 200 MiB；给了 `sha256` 就校验，不符则删除已下载内容并返回 error。
 * 文件名按「显式 path > Content-Disposition > URL 末段 > 时间戳」取，
 * 并保证带扩展名——否则下载下来的 apk 交给 `pkg_manage install` 会因缺后缀失败。
 * 网络 I/O 全部在 [Dispatchers.IO] 上执行（接口是 suspend）。
 */
object DownloadTool : MimirTool {

    override val name: String = "download"
    override val description: String =
        "从 http(s) URL 下载文件（上限 200 MiB，可校验 sha256）到指定路径或应用缓存目录，" +
            "用于拉 CI 产物；不指定 path 时按 Content-Disposition / URL 末段取名并补齐扩展名"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.DOWNLOAD)

    private const val MAX_BYTES = 200L * 1024 * 1024
    private const val DEFAULT_TIMEOUT_MS = 60_000
    private const val MAX_TIMEOUT_MS = 600_000
    private const val BUFFER_BYTES = 64 * 1024

    /** 响应头没给文件名时的兜底扩展名，按 Content-Type 猜。 */
    private val EXT_BY_CONTENT_TYPE = mapOf(
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "application/json" to "json",
        "text/plain" to "txt",
        "text/html" to "html",
        "text/xml" to "xml",
        "application/xml" to "xml",
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/webp" to "webp",
    )

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("url") {
                put("type", "string")
                put("description", "要下载的完整 http(s) URL（仅 http/https，file:// 等协议会被拒绝）")
                put("minLength", 1)
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "保存路径；缺省为 <cacheDir>/<推断的文件名，含扩展名>")
            }
            putJsonObject("sha256") {
                put("type", "string")
                put("description", "可选：期望的 sha256 十六进制摘要，不符则删除文件并报错")
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "连接/读取超时毫秒，默认 60000，上限 600000")
                put("minimum", 1_000)
                put("maximum", MAX_TIMEOUT_MS)
                put("default", DEFAULT_TIMEOUT_MS)
            }
        }
        put("required", kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("url"))
        })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val urlText = args.stringOrNull("url")?.trim()
        if (urlText.isNullOrBlank()) return@withContext ToolResult.error("缺少参数 url")
        val timeoutMs = (args.intOrNull("timeout_ms") ?: DEFAULT_TIMEOUT_MS).coerceIn(1_000, MAX_TIMEOUT_MS)
        val expectedSha = args.stringOrNull("sha256")?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val explicitPath = args.stringOrNull("path")?.trim()?.takeIf { it.isNotBlank() }

        val url = try {
            URL(urlText)
        } catch (e: MalformedURLException) {
            return@withContext ToolResult.error("url 不合法：${e.message ?: urlText}")
        }
        // 先判协议再 openConnection：否则会掉进「FileURLConnection cannot be cast」这种
        // 内部异常泄漏，调用方看到的是 Java 类名而不是「只支持 http(s)」。
        val protocol = url.protocol.lowercase()
        if (protocol != "http" && protocol != "https") {
            return@withContext ToolResult.error(
                buildJsonObject {
                    put("error", "仅支持 http/https，收到 ${protocol}://")
                    put("code", "unsupported_protocol")
                    put("url", urlText)
                }.toString(),
            )
        }

        if (explicitPath != null) {
            val f = File(explicitPath)
            if (f.isDirectory) return@withContext ToolResult.error("path 是目录：${f.absolutePath}")
            val parent = f.parentFile ?: ctx.appContext.cacheDir
            if (!parent.exists() && !parent.mkdirs()) {
                return@withContext ToolResult.error("无法创建目录：${parent.absolutePath}")
            }
            return@withContext fetch(url, urlText, f, parent, timeoutMs, expectedSha)
        }

        // 没有显式 path：文件名要等响应头（Content-Disposition / Content-Type）才定得下来，
        // 所以先落一个 .part，拿到名字再 rename。
        val cacheDir = ctx.appContext.cacheDir
        return@withContext fetch(url, urlText, null, cacheDir, timeoutMs, expectedSha)
    }

    private fun fetch(
        url: URL,
        urlText: String,
        explicitTarget: File?,
        parent: File,
        timeoutMs: Int,
        expectedSha: String?,
    ): ToolResult {
        val part = File(parent, "download-${System.currentTimeMillis()}.part")
        var conn: HttpURLConnection? = null
        try {
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "mimir-mcp/1.0")
            }
            conn = connection
            val code = connection.responseCode
            if (code !in 200..299) {
                return ToolResult.error(
                    buildJsonObject {
                        put("error", "HTTP 请求失败")
                        put("status", code)
                        put("url", urlText)
                        put("detail", connection.responseMessage ?: "")
                    }.toString(),
                )
            }
            val declared = connection.contentLengthLong
            if (declared > MAX_BYTES) {
                return ToolResult.error("文件过大：$declared 字节，上限 $MAX_BYTES")
            }
            val contentType = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val disposition = connection.getHeaderField("Content-Disposition")

            val nameFromDisposition = parseDispositionName(disposition)
            val nameFromUrl = url.path?.substringAfterLast('/')?.trim().orEmpty()
                .takeIf { it.isNotBlank() && !it.contains('\\') && it != "/" }
            val baseName = nameFromDisposition ?: nameFromUrl
            val target = explicitTarget ?: File(parent, finalizeName(baseName, contentType))
            val partFile = if (explicitTarget != null) File(target.parentFile ?: parent, target.name + ".part") else part

            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var overflow = false
            partFile.outputStream().use { out ->
                connection.inputStream.use { input ->
                    val buf = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_BYTES) {
                            overflow = true
                            break
                        }
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            if (overflow) {
                partFile.delete()
                return ToolResult.error("文件超过上限 $MAX_BYTES 字节，已中止并清理临时文件")
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha != null && expectedSha != actualSha) {
                partFile.delete()
                return ToolResult.error(
                    buildJsonObject {
                        put("error", "sha256 校验失败，已删除下载内容")
                        put("expected", expectedSha)
                        put("actual", actualSha)
                    }.toString(),
                )
            }

            if (!partFile.renameTo(target)) {
                target.delete()
                if (!partFile.renameTo(target)) {
                    partFile.delete()
                    return ToolResult.error("下载成功但无法写入 ${target.absolutePath}")
                }
            }
            return ToolResult.ok(
                buildJsonObject {
                    put("path", target.absolutePath)
                    put("bytes", total)
                    put("sha256", actualSha)
                    put("content_type", contentType)
                    put(
                        "name_source",
                        when {
                            explicitTarget != null -> "path"
                            nameFromDisposition != null -> "content_disposition"
                            nameFromUrl != null -> "url"
                            else -> "generated"
                        },
                    )
                }.toString(),
            )
        } catch (t: Throwable) {
            part.delete()
            return ToolResult.error(
                buildJsonObject {
                    put("error", "下载失败")
                    put("url", urlText)
                    put("detail", t.message ?: t.javaClass.simpleName)
                }.toString(),
            )
        } finally {
            conn?.disconnect()
        }
    }

    /** 从 Content-Disposition 里取 filename / filename*，取不到返回 null。 */
    private fun parseDispositionName(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val star = Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(disposition)
        val plain = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(disposition)
        val raw = (star?.groupValues?.getOrNull(1) ?: plain?.groupValues?.getOrNull(1))?.trim() ?: return null
        val decoded = try {
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (t: Throwable) {
            raw
        }
        val name = decoded.substringAfterLast('/').substringAfterLast('\\').trim()
        return name.takeIf { it.isNotBlank() }
    }

    /** 保证文件名带扩展名：URL/响应头给的名字优先，否则按 Content-Type 补，最后兜底 .bin。 */
    private fun finalizeName(base: String?, contentType: String): String {
        val fallback = "download-${System.currentTimeMillis()}"
        val name = base ?: fallback
        if (name.substringAfterLast('.', "").isNotBlank() && !name.endsWith(".")) return name
        val ext = EXT_BY_CONTENT_TYPE[contentType] ?: "bin"
        return "$name.$ext"
    }
}
