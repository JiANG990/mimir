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
 * `download`（dev / sensitive）——把任意 URL 下到本地，用于拉 CI 产物。
 *
 * 上限 200 MiB；给了 `sha256` 就校验，不符则删除已下载内容并返回 error。
 * 网络 I/O 全部在 [Dispatchers.IO] 上执行（接口是 suspend）。
 */
object DownloadTool : MimirTool {

    override val name: String = "download"
    override val description: String =
        "从 URL 下载文件（上限 200 MiB，可校验 sha256）到指定路径或应用缓存目录，用于拉 CI 产物"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.DOWNLOAD)

    private const val MAX_BYTES = 200L * 1024 * 1024
    private const val DEFAULT_TIMEOUT_MS = 60_000
    private const val MAX_TIMEOUT_MS = 600_000
    private const val BUFFER_BYTES = 64 * 1024

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("url") {
                put("type", "string")
                put("description", "要下载的完整 http(s) URL")
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "保存路径；缺省为 <cacheDir>/<URL 文件名>")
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

        val url = try {
            URL(urlText)
        } catch (e: MalformedURLException) {
            return@withContext ToolResult.error("url 不合法：${e.message ?: urlText}")
        }

        val target = args.stringOrNull("path")?.trim()?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(ctx.appContext.cacheDir, guessFileName(url))
        if (target.isDirectory) return@withContext ToolResult.error("path 是目录：${target.absolutePath}")
        val parent = target.parentFile ?: ctx.appContext.cacheDir
        if (!parent.exists() && !parent.mkdirs()) {
            return@withContext ToolResult.error("无法创建目录：${parent.absolutePath}")
        }
        val part = File(parent, target.name + ".part")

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
                return@withContext ToolResult.error(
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
                return@withContext ToolResult.error("文件过大：$declared 字节，上限 $MAX_BYTES")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var overflow = false
            part.outputStream().use { out ->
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
                part.delete()
                return@withContext ToolResult.error("文件超过上限 $MAX_BYTES 字节，已中止并清理临时文件")
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha != null && expectedSha != actualSha) {
                part.delete()
                return@withContext ToolResult.error(
                    buildJsonObject {
                        put("error", "sha256 校验失败，已删除下载内容")
                        put("expected", expectedSha)
                        put("actual", actualSha)
                    }.toString(),
                )
            }

            if (!part.renameTo(target)) {
                target.delete()
                if (!part.renameTo(target)) {
                    part.delete()
                    return@withContext ToolResult.error("下载成功但无法写入 ${target.absolutePath}")
                }
            }
            ToolResult.ok(
                buildJsonObject {
                    put("path", target.absolutePath)
                    put("bytes", total)
                    put("sha256", actualSha)
                }.toString(),
            )
        } catch (t: Throwable) {
            part.delete()
            ToolResult.error(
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

    /** URL 路径最后一段做文件名；取不到就用固定前缀 + 时间戳。 */
    private fun guessFileName(url: URL): String {
        val last = url.path?.substringAfterLast('/')?.trim().orEmpty()
        val safe = last.takeIf { it.isNotBlank() && !it.contains('\\') }
        return safe ?: "download-${System.currentTimeMillis()}"
    }
}
