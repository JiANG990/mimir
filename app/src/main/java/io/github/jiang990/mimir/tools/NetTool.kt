package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `net`（apps / sensitive）——网卡 / 路由 / DNS / 连接表，用于判定网络是否真的通（design.md §0.4）。
 *
 * - `links`：`ip -o link show`，失败回退 `/proc/net/dev`；重点给出 `tun0` / `utun*` 之类隧道是否存在；
 * - `routes`：`ip route`；
 * - `dns`：`getprop` 里的 dns 属性 + `/etc/resolv.conf`（Android 通常没有，读不到会说明）；
 * - `conns`：优先 `ss -tan`，不可用时自己解析 `/proc/net/tcp` + `/proc/net/tcp6`
 *   （十六进制小端地址，IPv6 每个 32 位字内部也是小端）。
 *
 * 输出为结构化 JSON，行数与字符数都有上限。
 */
object NetTool : MimirTool {

    override val name: String = "net"
    override val description: String =
        "读取系统网络事实，只读。参数 target 四选一：" +
            "target=links 网卡列表（含 tun0/utun 是否存在）、" +
            "target=routes 路由表、" +
            "target=dns DNS 配置（3 秒上限，取不到返回 degraded）、" +
            "target=conns TCP 连接表（ss 不可用时解析 /proc/net/tcp）。" +
            "输出为结构化 JSON，列表已裁剪；conns 裁剪时给出 returned/total 与 full_output_path。"
    override val pkg: ToolPackage = ToolPackage.APPS
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.NET)

    /** 四个 target 都只读系统状态，不改设备，因此标 readOnlyHint=true。 */
    override val readOnly: Boolean = true

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("target") {
                put("type", "string")
                put("description", "查询目标：links=网卡，routes=路由，dns=DNS，conns=TCP 连接")
                put("enum", buildJsonArray {
                    listOf("links", "routes", "dns", "conns").forEach { add(JsonPrimitive(it)) }
                })
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("target")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val target = args.stringOrNull("target")?.trim()?.lowercase()
        if (target.isNullOrEmpty()) {
            return@withContext ToolResult.error("缺少参数 target（links|routes|dns|conns）")
        }
        when (target) {
            "links" -> links(ctx)
            "routes" -> routes(ctx)
            "dns" -> dns(ctx)
            "conns" -> conns(ctx)
            else -> ToolResult.error("参数 target 非法：$target，可选 links|routes|dns|conns")
        }
    }

    // ---- links ----

    private data class LinkInfo(val name: String, val state: String, val up: Boolean)

    private suspend fun links(ctx: ToolContext): ToolResult {
        val result = ctx.shell.run("ip -o link show", 8_000)
        val links = mutableListOf<LinkInfo>()
        val notes = mutableListOf<String>()

        if (result.stdout.isNotBlank()) {
            val namePattern = Regex("""^\d+:\s+([^:@\s]+)""")
            val statePattern = Regex("""\bstate (\w+)""")
            result.stdout.lines().forEach { line ->
                val name = namePattern.find(line)?.groupValues?.getOrNull(1) ?: return@forEach
                val state = statePattern.find(line)?.groupValues?.getOrNull(1) ?: ""
                links.add(LinkInfo(name, state, state == "UP" || state == "UNKNOWN"))
            }
        } else {
            notes.add("ip 命令不可用，回退 /proc/net/dev（只有网卡名，没有链路状态）")
            val dev = ctx.shell.run("cat /proc/net/dev", 5_000)
            dev.stdout.lines().drop(2).forEach { line ->
                val name = line.substringBefore(':').trim()
                if (name.isNotEmpty()) links.add(LinkInfo(name, "", false))
            }
        }

        val vpnLinks = links.map { it.name }
            .filter { name -> VPN_PREFIXES.any { name.startsWith(it) } }
            .distinct()

        val text = buildJsonObject {
            put("target", "links")
            put("has_vpn_link", vpnLinks.isNotEmpty())
            put("vpn_links", buildJsonArray { vpnLinks.forEach { add(JsonPrimitive(it)) } })
            put("links", buildJsonArray {
                links.take(MAX_LINKS).forEach { link ->
                    add(buildJsonObject {
                        put("name", link.name)
                        put("state", link.state)
                        put("up", link.up)
                    })
                }
            })
            put("truncated", links.size > MAX_LINKS)
            if (notes.isNotEmpty()) put("notes", buildJsonArray { notes.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return ToolResult.ok(text)
    }

    // ---- routes ----

    private suspend fun routes(ctx: ToolContext): ToolResult {
        val result = ctx.shell.run("ip route", 8_000)
        if (result.stdout.isBlank()) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "ip route 无输出")
                    put("stderr", result.stderr.trim().take(300))
                    put("hint", "无 root/受限后端读不到路由表时属预期")
                }.toString(),
            )
        }
        val routes = mutableListOf<String>()
        var used = 0
        result.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { line ->
                val clipped = line.take(MAX_LINE_CHARS)
                if (used + clipped.length > CHAR_BUDGET) return@forEach
                routes.add(clipped)
                used += clipped.length
            }
        val defaultRoute = routes.firstOrNull { it.startsWith("default") } ?: ""

        val text = buildJsonObject {
            put("target", "routes")
            put("default_route", defaultRoute)
            put("routes", buildJsonArray { routes.forEach { add(JsonPrimitive(it)) } })
            put("truncated", routes.size < result.stdout.lines().count { it.isNotBlank() })
        }.toString()
        return ToolResult.ok(text)
    }

    // ---- dns ----

    private suspend fun dns(ctx: ToolContext): ToolResult {
        // DNS 查询本身很容易在受限后端上卡住，单独压到 3 秒；超时不抛错，降级返回已拿到的部分。
        val props = ctx.shell.run("getprop | grep -i dns", DNS_TIMEOUT_MS)
        val propPattern = Regex("""\[([^\]]+)]\s*:\s*\[([^\]]*)]""")
        val dnsProps = props.stdout.lines().mapNotNull { line ->
            val match = propPattern.find(line) ?: return@mapNotNull null
            val key = match.groupValues[1].trim()
            val value = match.groupValues[2].trim()
            if (value.isEmpty()) null else "$key=$value"
        }.distinct().take(MAX_DNS_PROPS)

        val resolv = ctx.shell.run("cat /etc/resolv.conf 2>/dev/null", DNS_TIMEOUT_MS)
        val resolvLines = resolv.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .take(MAX_RESOLV_LINES)

        val reasons = mutableListOf<String>()
        if (props.timedOut) reasons.add("getprop 超过 ${DNS_TIMEOUT_MS}ms 未返回")
        if (props.busy) reasons.add("shell 通道被占用，getprop 未执行")
        if (resolv.timedOut) reasons.add("读取 /etc/resolv.conf 超过 ${DNS_TIMEOUT_MS}ms 未返回")
        if (resolv.busy) reasons.add("shell 通道被占用，resolv.conf 未读取")
        val degraded = reasons.isNotEmpty()

        val text = buildJsonObject {
            put("target", "dns")
            put("degraded", degraded)
            if (degraded) {
                put("degraded_reason", reasons.joinToString("；"))
                put("note", "结果可能不完整：超时只是本工具放弃等待，底层命令可能仍在执行")
            }
            put("dns_props", buildJsonArray { dnsProps.forEach { add(JsonPrimitive(it)) } })
            put("resolv_conf", buildJsonArray { resolvLines.forEach { add(JsonPrimitive(it)) } })
            if (!degraded && dnsProps.isEmpty() && resolvLines.isEmpty()) {
                put("note", "没有 dns 属性也没有 /etc/resolv.conf：Android 的 DNS 由 netd 内部管理，需要用 dumpsys connectivity 或 root 才能看到")
            }
        }.toString()
        return ToolResult.ok(text)
    }

    // ---- conns ----

    private data class ConnInfo(val local: String, val remote: String, val state: String)

    private suspend fun conns(ctx: ToolContext): ToolResult {
        val ss = ctx.shell.run("ss -tan", 10_000)
        val notes = mutableListOf<String>()
        val connections: List<ConnInfo>
        val source: String

        if (ss.stdout.contains("State") && ss.stdout.contains("Local")) {
            source = "ss -tan"
            connections = parseSs(ss.stdout)
        } else {
            source = "/proc/net/tcp+/proc/net/tcp6"
            notes.add("ss 不可用，回退解析 /proc/net/tcp 与 /proc/net/tcp6")
            val raw = ctx.shell.run("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null", 10_000)
            if (raw.stdout.isBlank()) {
                return ToolResult.error(
                    buildJsonObject {
                        put("error", "ss 与 /proc/net/tcp 都没有输出")
                        put("stderr", (ss.stderr + raw.stderr).trim().take(300))
                    }.toString(),
                )
            }
            connections = parseProcNet(raw.stdout)
        }

        var used = 0
        val kept = mutableListOf<ConnInfo>()
        for (conn in connections) {
            val size = conn.local.length + conn.remote.length + conn.state.length + 24
            if (used + size > CHAR_BUDGET) break
            kept.add(conn)
            used += size
        }

        val truncated = kept.size < connections.size
        val fullPath = if (truncated) spillConnections(ctx, source, connections) else null

        val text = buildJsonObject {
            put("target", "conns")
            put("source", source)
            put("count", kept.size)
            put("returned", kept.size)
            put("total", connections.size)
            put("truncated", truncated)
            put("full_output_path", fullPath?.let { JsonPrimitive(it) } ?: JsonNull)
            put("connections", buildJsonArray {
                kept.forEach { conn ->
                    add(buildJsonObject {
                        put("local", conn.local)
                        put("remote", conn.remote)
                        put("state", conn.state)
                    })
                }
            })
            if (notes.isNotEmpty()) put("notes", buildJsonArray { notes.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return ToolResult.ok(text)
    }

    /** ss -tan 的列：State Recv-Q Send-Q Local Peer [Process]。 */
    private fun parseSs(raw: String): List<ConnInfo> {
        val out = mutableListOf<ConnInfo>()
        raw.lines().drop(1).forEach { line ->
            val parts = line.trim().split(Regex("""\s+"""))
            if (parts.size < 5) return@forEach
            out.add(ConnInfo(parts[3], parts[4], parts[0]))
        }
        return out
    }

    /** `/proc/net/tcp[6]`：sl local_address rem_address st ...，地址是十六进制、主机字节序（小端）。 */
    private fun parseProcNet(raw: String): List<ConnInfo> {
        val out = mutableListOf<ConnInfo>()
        raw.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("sl") || trimmed.contains("local_address")) return@forEach
            val parts = trimmed.split(Regex("""\s+"""))
            if (parts.size < 4) return@forEach
            val local = decodeSocketAddress(parts[1]) ?: return@forEach
            val remote = decodeSocketAddress(parts[2]) ?: return@forEach
            val state = TCP_STATES[parts[3].uppercase()] ?: parts[3]
            out.add(ConnInfo(local, remote, state))
        }
        return out
    }

    /** `0100007F:1F90` → `127.0.0.1:8080`；`00000000000000000000000000000000:0050` 走 IPv6 分支。 */
    private fun decodeSocketAddress(token: String): String? {
        val sep = token.lastIndexOf(':')
        if (sep <= 0) return null
        val hex = token.substring(0, sep)
        val port = token.substring(sep + 1).toIntOrNull(16) ?: return null
        val host = when (hex.length) {
            8 -> (0..3).joinToString(".") { index ->
                hex.substring(6 - index * 2, 8 - index * 2).toInt(16).toString()
            }
            32 -> {
                // 4 个 32 位字，每个字内部是小端：取每段后 2 位为高字节。
                val bytes = StringBuilder()
                for (group in 0 until 4) {
                    val word = hex.substring(group * 8, group * 8 + 8)
                    bytes.append(word.substring(6, 8))
                    bytes.append(word.substring(4, 6))
                    bytes.append(word.substring(2, 4))
                    bytes.append(word.substring(0, 2))
                }
                val all = bytes.toString()
                (0 until 8).joinToString(":") { index -> all.substring(index * 4, index * 4 + 4) }
            }
            else -> return null
        }
        return "$host:$port"
    }

    private val VPN_PREFIXES = listOf("tun", "utun", "ppp", "wg", "clat", "ipsec")

    private val TCP_STATES = mapOf(
        "01" to "ESTABLISHED",
        "02" to "SYN_SENT",
        "03" to "SYN_RECV",
        "04" to "FIN_WAIT1",
        "05" to "FIN_WAIT2",
        "06" to "TIME_WAIT",
        "07" to "CLOSE",
        "08" to "CLOSE_WAIT",
        "09" to "LAST_ACK",
        "0A" to "LISTEN",
        "0B" to "CLOSING",
    )

    /** 把被裁剪掉的连接全量写到 cacheDir，供调用方按需读取。 */
    private fun spillConnections(ctx: ToolContext, source: String, all: List<ConnInfo>): String? =
        try {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.US)
                .format(java.util.Date())
            val file = java.io.File(ctx.appContext.cacheDir, "net-conns-$stamp.json")
            val payload = buildJsonObject {
                put("target", "conns")
                put("source", source)
                put("total", all.size)
                put("connections", buildJsonArray {
                    all.forEach { conn ->
                        add(buildJsonObject {
                            put("local", conn.local)
                            put("remote", conn.remote)
                            put("state", conn.state)
                        })
                    }
                })
            }.toString()
            file.writeText(payload)
            file.absolutePath
        } catch (t: Throwable) {
            null
        }

    private const val MAX_LINKS = 30
    private const val MAX_DNS_PROPS = 20
    private const val MAX_RESOLV_LINES = 10
    private const val MAX_LINE_CHARS = 300

    /** 结构化列表的总字符预算，保证 JSON 文本留在 8 KiB 内。 */
    private const val CHAR_BUDGET = 6_000

    /** dns 的单条命令上限：DNS 数据小，3 秒拿不到就降级。 */
    private const val DNS_TIMEOUT_MS = 3_000
}
