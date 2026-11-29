package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `forward`（dev / dangerous）——`adb forward` 端口转发（design.md §0.1 / §5）。
 *
 * 真实可用性（如实说明）：`adb forward` 是 **adb 主机侧** 的命令，必须有一个
 * 与设备 adbd 建立了连接的 ADB 客户端才能执行；设备本机上不存在这样的客户端，
 * 因此 Root / Shizuku 后端都**无法**创建转发。design.md §5 也把 `forward`
 * 归给 ADB 后端（M6 才接入）。
 *
 * 所以当前实现：
 * - `list`：读 `/proc/net/tcp`、`/proc/net/tcp6`，返回监听中的端口（可选按 local 过滤）；
 * - `add` / `remove`：明确返回 error「当前后端不支持 forward」，不伪造成功。
 */
object ForwardTool : MimirTool {

    override val name: String = "forward"
    override val description: String =
        "端口转发查询：list 列出本机监听端口；add/remove 需要 ADB 后端（当前未接入，会明确报不支持）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.FORWARD)

    override fun validate(args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（list|add|remove）"
        if (op !in setOf("list", "add", "remove")) return "op 非法：$op（可选 list|add|remove）"
        val local = args.stringOrNull("local")?.trim()
        val remote = args.stringOrNull("remote")?.trim()
        when (op) {
            "list" -> {
                val extra = args.keys - "op"
                if (extra.isNotEmpty()) return "op=list 不接受额外参数：${extra.joinToString()}"
            }

            "add" -> {
                if (local.isNullOrBlank()) return "op=add 需要参数 local"
                parsePort(local) ?: return "local 端口非法：$local（应为 1–65535）"
                if (remote.isNullOrBlank()) return "op=add 需要参数 remote"
                validateRemote(remote)?.let { return it }
            }

            "remove" -> {
                if (local.isNullOrBlank()) return "op=remove 需要参数 local"
                parsePort(local) ?: return "local 端口非法：$local（应为 1–65535）"
            }
        }
        return null
    }

    /**
     * remote 既可能是 adb 规格（tcp:8080 / tcp:host:8080 / localabstract:name 等），
     * 也可能是裸的 host:port / port；这里按实际写法分别校验，不把合法用法拦死。
     */
    private fun validateRemote(remote: String): String? {
        val knownSpecs = setOf("tcp", "udp", "localabstract", "localreserved", "localfilesystem", "jdwp")
        val prefix = remote.substringBefore(':', missingDelimiterValue = "").lowercase()
        if (prefix in knownSpecs) {
            val rest = remote.substringAfter(':', missingDelimiterValue = "")
            if (rest.isBlank()) return "remote 非法：$remote（应为 $prefix:<值>）"
            if (prefix == "tcp" || prefix == "udp") {
                val portText = rest.substringAfterLast(':')
                if (parsePort(portText) == null) return "remote 端口非法：$remote（应为 1–65535）"
                if (rest.contains(':') && rest.substringBeforeLast(':').isBlank()) {
                    return "remote host 不能为空：$remote"
                }
            }
            return null
        }
        if (remote.contains(':')) {
            val host = remote.substringBeforeLast(':')
            val portText = remote.substringAfterLast(':')
            if (host.isBlank()) return "remote host 不能为空：$remote"
            if (parsePort(portText) == null) return "remote 端口非法：$remote（应为 1–65535）"
            return null
        }
        if (parsePort(remote) == null) {
            return "remote 非法：$remote（应为 host:port / tcp:port 等，端口 1–65535）"
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("list", "add", "remove").forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                })
                put("description", "list=列监听端口 / add=创建转发（需 ADB 后端）/ remove=删除转发（需 ADB 后端）")
            }
            putJsonObject("local") {
                put("type", "string")
                put("description", "本地端口（如 8080）；list 时只显示该端口，add/remove 时用于标识规则")
            }
            putJsonObject("remote") {
                put("type", "string")
                put("description", "远端地址（如 tcp:8080 或 localabstract:xxx）；仅 add 使用")
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（list|add|remove）")
        val local = args.stringOrNull("local")?.trim()?.takeIf { it.isNotBlank() }
        val remote = args.stringOrNull("remote")?.trim()?.takeIf { it.isNotBlank() }

        return when (op) {
            "list" -> list(ctx, local)
            "add" -> unsupported(ctx, op, local, remote)
            "remove" -> unsupported(ctx, op, local, remote)
            else -> ToolResult.error("不支持的 op：$op（可选 list|add|remove）")
        }
    }

    private fun unsupported(ctx: ToolContext, op: String, local: String?, remote: String?): ToolResult {
        val reason = if (ctx.backend.level == Level.ADB) {
            "ADB 后端的 forward 尚未接入（design.md §5 规划在 M6）"
        } else {
            "当前后端（${ctx.backend.level.label}）不支持 forward：adb forward 是主机侧命令，" +
                "设备本机没有与 adbd 连接的 ADB 客户端，Root/Shizuku 也无法创建转发"
        }
        return ToolResult.error(
            buildJsonObject {
                put("error", "端口转发不可用")
                put("supported", false)
                put("op", op)
                put("backend", ctx.backend.level.label)
                put("local", local ?: "")
                put("remote", remote ?: "")
                put("reason", reason)
                put("hint", "需要转发时请改用外部 adb：在电脑上执行 adb forward tcp:<local> <remote>")
            }.toString(),
        )
    }

    private suspend fun list(ctx: ToolContext, local: String?): ToolResult {
        val result = ctx.shell.run("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null", timeoutMs = 10_000)
        if (result.timedOut) return ToolResult.error("读取 /proc/net/tcp 超时")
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
                put("note", "forward 的 add/remove 需要 ADB 后端；这里只报告本机监听端口")
            }.toString(),
        )
    }

    private data class Listener(
        val port: Int,
        val address: String,
        val protocol: String,
        val uid: Int,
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
     * 纯数字串按严格解析：`"12abc"` 这种带尾部垃圾的输入不接受，避免 `forward add` 把
     * 一个看起来像端口的错误参数当成合法值转发出去。
     */
    private fun parsePort(text: String): Int? {
        val trimmed = text.trim()
        trimmed.toIntOrNull()?.let { return it.takeIf { port -> port in 1..65535 } }
        return Regex("(\\d{1,5})").find(trimmed)?.value?.toIntOrNull()?.takeIf { it in 1..65535 }
    }
}
