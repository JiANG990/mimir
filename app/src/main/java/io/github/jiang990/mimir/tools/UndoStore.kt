package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 破坏性操作的快照与撤销（不是分布式事务，是「预检 + 快照 + 撤销令牌」）。
 *
 * 规则：
 * - 能备份的（file write 覆盖、file delete、settings put）在执行前落快照，给 `undo_id`；
 * - 备份不了或不可逆的（uninstall、pm clear、monkey、超大文件）如实标 `reversible:false`，
 *   并在 `rollback_limitation` 里写清楚丢了什么，绝不假装能回滚；
 * - 快照默认保留 24 小时，超时清理，不无上限占存储；
 * - 快照目录在 cacheDir/undo/<id>/，`meta.json` + `backup.bin`。
 */
object UndoStore {

    private const val TTL_MS = 24 * 60 * 60 * 1000L
    private const val MAX_BACKUP_BYTES = 16L * 1024 * 1024
    private const val MAX_ENTRIES = 100

    private val seq = AtomicLong(0)

    /** 一次快照的结果：给调用方的 undo_id + 是否真的可回滚。 */
    class Snapshot(
        val undoId: String?,
        val reversible: Boolean,
        val note: String,
    )

    private data class Meta(
        val id: String,
        val tool: String,
        val op: String,
        val target: String,
        val kind: String,
        val reversible: Boolean,
        val createdAt: Long,
        val note: String,
        val extra: JsonObject,
        /** 是否已经执行过撤销：已执行的撤销点不能再应用一次（会把已恢复的数据再删一次）。 */
        val applied: Boolean = false,
    )

    /** 撤销点查询结果：用于在签发批准令牌之前判断「不存在 / 已执行 / 已过期」。 */
    enum class UndoState { OK, APPLIED, EXPIRED, MISSING }

    /**
     * 只查单条撤销记录的状态，不读备份内容。
     *
     * `validate()` 没有 ToolContext，只能拿到 Application 的 cacheDir，所以这里接受
     * 目录而不是 ToolContext；目录布局与 [root] 完全一致（`<cacheDir>/undo/<id>/meta.json`）。
     */
    fun check(cacheDir: File, id: String): UndoState {
        if (!UNDO_ID_REGEX.matches(id)) return UndoState.MISSING
        val base = File(cacheDir, "undo").canonicalFile
        val dir = File(base, id).canonicalFile
        if (dir.parentFile != base) return UndoState.MISSING
        val meta = readMeta(dir) ?: return UndoState.MISSING
        if (meta.applied) return UndoState.APPLIED
        if (now() - meta.createdAt > TTL_MS) return UndoState.EXPIRED
        return UndoState.OK
    }

    private fun root(ctx: ToolContext): File = File(ctx.appContext.cacheDir, "undo").apply { mkdirs() }

    /**
     * 安全解析快照目录：id 必须符合 `yyyyMMdd-HHmmss-<序号>`，且 canonical 路径必须仍在
     * undo 根目录下（防 `../../` 路径穿越读出任意 meta.json）。
     */
    private fun snapshotDir(ctx: ToolContext, id: String): File? {
        if (!UNDO_ID_REGEX.matches(id)) return null
        val base = root(ctx).canonicalFile
        val dir = File(base, id).canonicalFile
        return dir.takeIf { it.parentFile == base }
    }

    private fun newId(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "$stamp-${seq.incrementAndGet()}"
    }

    /**
     * 执行前快照。`tool` / `op` / `args` 与真实执行完全一致，
     * 调用方必须用返回的 undo_id 才能在 [apply] 里还原。
     */
    suspend fun snapshot(ctx: ToolContext, tool: MimirTool, args: JsonObject): Snapshot {
        cleanup(ctx)
        val op = args.stringOrNull("op")?.trim()?.lowercase().orEmpty()
        return when (tool.name) {
            "file" -> when (op) {
                "write" -> snapshotFileWrite(ctx, args)
                "delete" -> snapshotFileDelete(ctx, args)
                else -> Snapshot(null, true, "只读操作，无需快照")
            }
            "settings" -> when (op) {
                "put" -> snapshotSetting(ctx, args)
                else -> Snapshot(null, true, "只读操作，无需快照")
            }
            "pkg_manage" -> snapshotPkg(ctx, op, args)
            else -> Snapshot(null, false, "该工具没有快照能力，执行后不可自动回滚")
        }
    }

    /**
     * 执行前的差异预览：只读，不落备份。放在批准令牌里，让审阅者看到「会改什么」。
     */
    suspend fun preview(ctx: ToolContext, tool: MimirTool, args: JsonObject): JsonObject? {
        val op = args.stringOrNull("op")?.trim()?.lowercase().orEmpty()
        return try {
            when (tool.name) {
                "file" -> when (op) {
                    "write" -> {
                        val path = args.stringOrNull("path")?.trim().orEmpty()
                        val f = File(path)
                        val existed = f.exists() && f.isFile
                        buildJsonObject {
                            put("operation", "覆盖写入文件")
                            put("path", path)
                            put("existed_before", existed)
                            put("old_size", if (existed) f.length() else 0L)
                            put("reversible", true)
                        }
                    }
                    "delete" -> {
                        val path = args.stringOrNull("path")?.trim().orEmpty()
                        // 目录不能用 java.io 判定（应用身份看不到 root 路径），统一走特权通道
                        val isDir = PrivilegedFs.isDir(ctx, path)
                        val exists = isDir || PrivilegedFs.exists(ctx, path)
                        val bytes = when {
                            !exists -> 0L
                            isDir -> PrivilegedFs.duBytes(ctx, path)
                            else -> PrivilegedFs.size(ctx, path)
                        }
                        // duBytes/size 返回负数 = 统计不可知（例如 du / 超时或跳过），不能报成 0 字节
                        val sizeUnknown = exists && bytes < 0L
                        buildJsonObject {
                            put("operation", if (isDir) "删除目录（不可回滚）" else "删除文件")
                            put("path", path)
                            put("exists", exists)
                            put("is_dir", isDir)
                            if (sizeUnknown) {
                                put("size_bytes", JsonNull)
                                put("size_unknown", true)
                            } else {
                                put("size_bytes", bytes.coerceAtLeast(0L))
                            }
                            // 目录删除无法整体快照，不能给审阅者 reversible:true 的错觉
                            put("reversible", !isDir)
                            if (isDir) {
                                put(
                                    "rollback_limitation",
                                    if (sizeUnknown) {
                                        "目录不可整体快照（体积未能统计，可能非常大），删除后无法恢复"
                                    } else {
                                        "目录不可整体快照（当前 $bytes 字节），删除后无法恢复"
                                    },
                                )
                            }
                        }
                    }
                    else -> null
                }
                "settings" -> if (op == "put") {
                    val ns = args.stringOrNull("ns").orEmpty()
                    val key = args.stringOrNull("key").orEmpty()
                    val before = try {
                        val r = ctx.shell.run("settings get $ns '$key' 2>/dev/null", 5_000)
                        r.stdout.trim().takeIf { it.isNotEmpty() && it != "null" }
                    } catch (t: Throwable) {
                        null
                    }
                    buildJsonObject {
                        put("operation", "修改设置")
                        put("key", "$ns/$key")
                        put("value_before", before ?: "（未设置）")
                        put("value_after", args.stringOrNull("value") ?: "")
                        put("reversible", true)
                    }
                } else null
                "pkg_manage" -> {
                    val pkg = args.stringOrNull("package").orEmpty()
                    val clear = args.booleanOrNull("clear") == true
                    buildJsonObject {
                        put("operation", "包管理 $op")
                        put("package", pkg)
                        put("clears_data", clear)
                        put("reversible", op in setOf("disable", "enable", "stop"))
                        if (op == "uninstall") put("data_loss", "应用与其数据将被删除，本工具没有 APK 备份")
                    }
                }
                "shell", "su_shell" -> buildJsonObject {
                    put("operation", "执行任意 shell 命令（无快照能力）")
                    put("cmd", args.stringOrNull("cmd").orEmpty())
                    put("reversible", false)
                    put("rollback_limitation", "任意命令可能删除/写入/清空任意数据，无法预先快照，执行后不可回滚")
                }
                "input" -> buildJsonObject {
                    put("operation", "注入输入事件（无快照能力）")
                    put("op", op)
                    put("reversible", false)
                    put("rollback_limitation", "点击/输入可能触发发送、支付、删除等不可逆业务动作")
                }
                "clipboard_set" -> buildJsonObject {
                    put("operation", "覆盖剪贴板（无快照能力）")
                    put("length", args.stringOrNull("text")?.length ?: 0)
                    put("reversible", false)
                    put("rollback_limitation", "不备份剪贴板原文，覆盖后无法还原")
                }
                "download" -> {
                    val urlText = args.stringOrNull("url").orEmpty()
                    val host = try {
                        java.net.URL(urlText).host.orEmpty()
                    } catch (t: Throwable) {
                        ""
                    }
                    buildJsonObject {
                        put("operation", "下载文件到本地")
                        put("url", urlText)
                        put("path", args.stringOrNull("path") ?: "（自动命名到应用缓存目录）")
                        put("target_host", host)
                        put("target_scope", targetScopeOf(host))
                        put("reversible", false)
                        put("rollback_limitation", "下载会写入目标路径；覆盖已有文件时不做备份")
                    }
                }
                "monkey" -> buildJsonObject {
                    put("operation", "随机点击（无快照能力）")
                    put("package", args.stringOrNull("package").orEmpty())
                    put("reversible", false)
                    put("rollback_limitation", "随机点击可能触发发送、支付、删除等不可逆业务动作")
                }
                "job" -> buildJsonObject {
                    put("operation", "后台任务 $op")
                    put("cmd", args.stringOrNull("cmd").orEmpty())
                    put("reversible", false)
                    put("rollback_limitation", "已启动的命令无法回滚其副作用；kill 只能终止进程")
                }
                "undo" -> if (op == "apply") {
                    buildJsonObject {
                        put("operation", "执行撤销（无二次撤销）")
                        put("undo_id", args.stringOrNull("undo_id").orEmpty())
                        put("reversible", false)
                        put("rollback_limitation", "还原本身不会再生成撤销点：撤销一次删除后，被恢复的数据无法再次撤销")
                    }
                } else null
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    // ---- 各类快照 ----

    private fun snapshotFileWrite(ctx: ToolContext, args: JsonObject): Snapshot {
        val path = args.stringOrNull("path")?.trim().orEmpty()
        val file = File(path)
        val existed = file.exists() && file.isFile
        val bytes = try {
            args.stringOrNull("data_b64")?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
        } catch (t: Throwable) {
            null
        }
        val extra = buildJsonObject {
            put("path", path)
            put("existed_before", existed)
            put("old_size", if (existed) file.length() else 0L)
            put("new_size", bytes?.size ?: -1)
            if (existed) put("old_sha256", sha256(file))
        }
        if (!existed) {
            // 新文件：撤销 = 删掉它，代价极低，也备份不了“空”
            val id = newId()
            writeMeta(ctx, Meta(id, "file", "write", path, "file_new", true, now(), "此前不存在，撤销将删除该文件", extra))
            return Snapshot(id, true, "新文件，撤销=删除")
        }
        if (file.length() > MAX_BACKUP_BYTES) {
            val id = newId()
            writeMeta(
                ctx,
                Meta(id, "file", "write", path, "file_too_big", false, now(),
                    "原文件 ${file.length()} 字节，超过 ${MAX_BACKUP_BYTES / 1024 / 1024}MB 备份上限，覆盖后无法回滚", extra),
            )
            return Snapshot(id, false, "原文件过大，未备份")
        }
        val id = newId()
        val dir = File(root(ctx), id).apply { mkdirs() }
        try {
            file.copyTo(File(dir, "backup.bin"), overwrite = true)
            writeMeta(ctx, Meta(id, "file", "write", path, "file_backup", true, now(), "已备份原文件", extra))
            return Snapshot(id, true, "已备份原文件 ${file.length()} 字节")
        } catch (t: Throwable) {
            writeMeta(ctx, Meta(id, "file", "write", path, "file_backup_failed", false, now(),
                "备份失败：${t.message ?: t.javaClass.simpleName}", extra))
            return Snapshot(id, false, "备份失败，覆盖后无法回滚")
        }
    }

    private suspend fun snapshotFileDelete(ctx: ToolContext, args: JsonObject): Snapshot {
        val path = args.stringOrNull("path")?.trim().orEmpty()
        val file = File(path)
        val extra = buildJsonObject {
            put("path", path)
            put("is_dir", file.isDirectory)
            put("size", if (file.isFile) file.length() else 0L)
        }
        if (!file.exists()) {
            return Snapshot(null, true, "目标不存在，无需快照")
        }
        if (file.isDirectory) {
            // 目录不能整体快照：递归统计体积，一律标不可回滚，别给审阅者虚假承诺
            val bytes = runCatching { dirSizeBytes(ctx, path) }.getOrDefault(0L)
            val tooBig = bytes > MAX_BACKUP_BYTES
            val id = newId()
            writeMeta(
                ctx,
                Meta(id, "file", "delete", path, "dir", false, now(),
                    "目录删除不可恢复（当前体积 ${bytes} 字节${if (tooBig) "，超过备份上限" else ""}）", extra),
            )
            return Snapshot(id, false, "目录删除不可回滚（${bytes} 字节）")
        }
        if (file.length() > MAX_BACKUP_BYTES) {
            val id = newId()
            writeMeta(ctx, Meta(id, "file", "delete", path, "file_too_big", false, now(),
                "文件 ${file.length()} 字节，超过备份上限，删除后无法回滚", extra))
            return Snapshot(id, false, "文件过大，未备份")
        }
        val id = newId()
        val dir = File(root(ctx), id).apply { mkdirs() }
        return try {
            file.copyTo(File(dir, "backup.bin"), overwrite = true)
            writeMeta(ctx, Meta(id, "file", "delete", path, "file_backup", true, now(), "删除前已备份", extra))
            Snapshot(id, true, "删除前已备份 ${file.length()} 字节")
        } catch (t: Throwable) {
            writeMeta(ctx, Meta(id, "file", "delete", path, "file_backup_failed", false, now(),
                "备份失败：${t.message ?: t.javaClass.simpleName}", extra))
            Snapshot(id, false, "备份失败，删除后无法回滚")
        }
    }

    private suspend fun snapshotSetting(ctx: ToolContext, args: JsonObject): Snapshot {
        val ns = args.stringOrNull("ns")?.trim().orEmpty()
        val key = args.stringOrNull("key")?.trim().orEmpty()
        val newValue = args.stringOrNull("value") ?: ""
        val current = try {
            val r = ctx.shell.run("settings get $ns '$key' 2>/dev/null", 5_000)
            val raw = r.stdout.trim()
            if (r.exitCode == 0 && raw.isNotEmpty() && raw != "null") raw else null
        } catch (t: Throwable) {
            null
        }
        val extra = buildJsonObject {
            put("ns", ns)
            put("key", key)
            put("value_before", current?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
            put("value_after", newValue)
            put("existed_before", current != null)
        }
        val id = newId()
        writeMeta(
            ctx,
            Meta(id, "settings", "put", "$ns/$key", "setting", true, now(),
                if (current == null) "此前未设置，撤销将删除该设置" else "已记录原值", extra),
        )
        return Snapshot(id, true, if (current == null) "原值不存在，撤销=删除" else "原值已记录")
    }

    private suspend fun snapshotPkg(ctx: ToolContext, op: String, args: JsonObject): Snapshot {
        val pkg = args.stringOrNull("package")?.trim().orEmpty()
        val enabled = try {
            val r = ctx.shell.run("pm list packages -e '$pkg' 2>/dev/null", 5_000)
            r.stdout.contains(pkg)
        } catch (t: Throwable) {
            false
        }
        val extra = buildJsonObject {
            put("package", pkg)
            put("op", op)
            put("enabled_before", enabled)
            if (args.booleanOrNull("clear") == true) put("clear_data", true)
        }
        val id = newId()
        return when (op) {
            "disable", "enable" -> {
                writeMeta(ctx, Meta(id, "pkg_manage", op, pkg, "pkg_enabled_state", true, now(),
                    "已记录启用状态，可用 undo 还原", extra))
                Snapshot(id, true, "启用状态可还原")
            }
            "stop" -> {
                writeMeta(ctx, Meta(id, "pkg_manage", op, pkg, "pkg_stopped", true, now(),
                    "强制停止不改变持久状态，重启应用即可恢复", extra))
                Snapshot(id, true, "强制停止无需回滚")
            }
            "uninstall" -> {
                writeMeta(ctx, Meta(id, "pkg_manage", op, pkg, "pkg_uninstall", false, now(),
                    "卸载会删除应用与数据，本工具没有 APK 备份，无法回滚", extra))
                Snapshot(id, false, "卸载不可回滚")
            }
            else -> {
                writeMeta(ctx, Meta(id, "pkg_manage", op, pkg, "pkg_other", false, now(),
                    "该包管理操作未提供回滚路径", extra))
                Snapshot(id, false, "不可回滚")
            }
        }
    }

    /** 执行失败时丢弃预留的快照，避免 undo list 被失败操作污染。 */
    fun discard(ctx: ToolContext, snapshot: Snapshot) {
        val id = snapshot.undoId ?: return
        val dir = snapshotDir(ctx, id) ?: return
        try {
            dir.deleteRecursively()
        } catch (t: Throwable) {
            // 清理失败不影响主流程
        }
    }

    // ---- 查询与撤销 ----

    /** 列出未过期的撤销点，最新在前。 */
    fun list(ctx: ToolContext): List<JsonObject> = allMeta(ctx)
        // 已执行过的撤销点不再出现在「仍可回滚」列表里，避免误点第二次
        .filter { !it.applied }
        .sortedByDescending { it.createdAt }
        .map { m ->
            buildJsonObject {
                put("undo_id", m.id)
                put("tool", m.tool)
                put("op", m.op)
                put("target", m.target)
                put("kind", m.kind)
                put("reversible", m.reversible)
                put("created_at", m.createdAt)
                put("expires_in_ms", (m.createdAt + TTL_MS - now()).coerceAtLeast(0))
                put("note", m.note)
                m.extra.entries.forEach { (k, v) -> put(k, v) }
            }
        }

    /** 执行撤销；返回 null 表示成功，否则返回失败原因。 */
    suspend fun apply(ctx: ToolContext, undoId: String): String? {
        if (!UNDO_ID_REGEX.matches(undoId)) return "undo_id 格式非法：$undoId"
        val meta = readMeta(ctx, undoId) ?: return "undo_id 不存在或已过期：$undoId"
        if (meta.applied) return "该撤销点已执行"
        if (now() - meta.createdAt > TTL_MS) return "undo_id 已过期（保留 ${TTL_MS / 3_600_000} 小时）"
        val dir = snapshotDir(ctx, meta.id) ?: return "undo_id 格式非法：${meta.id}"
        val failure: String? = when (meta.kind) {
            "file_new" -> {
                // 必须走特权通道：撤销删除若用应用身份，就会出现「写得进去、删不掉」
                val path = meta.extra.stringOrNull("path").orEmpty()
                PrivilegedFs.delete(ctx, path)
            }
            "file_backup" -> {
                val backup = File(dir, "backup.bin")
                if (!backup.exists()) return "备份文件已丢失：${backup.absolutePath}"
                PrivilegedFs.restore(ctx, backup.absolutePath, meta.extra.stringOrNull("path").orEmpty())
            }
            "setting" -> {
                val ns = meta.extra.stringOrNull("ns").orEmpty()
                val key = meta.extra.stringOrNull("key").orEmpty()
                val before = meta.extra.stringOrNull("value_before")
                val hadValue = meta.extra["existed_before"]?.jsonPrimitive?.content == "true"
                val cmd = if (hadValue && before != null) {
                    "settings put $ns '$key' '${before.replace("'", "'\\''")}'"
                } else {
                    "settings delete $ns '$key'"
                }
                val r = ctx.shell.run(cmd, 10_000)
                if (r.exitCode == 0 && !r.timedOut) null else "还原设置失败：${r.stderr.ifBlank { "exit=${r.exitCode}" }}"
            }
            "pkg_enabled_state" -> {
                val pkg = meta.extra.stringOrNull("package").orEmpty()
                val wasEnabled = meta.extra["enabled_before"]?.jsonPrimitive?.content == "true"
                val r = ctx.shell.run("pm ${if (wasEnabled) "enable" else "disable"} '$pkg'", 20_000)
                if (r.exitCode == 0 && !r.timedOut) null else "还原启用状态失败：${r.stderr.ifBlank { "exit=${r.exitCode}" }}"
            }
            "pkg_stopped" -> null
            else -> "该快照不可撤销（kind=${meta.kind}）：${meta.note}"
        }
        // 成功还原后落 applied 标记；重复 apply 会在上面被 applied 检查拦下
        if (failure == null) writeMeta(ctx, meta.copy(applied = true))
        return failure
    }

    // ---- 存取 ----

    private val UNDO_ID_REGEX = Regex("^\\d{8}-\\d{6}-\\d{1,6}$")

    private fun now(): Long = System.currentTimeMillis()

    private fun writeMeta(ctx: ToolContext, meta: Meta) {
        if (!UNDO_ID_REGEX.matches(meta.id)) return
        try {
            val dir = File(root(ctx), meta.id).apply { mkdirs() }
            File(dir, "meta.json").writeText(
                buildJsonObject {
                    put("id", meta.id)
                    put("tool", meta.tool)
                    put("op", meta.op)
                    put("target", meta.target)
                    put("kind", meta.kind)
                    put("reversible", meta.reversible)
                    put("created_at", meta.createdAt)
                    put("note", meta.note)
                    put("applied", meta.applied)
                    put("extra", meta.extra)
                }.toString(),
            )
        } catch (t: Throwable) {
            // 快照写不进去也不能拦住主操作，只是这次没有可撤销点
        }
    }

    private fun readMeta(ctx: ToolContext, id: String): Meta? {
        val dir = snapshotDir(ctx, id) ?: return null
        return readMeta(dir)
    }

    private fun readMeta(dir: File): Meta? {
        val file = File(dir, "meta.json")
        if (!file.exists()) return null
        return try {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(file.readText()).jsonObject
            val extraText = obj["extra"]?.toString().orEmpty()
            Meta(
                id = obj.stringOrNull("id").orEmpty(),
                tool = obj.stringOrNull("tool").orEmpty(),
                op = obj.stringOrNull("op").orEmpty(),
                target = obj.stringOrNull("target").orEmpty(),
                kind = obj.stringOrNull("kind").orEmpty(),
                reversible = obj["reversible"]?.jsonPrimitive?.content == "true",
                createdAt = obj["created_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                note = obj.stringOrNull("note").orEmpty(),
                extra = kotlinx.serialization.json.Json.parseToJsonElement(extraText).jsonObject,
                applied = obj["applied"]?.jsonPrimitive?.content == "true",
            )
        } catch (t: Throwable) {
            null
        }
    }

    private fun allMeta(ctx: ToolContext): List<Meta> = root(ctx).listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { readMeta(ctx, it.name) }
        ?.filter { now() - it.createdAt <= TTL_MS }
        ?: emptyList()

    /**
     * 清理过期快照、按数量上限淘汰最旧的，并清掉「目标已不存在」的空壳
     * （写失败或早已被 undo 过的条目）——它们会让 undo list 看起来很可信、实际什么也还原不了。
     */
    private suspend fun cleanup(ctx: ToolContext) {
        val dirs = root(ctx).listFiles()?.filter { it.isDirectory } ?: return
        val metas = dirs.mapNotNull { d -> readMeta(ctx, d.name)?.let { d to it } }
        metas.filter { now() - it.second.createdAt > TTL_MS }.forEach { it.first.deleteRecursively() }
        val alive = metas.filter { now() - it.second.createdAt <= TTL_MS }
        alive.forEach { (dir, meta) ->
            val path = meta.extra.stringOrNull("path").orEmpty()
            if (path.isBlank()) return@forEach
            if (meta.kind == "file_new" || meta.kind == "file_backup" || meta.kind == "file_too_big") {
                if (!PrivilegedFs.exists(ctx, path)) dir.deleteRecursively()
            }
        }
        if (alive.size > MAX_ENTRIES) {
            alive.sortedBy { it.second.createdAt }
                .take(alive.size - MAX_ENTRIES)
                .forEach { it.first.deleteRecursively() }
        }
    }

    /** 目录递归体积（du -sk），失败返回 0。 */
    private suspend fun dirSizeBytes(ctx: ToolContext, path: String): Long = try {
        val r = ctx.shell.run("du -sk '$path' 2>/dev/null", 10_000)
        val kb = r.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L
        kb * 1024
    } catch (t: Throwable) {
        0L
    }

    private fun sha256(file: File): String = try {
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

    /** 供 `undo` 工具汇报用：把快照摘要转成 JSON 数组。 */
    fun listJson(ctx: ToolContext): String = buildJsonObject {
        put("op", "list")
        put("count", list(ctx).size)
        put("entries", buildJsonArray { list(ctx).forEach { add(it) } })
        putJsonObject("how") {
            put("apply", "undo {op:\"apply\", undo_id:\"<id>\"}；apply 本身也会走审批")
            put("retention", "快照保留 ${TTL_MS / 3_600_000} 小时")
        }
    }.toString()
}
