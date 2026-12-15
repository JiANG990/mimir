package io.github.jiang990.mimir.tools

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
    override val shortDescription: String = "读取网卡、路由、DNS 与 TCP 连接表"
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
            "ifaces", "interfaces", "ifconfig" -> links(ctx)
            else -> ToolResult.error("参数 target 非法：$target，可选 links|routes|dns|conns（网卡信息用 links）")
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

        // tunl0 / ip_vti0 之类是内核自带的 IPIP/VTI 占位接口，每台 Android 都有，
        // 它们的存在不代表有 VPN；名字以 tun 开头也会被前缀匹配到，必须显式排除。
        val vpnLinks = links.map { it.name }
            .filter { name ->
                name !in KERNEL_PLACEHOLDER_IFACES && VPN_PREFIXES.any { name.startsWith(it) }
            }
            .distinct()
        val placeholderLinks = links.map { it.name }.filter { it in KERNEL_PLACEHOLDER_IFACES }

        val vpnTransport = vpnTransport(ctx)

        val degraded = notes.isNotEmpty()
        val text = buildJsonObject {
            put("target", "links")
            put("source", if (result.stdout.isNotBlank()) "ip -o link show" else "/proc/net/dev")
            put("degraded", degraded)
            if (degraded) put("degraded_reason", notes.joinToString("；"))
            put("has_vpn_link", vpnLinks.isNotEmpty())
            put("has_vpn_transport", vpnTransport?.let { JsonPrimitive(it) } ?: JsonNull)
            put("vpn_active", vpnTransport == true || vpnLinks.isNotEmpty())
            if (vpnLinks.isEmpty() && vpnTransport == false) {
                put("vpn_note", "没有 VPN 网卡，系统也未报告 VPN transport：当前没有 VPN 在承载流量")
            }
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
            put("kernel_placeholder_ifaces", buildJsonArray { placeholderLinks.forEach { add(JsonPrimitive(it)) } })
            put("truncated", links.size > MAX_LINKS)
            if (notes.isNotEmpty()) put("notes", buildJsonArray { notes.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return ToolResult.ok(text)
    }

    // ---- routes ----

    private suspend fun routes(ctx: ToolContext): ToolResult {
        // Android 把路由拆到 main/local/每网络一张表，只读 main 会漏掉 VPN 的 default。
        // 先读 table all；读不到再退回 main，并明确标记 degraded，绝不用空字符串冒充「没有默认路由」。
        var source = ALL_TABLES_CMD
        var result = ctx.shell.run(ALL_TABLES_CMD, 8_000)
        val reasons = mutableListOf<String>()
        if (result.stdout.isBlank()) {
            source = MAIN_TABLE_CMD
            result = ctx.shell.run(MAIN_TABLE_CMD, 8_000)
            reasons.add("ip route show table all 无输出，已退回 table main（可能漏掉 VPN 与其他表的默认路由）")
        }
        if (result.stdout.isBlank()) {
            return ToolResult.error(
                buildJsonObject {
                    put("target", "routes")
                    put("source", source)
                    put("degraded", true)
                    put("error", "读不到路由表")
                    put("stderr", result.stderr.trim().take(300))
                    put("hint", "无 root/受限后端读不到路由表时属预期")
                }.toString(),
            )
        }
        if (result.timedOut) reasons.add("${source} 超过 8s 未返回")
        if (result.busy) reasons.add("shell 通道被占用，路由表未读取")

        val all = result.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var used = 0
        val kept = mutableListOf<String>()
        for (line in all) {
            val clipped = line.take(MAX_LINE_CHARS)
            if (used + clipped.length > CHAR_BUDGET) break
            kept.add(clipped)
            used += clipped.length
        }
        // Android 的路由分布在 main/local/每网络各自一张表里，default 可能出现在任何一张表，
        // 所以必须扫全部 87 行里的 default，而不是只看第一条。
        val defaults = all.filter { it.startsWith("default ") || it == "default" }
        val vpnDefaults = defaults.filter { line ->
            VPN_PREFIXES.any { prefix -> line.contains(" dev $prefix") }
        }
        val physicalDefaults = defaults.filter { line ->
            !VPN_PREFIXES.any { prefix -> line.contains(" dev $prefix") }
        }
        val degraded = reasons.isNotEmpty()

        val text = buildJsonObject {
            put("target", "routes")
            put("source", source)
            put("degraded", degraded)
            if (degraded) put("degraded_reason", reasons.joinToString("；"))
            // 拿不到就 null：空字符串会被读成「确认没有默认路由」，语义完全不同
            put("default_route", defaults.firstOrNull()?.let { JsonPrimitive(it) } ?: JsonNull)
            put("total", all.size)
            put("returned", kept.size)
            put("truncated", kept.size < all.size)
            val transport = vpnTransport(ctx)
            put("has_vpn_transport", transport?.let { JsonPrimitive(it) } ?: JsonNull)
            put("vpn_active", transport == true || vpnDefaults.isNotEmpty())
            put("has_vpn_default", vpnDefaults.isNotEmpty())
            put("vpn_default_routes", buildJsonArray { vpnDefaults.forEach { add(JsonPrimitive(it)) } })
            put("physical_default_routes", buildJsonArray { physicalDefaults.forEach { add(JsonPrimitive(it)) } })
            put("default_route_table_all", buildJsonArray { defaults.forEach { add(JsonPrimitive(it)) } })
            put("routes", buildJsonArray { kept.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return ToolResult.ok(text)
    }

    // ---- dns ----

    private suspend fun dns(ctx: ToolContext): ToolResult {
        val reasons = mutableListOf<String>()
        var source = ""
        var servers = emptyList<String>()

        // 1) 真实来源：ConnectivityManager 的活动网络 LinkProperties
        try {
            val cm = ctx.appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val props = cm?.let { it.getLinkProperties(it.activeNetwork) }
            val list = props?.dnsServers?.mapNotNull { it.hostAddress }?.filter { it.isNotBlank() }.orEmpty()
            if (list.isNotEmpty()) {
                servers = list.distinct()
                source = "ConnectivityManager.getLinkProperties(activeNetwork).dnsServers"
            } else {
                reasons.add("ConnectivityManager 没有返回 DNS（无活动网络或读取被限制）")
            }
        } catch (t: Throwable) {
            reasons.add("ConnectivityManager 读取失败：${t.message ?: t.javaClass.simpleName}")
        }

        // 2) 回退：dumpsys connectivity 的 DNS 段
        if (servers.isEmpty()) {
            val dump = ctx.shell.run(DUMPSYS_DNS_CMD, DNS_TIMEOUT_MS)
            val parsed = parseDnsAddresses(dump.stdout)
            if (parsed.isNotEmpty()) {
                servers = parsed
                source = "dumpsys connectivity"
            } else if (dump.timedOut) {
                reasons.add("dumpsys connectivity 超过 ${DNS_TIMEOUT_MS}ms 未返回")
            } else if (dump.busy) {
                reasons.add("shell 通道被占用，dumpsys 未执行")
            } else {
                reasons.add("dumpsys connectivity 里找不到 DNS 地址")
            }
        }

        // 3) /etc/resolv.conf：Android 上通常不存在，只作补充，不能当主来源
        val resolv = ctx.shell.run("cat /etc/resolv.conf 2>/dev/null", DNS_TIMEOUT_MS)
        val resolvLines = resolv.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("nameserver") }
            .take(MAX_RESOLV_LINES)
        if (resolvLines.isEmpty()) {
            reasons.add("/etc/resolv.conf 不存在或无 nameserver（Android 常规情况）")
        }

        // 4) getprop 的 dns 属性基本是内部调优参数，只保留取值里真的含 IP 的
        val props = ctx.shell.run("getprop | grep -i dns", DNS_TIMEOUT_MS)
        val dnsProps = parseIpProps(props.stdout)
        if (props.timedOut) reasons.add("getprop 超过 ${DNS_TIMEOUT_MS}ms 未返回")

        // 判据：只有拿到真实 DNS 地址才算 un-degraded；resolv.conf 为空不影响判定，
        // 但会在 degraded_reason 里说明，避免调用方以为「有 DNS 却查不到」。
        val degraded = servers.isEmpty()

        val text = buildJsonObject {
            put("target", "dns")
            put("degraded", degraded)
            put("source", source)
            if (degraded) {
                put("degraded_reason", reasons.joinToString("；"))
                put("hint", "Android 的 DNS 由 netd 托管；拿到 netd 的 link properties 需要应用处于前台或具备网络查询权限。degraded=true 表示 dns_servers 不可信，不代表设备没有 DNS")
            }
            if (!degraded && reasons.isNotEmpty()) {
                put("notes", buildJsonArray { reasons.forEach { add(JsonPrimitive(it)) } })
            }
            put("dns_servers", buildJsonArray { servers.forEach { add(JsonPrimitive(it)) } })
            put("resolv_conf", buildJsonArray { resolvLines.forEach { add(JsonPrimitive(it)) } })
            put("dns_props", buildJsonArray { dnsProps.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return ToolResult.ok(text)
    }

    /**
     * 系统级真相：VpnService 建的 VPN 走策略路由，`ip route` 里常常看不到它的默认路由，
     * 只有 NetworkCapabilities 的 TRANSPORT_VPN 才可靠（null 表示读取失败，不作判断）。
     */
    private fun vpnTransport(ctx: ToolContext): Boolean? = try {
        val cm = ctx.appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    } catch (t: Throwable) {
        null
    }

    /** 从 dumpsys connectivity 文本里抠出 DNS 地址（IPv4 / IPv6）。 */
    private fun parseDnsAddresses(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val found = mutableListOf<String>()
        raw.lines().forEach { line ->
            val lower = line.lowercase()
            if (!lower.contains("dns")) return@forEach
            IPV4_PATTERN.findAll(line).forEach { m -> found.add(m.value) }
            IPV6_PATTERN.findAll(line).forEach { m -> found.add(m.value) }
        }
        return found.distinct().take(MAX_DNS_SERVERS)
    }

    /** getprop 输出里只保留取值真正是 IP 的条目。 */
    private fun parseIpProps(raw: String): List<String> {
        val propPattern = Regex("""\[([^\]]+)]\s*:\s*\[([^\]]*)]""")
        return raw.lines().mapNotNull { line ->
            val match = propPattern.find(line) ?: return@mapNotNull null
            val key = match.groupValues[1].trim()
            val value = match.groupValues[2].trim()
            if (value.isEmpty() || !IPV4_PATTERN.containsMatchIn(value)) null else "$key=$value"
        }.distinct().take(MAX_DNS_PROPS)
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
            put("degraded", notes.isNotEmpty())
            if (notes.isNotEmpty()) put("degraded_reason", notes.joinToString("；"))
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

    /** 内核自带、恒定存在的占位接口，不能当成 VPN 证据。 */
    private val KERNEL_PLACEHOLDER_IFACES = setOf(
        "tunl0", "ip_vti0", "ip6_vti0", "sit0", "gre0", "gretap0", "erspan0", "ip6tnl0",
    )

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
    private const val MAX_DNS_SERVERS = 8

    private const val ALL_TABLES_CMD = "ip route show table all"
    private const val MAIN_TABLE_CMD = "ip route show table main"

    private val IPV4_PATTERN = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")

    /** dumpsys 里 IPv6 DNS 常写成 /fd68:… 或以 ] 结尾，只认带冒号且至少四组的形式。 */
    private val IPV6_PATTERN = Regex("""\b(?:[0-9a-fA-F]{1,4}:){3,7}[0-9a-fA-F]{1,4}\b""")
    private const val MAX_DNS_PROPS = 20
    private const val MAX_RESOLV_LINES = 10
    private const val MAX_LINE_CHARS = 300

    /** 结构化列表的总字符预算，保证 JSON 文本留在 8 KiB 内。 */
    private const val CHAR_BUDGET = 6_000

    /** dns 的单条命令上限：DNS 数据小，3 秒拿不到就降级。 */
    private const val DNS_TIMEOUT_MS = 3_000

    /** dumpsys 输出很大，只抓 DNS 行并限量。 */
    private const val DUMPSYS_DNS_CMD = "dumpsys connectivity 2>/dev/null | grep -i dns | head -60"
}
