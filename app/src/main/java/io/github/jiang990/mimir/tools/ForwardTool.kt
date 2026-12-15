package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * `forward`（dev / dangerous）——**设备侧** TCP 端口转发（design.md §0.1 / §5）。
 *
 * 不是 `adb forward`：adb 的转发是主机侧 adb server 干的活，设备本机没有这样的客户端，
 * Root / Shizuku 也变不出来。这里改成在设备上起一个 socat 代理进程，以当前特权后端身份运行：
 *
 * ```
 * socat TCP-LISTEN:<local>,fork,reuseaddr,bind=127.0.0.1 TCP:<host>:<port>
 * ```
 *
 * - 默认只 bind `127.0.0.1`（仅本机可达）；`allow_lan=true` 才 bind `0.0.0.0`，对局域网开放；
 * - socat 必须已在设备上（`command -v socat`，或 `/data/local/tmp/socat` 可执行）；**不会自动下载安装**，
 *   找不到就返回 `code="socat_not_available"`，绝不伪造成功；
 * - 进程登记在进程内表 [forwards]（端口 → 条目），`remove` 按表杀进程并清理；
 *   表不落盘，应用进程重启后条目丢失（残留进程需手工 kill）；
 * - `list` 仍读 `/proc/net/tcp`、`/proc/net/tcp6` 列系统监听端口，并额外列出本工具建的转发。
 */
object ForwardTool : MimirTool {

    override val name: String = "forward"
    override val description: String =
        "端口转发：在设备侧建立 TCP 代理（socat）；默认仅监听 127.0.0.1，allow_lan=true 才会对局域网开放。" +
            "list=列本机监听端口与已建转发 / add=建转发（需设备上有 socat）/ remove=按 local 端口删除转发"
    override val shortDescription: String = "管理设备侧 TCP 端口转发（需 socat）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.FORWARD)

    /** 进程内转发登记表：local 端口 → 条目。进程生命周期即表生命周期。 */
    private val forwards = ConcurrentHashMap<Int, ForwardEntry>()

    /** host 允许的字符集：只放行主机名 / IPv4 / IPv6 字面量，杜绝 shell 注入。 */
    private val REMOTE_HOST_PATTERN = Regex("^[A-Za-z0-9_.:%-]+$")

    /** 端口合法区间：0 拒绝（socat 需要固定监听端口，0 也无法作为转发表的键）。 */
    private val PORT_RANGE = 1..65535

    /**
     * 规范端口写法：可选前导 0 只有 "0" 本身，其余必须 [1-9] 开头、最多 5 位。
     *
     * 不做 trim、不认正号/小数点/十六进制：转发表键是 Int，只要接受任何非精确写法，
     * `add` 与 `remove` 的键匹配就会出现歧义（例如 "8090" 与 "8090.0"）。
     */
    private val CANONICAL_PORT = Regex("^(0|[1-9]\\d{0,4})$")

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（list|add|remove）"
        if (op !in setOf("list", "add", "remove")) return "op 非法：$op（可选 list|add|remove）"
        when (op) {
            "list" -> {
                val extra = args.keys - "op"
                if (extra.isNotEmpty()) return "op=list 不接受额外参数：${extra.joinToString()}"
            }

            "add" -> {
                when (val localArg = readPortArg(args, "local")) {
                    is PortArg.Missing -> return "op=add 需要参数 local"
                    is PortArg.WrongType -> return wrongTypeMessage("local", localArg)
                    is PortArg.Invalid -> return "local 端口非法：${localArg.raw}（应为十进制整数 1..65535，不接受前导零、正号或小数点）"
                    is PortArg.Ok -> Unit
                }
                if ("remote" !in args) return "op=add 需要参数 remote"
                val remoteElement = args["remote"]
                val remotePrimitive = remoteElement as? JsonPrimitive
                if (remotePrimitive == null || !remotePrimitive.isString) {
                    return wrongTypeMessage(
                        "remote",
                        PortArg.WrongType(
                            kind = if (remotePrimitive?.isString == false) "布尔/数字" else "非字符串",
                            raw = remoteElement.toString(),
                        ),
                    )
                }
                validateRemote(remotePrimitive.content.trim())?.let { return it }
                // allow_lan 可选，只接受真正的布尔值
                val allowLanElement = args["allow_lan"] ?: return null
                val allowLanPrimitive = allowLanElement as? JsonPrimitive
                if (allowLanPrimitive == null || !allowLanPrimitive.isString && allowLanPrimitive.content !in setOf("true", "false")) {
                    return "allow_lan 需为布尔值"
                }
                return null
            }

            "remove" -> {
                val port = when (val localArg = readPortArg(args, "local")) {
                    is PortArg.Missing -> return "op=remove 需要参数 local"
                    is PortArg.WrongType -> return wrongTypeMessage("local", localArg)
                    is PortArg.Invalid -> return "local 端口非法：${localArg.raw}（应为十进制整数 1..65535，不接受前导零、正号或小数点）"
                    is PortArg.Ok -> localArg.port
                }
                // 转发表在进程内 [forwards]：端口不在表里就没什么可删的。
                // 必须在 validate() 里拦（签发批准令牌之前），否则审阅者会收到一张
                // 「删除一个不存在的转发」的申请，批准后才由 call() 报失败。
                if (!forwards.containsKey(port)) {
                    return "forward_not_found: 没有端口 $port 的转发记录" +
                        "（只清理本进程建立的转发；系统监听端口不归本工具管）"
                }
            }
        }
        return null
    }

    private sealed class PortArg {
        data class Ok(val port: Int) : PortArg()
        data class Missing(val key: String) : PortArg()
        data class WrongType(val kind: String, val raw: String) : PortArg()
        data class Invalid(val raw: String) : PortArg()
    }

    private fun readPortArg(args: JsonObject, key: String): PortArg {
        val element = args[key] ?: return PortArg.Missing(key)
        val primitive = element as? JsonPrimitive
            ?: return PortArg.WrongType(kind = "非字符串", raw = element.toString())
        if (!primitive.isString) {
            return PortArg.WrongType(kind = if (primitive.content.toIntOrNull() != null) "数字" else "布尔", raw = primitive.content)
        }
        val raw = primitive.content
        val port = parsePort(raw) ?: return PortArg.Invalid(raw)
        return PortArg.Ok(port)
    }

    private fun wrongTypeMessage(key: String, arg: PortArg.WrongType): String =
        "$key 需为字符串整数（当前为${arg.kind} ${arg.raw}）；端口 ${PORT_RANGE.first}..${PORT_RANGE.last} 需以字符串传入"

    /**
     * remote 必须是 `host:port`（也接受 `tcp:host:port` 的写法，等价）。
     *
     * adb 专属规格（localabstract / localreserved / localfilesystem / jdwp / udp）在这里没有意义，
     * 明确拒绝而不是静默当成 host 处理。
     */
    private fun validateRemote(remote: String): String? {
        if (remote.isBlank()) return "remote 不能为空"
        val body = remote.removePrefix("tcp:").ifBlank { remote }
        val lower = body.lowercase()
        if (lower.startsWith("localabstract:") || lower.startsWith("localreserved:") ||
            lower.startsWith("localfilesystem:") || lower.startsWith("jdwp:") || lower.startsWith("udp:")
        ) {
            return "remote 非法：$remote（设备侧 socat 代理只支持 host:port，不支持 adb 专属规格）"
        }
        val colon = body.lastIndexOf(':')
        if (colon <= 0 || colon == body.lastIndex) {
            return "remote 非法：$remote（应为 host:port，如 10.0.0.5:3306）"
        }
        val host = body.substring(0, colon).trim().trim('[', ']')
        // 不做 trim：remote 端口与 local 用同一套规范写法，非精确写法直接拒
        val portText = body.substring(colon + 1)
        if (host.isEmpty()) return "remote host 不能为空：$remote"
        if (!REMOTE_HOST_PATTERN.matches(host)) return "remote host 含非法字符：$host"
        parsePort(portText) ?: return "remote 端口非法：$remote（应为十进制整数 1..65535，不接受前导零、正号或小数点）"
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("list", "add", "remove").forEach {
                        add(JsonPrimitive(it))
                    }
                })
                put("description", "list=列本机监听端口与已建转发 / add=建设备侧 TCP 代理 / remove=按 local 端口删除转发")
            }
            putJsonObject("local") {
                put("type", "string")
                put("description", "本机监听端口，十进制整数 1..65535（add/remove 必填）；不接受前导零、正号、小数点或尾随空格")
            }
            putJsonObject("remote") {
                put("type", "string")
                put("description", "目标地址 host:port（仅 add 使用；如 10.0.0.5:3306、tcp:10.0.0.5:3306）")
            }
            putJsonObject("allow_lan") {
                put("type", "boolean")
                put("description", "为 true 时监听 0.0.0.0（对局域网开放）；默认 false 只监听 127.0.0.1")
                put("default", false)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("op")) })
    }

    /**
     * 审批卡片的结构化 preview：只读参数与进程内转发表，不执行任何命令、不改设备状态。
     *
     * 以前 `forward` 的 preview 是 null，审阅者只看到一句「建立端口转发」就点确认，
     * 看不到会监听在哪个地址、是否对局域网开放。这里把 `add` / `remove` 的关键字段摊开：
     * `add` 回显 bind 与 allow_lan（allow_lan=false 时 bind 固定为 127.0.0.1）；
     * `remove` 从登记表回显将被删除的那条转发的目标与 pid。
     *
     * 接入点在 UndoStore.preview 的 `when (tool.name)` 里加一条
     * `"forward" -> ForwardTool.preview(args)`；工具侧不依赖 Context，可直接调用。
     */
    fun preview(args: JsonObject): JsonObject? {
        val op = args.stringOrNull("op")?.trim()?.lowercase() ?: return null
        if (op != "add" && op != "remove") return null
        // 端口可能以字符串或数字到达（不同客户端习惯不同），预览不能因为类型就退化成 null：
        // 上一轮正是这样让「对局域网开放」的卡片丢了结构化字段。
        val localPort = (args["local"] as? JsonPrimitive)?.content?.let { parsePort(it) }
            ?: return null
        return when (op) {
            "add" -> {
                val remoteRaw = args.stringOrNull("remote")?.trim().orEmpty()
                val body = remoteRaw.removePrefix("tcp:")
                val colon = body.lastIndexOf(':')
                val host = if (colon > 0) body.substring(0, colon).trim().trim('[', ']') else ""
                val remotePort = if (colon > 0) parsePort(body.substring(colon + 1)) else null
                val allowLan = args.booleanOrNull("allow_lan") ?: false
                buildJsonObject {
                    put("operation", "新增端口转发")
                    put("local", localPort.toString())
                    if (host.isNotEmpty() && remotePort != null) {
                        put("remote", "$host:$remotePort")
                    } else {
                        // 解析不了也照样给出预览：宁可显示原文，也不让安全字段消失
                        put("remote", remoteRaw)
                        put("remote_parsed", false)
                    }
                    put("listen_address", if (allowLan) "0.0.0.0" else "127.0.0.1")
                    put("scope", if (allowLan) "lan" else "loopback")
                    put("allow_lan", allowLan)
                    if (allowLan) {
                        put("warning", "监听 0.0.0.0：同网段任意主机都能访问该端口，转发目标可能被未授权设备使用")
                    }
                }
            }
            else -> {
                val entry = forwards[localPort]
                buildJsonObject {
                    put("operation", "删除端口转发")
                    put("local", localPort.toString())
                    put("scope", "loopback")
                    put("registered", entry != null)
                    if (entry != null) {
                        put("remote", "${entry.remoteHost}:${entry.remotePort}")
                        put("listen_address", entry.bindAddress)
                        put("allow_lan", entry.bindAddress == "0.0.0.0")
                        if (entry.pid != null) put("pid", entry.pid) else put("pid", JsonNull)
                    }
                }
            }
        }
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（list|add|remove）")
        val local = args.stringOrNull("local")?.takeIf { it.isNotBlank() }
        // remote 同样不做 trim：端口写法必须精确，validate() 已按同一套规则拦过
        val remote = args.stringOrNull("remote")?.takeIf { it.isNotBlank() }

        return when (op) {
            "list" -> list(ctx, local)
            "add" -> add(ctx, local, remote, args.booleanOrNull("allow_lan") ?: false)
            "remove" -> remove(ctx, local)
            else -> ToolResult.error("不支持的 op：$op（可选 list|add|remove）")
        }
    }

    // ---------------------------------------------------------------- add

    private suspend fun add(ctx: ToolContext, local: String?, remote: String?, allowLan: Boolean): ToolResult {
        val localPort = local?.let { parsePort(it) }
            ?: return ToolResult.error("op=add 需要合法的 local 端口（1..65535）")

        val remoteSpec = remote ?: return ToolResult.error("op=add 需要 remote（host:port）")

        val body = remoteSpec.removePrefix("tcp:")
        val colon = body.lastIndexOf(':')
        if (colon <= 0 || colon == body.lastIndex) {
            return ToolResult.error("remote 非法：$remoteSpec（应为 host:port）")
        }
        val host = body.substring(0, colon).trim().trim('[', ']')
        val remotePort = parsePort(body.substring(colon + 1)) ?: return ToolResult.error("remote 端口非法：$remoteSpec")

        val socat = resolveSocat(ctx) ?: return socatNotAvailable(ctx, localPort, remoteSpec)

        val bindAddress = if (allowLan) "0.0.0.0" else "127.0.0.1"
        val command = "nohup ${quote(socat)} TCP-LISTEN:$localPort,fork,reuseaddr,bind=$bindAddress " +
            "TCP:$host:$remotePort >/dev/null 2>&1 & echo \$!"

        val result = ctx.shell.run(command, timeoutMs = 8_000)
        if (result.timedOut || result.busy) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "socat_start_timeout")
                    put("op", "add")
                    put("local", localPort)
                    put("remote", "$host:$remotePort")
                    put("command", command)
                    put("reason", if (result.timedOut) "启动 socat 超时（8s）" else "shell 通道忙，本次未执行")
                }.toString(),
            )
        }
        val pid = result.stdout.trim().lineSequence().lastOrNull { it.trim().toIntOrNull() != null }
            ?.trim()?.toIntOrNull()

        val entry = ForwardEntry(
            localPort = localPort,
            bindAddress = bindAddress,
            remoteHost = host,
            remotePort = remotePort,
            pid = pid,
            command = command,
        )
        forwards[localPort] = entry

        return ToolResult.ok(
            buildJsonObject {
                put("code", "ok")
                put("op", "add")
                put("local", localPort)
                put("bind", bindAddress)
                put("remote", "$host:$remotePort")
                put("allow_lan", allowLan)
                if (pid == null) put("pid", JsonNull) else put("pid", pid)
                put("command", command)
                put("socat", socat)
                put("note",
                    "设备侧 socat TCP 代理已启动（运行在 ${ctx.backend.level.label} 身份下）；" +
                        "登记表只在应用进程内，进程重启后条目会丢失，残留进程需手工 kill")
                if (allowLan) put("warning", "监听 0.0.0.0：同网段设备都能访问该端口")
            }.toString(),
        )
    }

    /** 找 socat：优先 PATH 里的，其次 /data/local/tmp/socat。找不到返回 null（不自动安装）。 */
    private suspend fun resolveSocat(ctx: ToolContext): String? {
        val probe = ctx.shell.run(
            "command -v socat 2>/dev/null; [ -x /data/local/tmp/socat ] && echo /data/local/tmp/socat",
            timeoutMs = 5_000,
        )
        if (probe.timedOut || probe.busy) return null
        return probe.stdout.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.contains("not found") }
    }

    private fun socatNotAvailable(ctx: ToolContext, localPort: Int, remote: String): ToolResult =
        ToolResult.error(
            buildJsonObject {
                put("code", "socat_not_available")
                put("op", "add")
                put("local", localPort)
                put("remote", remote)
                put("backend", ctx.backend.level.label)
                put("reason", "设备上找不到 socat：command -v socat 无输出，/data/local/tmp/socat 不存在或不可执行")
                put("hint",
                    "请自行在设备上提供 socat 可执行文件（例如放到 /data/local/tmp/socat 并 chmod 755）后重试；" +
                        "本工具不会自动下载或安装任何东西")
            }.toString(),
        )

    // ---------------------------------------------------------------- remove

    private suspend fun remove(ctx: ToolContext, local: String?): ToolResult {
        val localPort = local?.let { parsePort(it) }
            ?: return ToolResult.error("op=remove 需要合法的 local 端口")
        val entry = forwards.remove(localPort)
            ?: return ToolResult.error(
                buildJsonObject {
                    put("code", "forward_not_found")
                    put("op", "remove")
                    put("local", localPort)
                    put("reason", "没有该端口的转发记录（只清理本进程建立过的转发；系统监听端口不归本工具管）")
                }.toString(),
            )

        val pid = entry.pid
            ?: return ToolResult.ok(
                buildJsonObject {
                    put("code", "no_pid")
                    put("op", "remove")
                    put("local", localPort)
                    put("removed", false)
                    put("note", "登记条目里没有 pid（启动时没解析到），已从登记表移除，进程可能需要手工 kill")
                }.toString(),
            )

        ctx.shell.run("kill $pid", timeoutMs = 5_000)
        val alive = ctx.shell.run("kill -0 $pid 2>/dev/null && echo alive", timeoutMs = 5_000)
        val stillAlive = alive.stdout.contains("alive")

        return ToolResult.ok(
            buildJsonObject {
                put("code", "ok")
                put("op", "remove")
                put("local", localPort)
                put("pid", pid)
                put("removed", !stillAlive)
                if (stillAlive) put("note", "kill $pid 后进程仍在；可能需要特权身份手动 kill -9")
            }.toString(),
        )
    }

    // ---------------------------------------------------------------- list

    private suspend fun list(ctx: ToolContext, local: String?): ToolResult {
        val result = ctx.shell.run("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null", timeoutMs = 10_000)
        if (result.timedOut) return ToolResult.error("读取 /proc/net/tcp 超时")
        if (result.busy) return ToolResult.error("shell 通道忙，未能读取 /proc/net/tcp")
        if (result.exitCode != 0 || result.stdout.isBlank()) {
            return ToolResult.error(
                buildJsonObject {
                    put("error", "无法读取 /proc/net/tcp")
                    put("stderr", result.stderr.ifBlank { "exit_code=${result.exitCode}" })
                }.toString(),
            )
        }

        val wantedPort = local?.let { parsePort(it) }
        val listeners = result.stdout.lineSequence()
            .drop(1) // 跳过表头
            .mapNotNull { parseListener(it) }
            .filter { entry -> wantedPort == null || entry.port == wantedPort }
            .distinctBy { it.port }
            .sortedBy { it.port }
            .take(500)
            .toList()

        val tracked = forwards.values
            .filter { wantedPort == null || it.localPort == wantedPort }
            .sortedBy { it.localPort }

        return ToolResult.ok(
            buildJsonObject {
                put("backend", ctx.backend.level.label)
                put("listeners", buildJsonArray {
                    listeners.forEach { entry ->
                        add(buildJsonObject {
                            put("port", entry.port)
                            put("address", entry.address)
                            put("protocol", entry.protocol)
                            put("uid", entry.uid)
                            put("state", "LISTEN")
                        })
                    }
                })
                put("count", listeners.size)
                put("forwards", buildJsonArray {
                    tracked.forEach { entry ->
                        add(buildJsonObject {
                            put("local", entry.localPort)
                            put("bind", entry.bindAddress)
                            put("remote", "${entry.remoteHost}:${entry.remotePort}")
                            if (entry.pid == null) put("pid", JsonNull) else put("pid", entry.pid)
                            put("command", entry.command)
                        })
                    }
                })
                put("forward_count", tracked.size)
                put("note",
                    "listeners 来自 /proc/net/tcp；forwards 是本进程用 socat 建的设备侧代理（默认只监听 127.0.0.1）")
            }.toString(),
        )
    }

    private data class Listener(
        val port: Int,
        val address: String,
        val protocol: String,
        val uid: Int,
    )

    private data class ForwardEntry(
        val localPort: Int,
        val bindAddress: String,
        val remoteHost: String,
        val remotePort: Int,
        val pid: Int?,
        val command: String,
    )

    /**
     * /proc/net/tcp 一行形如：
     * `0: 00000000:1F90 00000000:0000 0A ... 1000 0 12345 ...`
     * 字段：0=sl，1=local(hex ip:hex port)，2=remote，3=st（0A=LISTEN），7=uid。
     */
    private fun parseListener(line: String): Listener? {
        val fields = line.trim().split(Regex("\\s+"))
        if (fields.size < 8) return null
        if (!fields[3].equals("0A", ignoreCase = true)) return null
        val localParts = fields[1].split(':')
        if (localParts.size != 2) return null
        val port = localParts[1].toIntOrNull(16) ?: return null
        val ipHex = localParts[0]
        val address = when (ipHex.length) {
            8 -> hexToIpv4(ipHex)
            32 -> "[" + hexToIpv6(ipHex) + "]"
            else -> ipHex
        }
        val uid = fields[7].toIntOrNull() ?: -1
        val protocol = if (ipHex.length == 32) "tcp6" else "tcp"
        return Listener(port, address, protocol, uid)
    }

    private fun hexToIpv4(hex: String): String {
        val value = hex.toLongOrNull(16) ?: return hex
        // /proc 里是小端序：每 8 bit 按字面顺序还原。
        return listOf(
            (value and 0xFF).toString(),
            ((value shr 8) and 0xFF).toString(),
            ((value shr 16) and 0xFF).toString(),
            ((value shr 24) and 0xFF).toString(),
        ).joinToString(".")
    }

    private fun hexToIpv6(hex: String): String {
        // 32 个 hex 字符 = 16 字节，4 个一组（小端字内顺序）拼成冒号分隔。
        return (0 until 4).joinToString(":") { group ->
            val chunk = hex.substring(group * 8, group * 8 + 8)
            val value = chunk.toLongOrNull(16) ?: 0L
            (0 until 4).joinToString("") { i ->
                "%02x".format((value shr (8 * i)) and 0xFF)
            }.chunked(4).joinToString(":")
        }
    }

    /**
     * 接受纯端口号，或 `tcp:8080` / `tcp:8080->tcp:80` 这类写法，取其中第一个数字。
     *
     * 纯数字串按严格解析：`"12abc"` 这种带尾部垃圾的输入不接受，避免把
     * 一个看起来像端口的错误参数当成合法值转发出去。
     */
    private fun parsePort(text: String): Int? {
        // 精确匹配：不 trim、不取子串，避免 "8080 " / "08080" / "+8080" / "8080.0" 混进键
        if (!CANONICAL_PORT.matches(text)) return null
        val port = text.toIntOrNull() ?: return null
        return port.takeIf { it in PORT_RANGE }
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
