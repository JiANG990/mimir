package io.github.jiang990.mimir.mcp

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.github.jiang990.mimir.security.IpWhitelist
import io.github.jiang990.mimir.security.TokenStore
import io.github.jiang990.mimir.shell.ShellRunner
import io.github.jiang990.mimir.tools.ToolPackage
import io.github.jiang990.mimir.tools.ToolRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * JVM 侧 HTTP 韧性回归，与 tools/verify_http_resilience.py 覆盖同一组断言：
 * 缺 Mcp-Session-Id 的请求不能让监听器停摆，且按 v0.11.1 起的规范返回 HTTP 404 + JSON-RPC -32001。
 *
 * 测试直接起真实的 [HttpGatewayServer]（java.net.ServerSocket，本机回环），
 * Android 侧只用默认返回值（见 build.gradle.kts 的 testOptions）：
 * SystemClock.elapsedRealtime() 恒为 0、Log 为空实现，均不影响连接处理。
 */
class HttpGatewayResilienceTest {

    private var server: HttpGatewayServer? = null
    private var port: Int = 0
    private val token: String = "test-token-resilience"

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        val sessions = SessionStore()
        val registry = ToolRegistry(
            appContext = ContextWrapper(null),
            backendProvider = { null },
            enabledPackagesProvider = { ToolPackage.entries.toSet() },
            shellRunner = ShellRunner { null },
        )
        val mcp = McpServer(registry, sessions, "test")
        server = HttpGatewayServer(
            host = "127.0.0.1",
            port = port,
            tokenStore = tokenStoreWith(token),
            whitelistProvider = { IpWhitelist.empty(allowLoopback = true) },
            sessions = sessions,
            mcp = mcp,
        )
        server!!.start()
    }

    @After
    fun tearDown() {
        server?.stop()
    }

    @Test
    fun missingSessionRequestKeepsListenerAlive() {
        val (health1, _) = request("GET", "/health", null, token)
        assertEquals(200, health1)

        val payload = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
        val (status, body) = request("POST", "/mcp", payload, token)
        assertEquals(404, status)
        val code = Json.parseToJsonElement(body)
            .jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
        assertEquals(-32001, code)

        repeat(20) { i ->
            val (health, _) = request("GET", "/health", null, token)
            assertEquals("第 ${i + 1} 次 /health 未返回 200", 200, health)
        }
    }

    @Test
    fun badTokenStillAnswersAndKeepsListenerAlive() {
        val payload = """{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}"""
        val (status, _) = request("POST", "/mcp", payload, null)
        assertEquals(401, status)
        val (health, _) = request("GET", "/health", null, token)
        assertEquals(200, health)
    }

    /**
     * 单元测试跑在 JVM 上，没有 AndroidKeyStore：直接给 TokenStore 的私有 StateFlow 塞一个固定令牌，
     * 因为 HttpGatewayServer 只通过 current() 读明文令牌。
     */
    private fun tokenStoreWith(fixed: String): TokenStore {
        val store = TokenStore(object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                transform(emptyPreferences())
        })
        val field = TokenStore::class.java.getDeclaredField("_token")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(store) as MutableStateFlow<String?>
        flow.value = fixed
        return store
    }

    private fun request(method: String, path: String, body: String?, bearer: String?): Pair<Int, String> {
        val bytes = (body ?: "").toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Connection: close\r\n")
            if (body != null) {
                append("Content-Type: application/json\r\n")
                append("Content-Length: ${bytes.size}\r\n")
            }
            if (bearer != null) append("Authorization: Bearer $bearer\r\n")
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5_000)
            socket.getOutputStream().apply {
                write(head)
                if (body != null) write(bytes)
                flush()
            }
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            val headerText = if (split >= 0) raw.substring(0, split) else raw
            val statusLine = headerText.lineSequence().firstOrNull().orEmpty()
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            val responseBody = if (split >= 0) raw.substring(split + 4) else ""
            return status to responseBody
        }
    }
}
