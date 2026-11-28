package io.github.jiang990.mimir.tools

import android.util.Base64
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.RandomAccessFile

/**
 * `file`（dev / dangerous）——读写/列目录/stat/删除，纯 Kotlin I/O（不起 shell）。
 *
 * `read` 单次上限 64 KiB（design.md §6.3）；`write` 先写 `.tmp` 再 rename，
 * 避免中途失败留下半个文件。v1 不做路径沙箱，改为每次调用记一条审计日志。
 */
object FileTool : MimirTool {

    override val name: String = "file"
    override val description: String =
        "读写/列目录/stat/删除文件；read 单次上限 64 KiB，write 用 Base64 并原子落盘，无路径沙箱且每次调用记日志"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.FILE)

    private const val MAX_READ_BYTES = 64 * 1024

    override fun mutating(args: JsonObject): Boolean {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        return op == "write" || op == "delete"
    }

    override fun validate(args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op == null) return "缺少参数 op（read|write|list|stat|delete）"
        if (op !in setOf("read","write","list","stat","delete")) return "op 非法：$op（可选 read|write|list|stat|delete）"
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("read", "write", "list", "stat", "delete").forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                })
                put("description", "read=读一段 / write=原子写 / list=列目录 / stat=元信息 / delete=删除文件或空目录")
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "绝对路径（v1 不做沙箱）")
            }
            putJsonObject("data_b64") {
                put("type", "string")
                put("description", "write 必填：文件内容的 Base64 编码")
            }
            putJsonObject("offset") {
                put("type", "integer")
                put("description", "read 起始偏移字节，默认 0")
                put("minimum", 0)
                put("default", 0)
            }
            putJsonObject("limit") {
                put("type", "integer")
                put("description", "read 本次最多读多少字节，默认 65536，上限 65536")
                put("minimum", 1)
                put("maximum", MAX_READ_BYTES)
                put("default", MAX_READ_BYTES)
            }
        }
        put("required", buildJsonArray { listOf("op", "path").forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return@withContext ToolResult.error("缺少参数 op（read|write|list|stat|delete）")
        val pathText = args.stringOrNull("path")?.trim()
        if (pathText.isNullOrBlank()) return@withContext ToolResult.error("缺少参数 path")

        val target = File(pathText)
        // v1 无沙箱：每次调用留一条审计记录（谁、什么操作、哪个路径）。
        LogBus.info("file op=$op path=$pathText", tool = name)

        try {
            when (op) {
                "read" -> read(target, args)
                "write" -> write(target, args)
                "list" -> list(target)
                "stat" -> stat(target)
                "delete" -> delete(target)
                else -> ToolResult.error("不支持的 op：$op（可选 read|write|list|stat|delete）")
            }
        } catch (t: Throwable) {
            ToolResult.error(
                buildJsonObject {
                    put("error", "$op 失败")
                    put("path", pathText)
                    put("detail", t.message ?: t.javaClass.simpleName)
                }.toString(),
            )
        }
    }

    private fun read(file: File, args: JsonObject): ToolResult {
        if (!file.exists()) return ToolResult.error("path 不存在：${file.absolutePath}")
        if (file.isDirectory) return ToolResult.error("path 是目录，read 只支持文件：${file.absolutePath}")

        val offset = (args.intOrNull("offset") ?: 0).coerceAtLeast(0)
        val limit = (args.intOrNull("limit") ?: MAX_READ_BYTES).coerceIn(1, MAX_READ_BYTES)
        val total = file.length()
        val start = offset.toLong().coerceAtMost(total)
        val want = minOf(limit.toLong(), total - start)
        val data = ByteArray(want.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(data)
        }
        return ToolResult.ok(
            buildJsonObject {
                put("path", file.absolutePath)
                put("offset", start)
                put("bytes_total", total)
                put("data_b64", Base64.encodeToString(data, Base64.NO_WRAP))
                put("truncated", start + want < total)
            }.toString(),
        )
    }

    private fun write(file: File, args: JsonObject): ToolResult {
        val dataB64 = args.stringOrNull("data_b64")
            ?: return ToolResult.error("write 需要参数 data_b64")
        val bytes = try {
            Base64.decode(dataB64, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            return ToolResult.error("data_b64 不是合法的 Base64：${e.message ?: "解码失败"}")
        }
        if (file.isDirectory) return ToolResult.error("path 是目录：${file.absolutePath}")

        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return ToolResult.error("无法创建父目录：${parent.absolutePath}")
        }
        // 先写同目录 .tmp 再 rename，保证目标文件要么是旧内容、要么是完整新内容。
        val tmp = File(parent ?: File("."), file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            // 某些实现 rename 不覆盖已存在文件：删掉目标再试一次。
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return ToolResult.error("写入失败：无法把临时文件重命名到 ${file.absolutePath}")
            }
        }
        return ToolResult.ok(
            buildJsonObject {
                put("path", file.absolutePath)
                put("bytes", bytes.size)
            }.toString(),
        )
    }

    private fun list(dir: File): ToolResult {
        if (!dir.exists()) return ToolResult.error("path 不存在：${dir.absolutePath}")
        if (!dir.isDirectory) return ToolResult.error("path 不是目录：${dir.absolutePath}")
        val children = dir.listFiles()
            ?: return ToolResult.error("目录不可读：${dir.absolutePath}")
        val entries = children.sortedBy { it.name }.take(2000)
        return ToolResult.ok(
            buildJsonObject {
                put("path", dir.absolutePath)
                put("entries", buildJsonArray {
                    entries.forEach { child ->
                        add(buildJsonObject {
                            put("name", child.name)
                            put("type", if (child.isDirectory) "dir" else "file")
                            put("size", child.length())
                            put("mtime", child.lastModified())
                        })
                    }
                })
                put("count", children.size)
            }.toString(),
        )
    }

    private fun stat(file: File): ToolResult {
        if (!file.exists()) return ToolResult.error("path 不存在：${file.absolutePath}")
        return ToolResult.ok(
            buildJsonObject {
                put("path", file.absolutePath)
                put("size", if (file.isDirectory) 0L else file.length())
                put("mtime", file.lastModified())
                put("is_dir", file.isDirectory)
            }.toString(),
        )
    }

    private fun delete(file: File): ToolResult {
        if (!file.exists()) return ToolResult.error("path 不存在：${file.absolutePath}")
        if (file.isDirectory) {
            val children = file.listFiles()
            if (children == null || children.isNotEmpty()) {
                return ToolResult.error("目录非空，拒绝删除：${file.absolutePath}（最多支持空目录）")
            }
        }
        if (!file.delete()) return ToolResult.error("删除失败：${file.absolutePath}")
        return ToolResult.ok(
            buildJsonObject {
                put("path", file.absolutePath)
                put("deleted", true)
            }.toString(),
        )
    }
}
