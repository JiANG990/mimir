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

    /** [apply] 的结果：error 为空表示成功；状态不符时带 code/expected/actual 结构化字段。 */
    class ApplyResult(
        val error: String? = null,
        val code: String? = null,
        val expected: String? = null,
        val actual: String? = null,
    ) {
        val ok: Boolean get() = error == null
    }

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
        val created = when (tool.name) {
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
        return withWriteResult(ctx, created)
    }

    /**
     * reversible 必须由「快照是否真的落盘」计算：writeMeta 失败时 meta.json 不存在，
     * 调用方与 undo list 都不能再看到 reversible:true 的假承诺。
     */
    private fun withWriteResult(ctx: ToolContext, created: Snapshot): Snapshot {
        val id = created.undoId ?: return Snapshot(null, false, created.note)
        val dir = snapshotDir(ctx, id) ?: return Snapshot(null, false, "快照目录非法，本次操作不可回滚")
        return if (File(dir, "meta.json").exists()) {
            Snapshot(id, created.reversible, created.note)
        } else {
            Snapshot(null, false, "快照写入失败，本次操作没有可用的撤销点")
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
                        // 与快照同源：app 身份看不到 root 路径，统一走特权通道探测
                        val protectedPath = PathPolicy.isProtected(PathPolicy.normalize(path))
                        val isDir = PrivilegedFs.isDir(ctx, path)
                        val existed = !isDir && PrivilegedFs.exists(ctx, path)
                        val oldSize = if (existed) PrivilegedFs.size(ctx, path).coerceAtLeast(0L) else 0L
                        buildJsonObject {
                            put("operation", "覆盖写入文件")
                            put("path", path)
                            put("existed_before", existed)
                            put("old_size", oldSize)
                            // 受保护路径不备份；超过备份上限也回滚不了。两者都必须给计算结果而不是常量
                            val reversible = !protectedPath && (!existed || oldSize <= MAX_BACKUP_BYTES)
                            put("reversible", reversible)
                            // 把判定依据摊开，审阅者不用读源码就知道 reversible 是怎么算出来的
                            put(
                                "reversible_reason",
                                when {
                                    protectedPath -> "系统关键路径不备份，覆盖后无法回滚"
                                    !existed -> "此前不存在，撤销将删除该文件"
                                    oldSize > MAX_BACKUP_BYTES -> "原文件超过备份上限，覆盖后无法回滚"
                                    else -> "会先备份原文件再覆盖，可用撤销点还原"
                                },
                            )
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
                            // 目录删除无法整体快照，不能给审阅者 reversible:true 的错觉；
                            // 路径本来就不存在时也没有东西可撤销，同样不能报可逆
                            val deleteReversible = exists && !isDir
                            put("reversible", deleteReversible)
                            put(
                                "reversible_reason",
                                when {
                                    !exists -> "路径不存在，没有内容可删（不会签发任何实际删除动作）"
                                    isDir -> "目录不可整体快照，删除后无法恢复"
                                    sizeUnknown -> "文件体积未知，可能超过备份上限，不保证可还原"
                                    else -> "删除前会备份原文件，可用撤销点还原"
                                },
                            )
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
                    val read = try {
                        ctx.shell.run("settings get $ns '$key' 2>/dev/null", 5_000)
                    } catch (t: Throwable) {
                        null
                    }
                    val readOk = read != null && !read.timedOut && read.exitCode == 0
                    val before = read?.stdout?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
                    buildJsonObject {
                        put("operation", "修改设置")
                        put("key", "$ns/$key")
                        put("value_before", before ?: "（未设置）")
                        put("value_after", args.stringOrNull("value") ?: "")
                        // 读不到原值就不会生成可用撤销点，预览不能承诺可回滚
                        put("reversible", readOk)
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
                    // 命令原文属于审批回显，走 ApprovalBinding 的同一套摘要政策
                    put("cmd_len", JsonPrimitive(args.stringOrNull("cmd")?.length ?: 0))
                    put("cmd_preview", JsonPrimitive("（内容不回显）"))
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
                "forward" -> ForwardTool.preview(args)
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
                    // 只有 start 有命令可摘要；kill 的 cmd 字段恒为 0 长度，
                    // 挂在卡片上会让人误以为要终止某个命令串。
                    if (op == "start") {
                        put("cmd_len", JsonPrimitive(args.stringOrNull("cmd")?.length ?: 0))
                        put("cmd_preview", JsonPrimitive("（内容不回显）"))
                    }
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

    private suspend fun snapshotFileWrite(ctx: ToolContext, args: JsonObject): Snapshot {
        val path = args.stringOrNull("path")?.trim().orEmpty()
        // 存在性与大小必须用「真正执行写入的同一身份」探测：app uid 看不到 /data/adb、/system，
        // 用 File.exists() 会把已存在的模块文件误判成新文件，给出 reversible:true 的假承诺，
        // 撤销时反而 rm 掉一个本来就在的文件。
        val protectedPath = PathPolicy.isProtected(PathPolicy.normalize(path))
        val isDir = PrivilegedFs.isDir(ctx, path)
        val existed = !isDir && PrivilegedFs.exists(ctx, path)
        val oldSize = if (existed) PrivilegedFs.size(ctx, path).coerceAtLeast(0L) else 0L
        val bytes = try {
            args.stringOrNull("data_b64")?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
        } catch (t: Throwable) {
            null
        }
        val extra = buildJsonObject {
            put("path", path)
            put("existed_before", existed)
            put("old_size", oldSize)
            put("new_size", bytes?.size ?: -1)
            put("protected_path", protectedPath)
        }
        if (protectedPath) {
            // 系统关键路径不接备份：app 身份读不到原内容，假装能回滚比直接说不能更危险。
            // 与 pkg_manage uninstall 的处理对齐：固定 reversible:false。
            val id = newId()
            writeMeta(ctx, Meta(id, "file", "write", path, "file_protected", false, now(),
                "系统关键路径，覆盖后无法回滚", extra))
            return Snapshot(id, false, "系统关键路径，覆盖后无法回滚")
        }
        if (!existed) {
            // 新文件：撤销 = 删掉它，代价极低，也备份不了“空”
            val id = newId()
            writeMeta(ctx, Meta(id, "file", "write", path, "file_new", true, now(), "此前不存在，撤销将删除该文件", extra))
            return Snapshot(id, true, "新文件，撤销=删除")
        }
        if (oldSize > MAX_BACKUP_BYTES) {
            val id = newId()
            writeMeta(
                ctx,
                Meta(id, "file", "write", path, "file_too_big", false, now(),
                    "原文件 ${oldSize} 字节，超过 ${MAX_BACKUP_BYTES / 1024 / 1024}MB 备份上限，覆盖后无法回滚", extra),
            )
            return Snapshot(id, false, "原文件过大，未备份")
        }
        val id = newId()
        val dir = File(root(ctx), id).apply { mkdirs() }
        try {
            // 受保护路径已在上面提前返回；能走到这里的路径执行身份与本进程一致，可直接读回备份
            File(path).copyTo(File(dir, "backup.bin"), overwrite = true)
            writeMeta(ctx, Meta(id, "file", "write", path, "file_backup", true, now(), "已备份原文件", extra))
            return Snapshot(id, true, "已备份原文件 ${oldSize} 字节")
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
        val read = try {
            ctx.shell.run("settings get $ns '$key' 2>/dev/null", 5_000)
        } catch (t: Throwable) {
            null
        }
        // 读不到原值时 undo 只能猜成「删除该设置」，会把用户既有值抹掉：
        // 这种情况不写撤销点，并在结果里明确本次修改不可回滚。
        if (read == null || read.timedOut || read.exitCode != 0) {
            return Snapshot(null, false, "读取原值失败，未创建撤销点（本次修改不可回滚）")
        }
        val raw = read.stdout.trim()
        val current = raw.takeIf { it.isNotEmpty() && it != "null" }
        val extra = buildJsonObject {
            put("ns", ns)
            put("key", key)
            put("value_before", current?.let { JsonPrimitive(it) } ?: JsonNull)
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
        // 状态必须在执行前读取；读失败不能退化成 enabled=false —— 那样 undo list 会出现
        // 一条与设备实际状态脱节的记录（外部实测的 riderMode 就属于这一类）。
        val enabledBefore = readPkgEnabled(ctx, pkg)
        val extra = buildJsonObject {
            put("package", pkg)
            put("op", op)
            if (enabledBefore != null) put("enabled_before", enabledBefore == "enabled")
            if (args.booleanOrNull("clear") == true) put("clear_data", true)
        }
        val id = newId()
        return when (op) {
            "disable", "enable" -> {
                if (enabledBefore == null) {
                    return Snapshot(null, false, "读取包启用状态失败（包可能不存在），未创建撤销点")
                }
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

    /** 读包当前启用状态：enabled / disabled；包不存在或读取失败返回 null。 */
    private suspend fun readPkgEnabled(ctx: ToolContext, pkg: String): String? {
        val enabled = ctx.shell.run("pm list packages -e '$pkg' 2>/dev/null", 5_000)
        val disabled = ctx.shell.run("pm list packages -d '$pkg' 2>/dev/null", 5_000)
        if (enabled.timedOut || disabled.timedOut || enabled.exitCode != 0 || disabled.exitCode != 0) {
            return null
        }
        fun listed(out: String): Boolean =
            out.lineSequence().any { it.trim() == "package:$pkg" }
        return when {
            listed(enabled.stdout) -> "enabled"
            listed(disabled.stdout) -> "disabled"
            else -> null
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

    /**
     * 令牌签发前的状态预检：只处理 `undo` 的 `op=apply`。
     *
     * 返回非 null 表示必须直接拒绝、不签发批准令牌；null = 可以继续走审批。
     * 必须放在 `ApprovalGate.issue` 之前：令牌对 arguments 做摘要，同一组参数恒等，
     * 放在 issue 之后的状态检查永远不会影响「发不发令牌」。
     *
     * 格式错误 / 不存在 / 已执行 / 已过期仍由 validate() 负责（那几步无需读设备状态）；
     * 这里只补第四态：撤销点前提与当前设备状态不符。
     */
    suspend fun preflight(ctx: ToolContext, tool: MimirTool, args: JsonObject): String? {
        if (tool.name != "undo") return null
        if (args.stringOrNull("op")?.trim()?.lowercase() != "apply") return null
        val id = args.stringOrNull("undo_id")?.trim() ?: return null
        if (!UNDO_ID_REGEX.matches(id)) return null
        val meta = readMeta(ctx, id) ?: return null
        if (meta.applied) return null
        if (now() - meta.createdAt > TTL_MS) return null
        val stale = stateMismatch(ctx, meta) ?: return null
        return buildJsonObject {
            put("code", "undo_stale")
            put("tool", "undo")
            put("undo_id", id)
            put("error", "撤销点前提已失效：${stale.error ?: "当前状态与记录不符"}")
            stale.expected?.let { put("expected", it) }
            stale.actual?.let { put("actual", it) }
            put("note", "未签发批准令牌；撤销点保留，未消耗")
        }.toString()
    }

    /**
     * 执行撤销。error 为 null 表示成功；状态不符返回 code=undo_stale
     * 与 expected/actual（不执行、不写 applied，撤销点仍可留待人工处理）。
     *
     * 判定顺序与 validate() 一致：格式 → 不存在 → 已执行 → 已过期 → 状态不符。
     */
    suspend fun apply(ctx: ToolContext, undoId: String): ApplyResult {
        if (!UNDO_ID_REGEX.matches(undoId)) return ApplyResult("undo_id 格式非法：$undoId")
        val meta = readMeta(ctx, undoId) ?: return ApplyResult("undo_id 不存在或已过期：$undoId")
        if (meta.applied) return ApplyResult("该撤销点已执行")
        if (now() - meta.createdAt > TTL_MS) {
            return ApplyResult("undo_id 已过期（保留 ${TTL_MS / 3_600_000} 小时）")
        }
        val dir = snapshotDir(ctx, meta.id) ?: return ApplyResult("undo_id 格式非法：${meta.id}")

        // 第四态：先比对设备当前状态与撤销点前提，不符则拒绝且不消耗撤销点。
        stateMismatch(ctx, meta)?.let { return it }

        val failure: String? = when (meta.kind) {
            "file_new" -> {
                // 必须走特权通道：撤销删除若用应用身份，就会出现「写得进去、删不掉」
                val path = meta.extra.stringOrNull("path").orEmpty()
                PrivilegedFs.delete(ctx, path)
            }
            "file_backup" -> {
                val backup = File(dir, "backup.bin")
                if (!backup.exists()) return ApplyResult("备份文件已丢失：${backup.absolutePath}")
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
        return ApplyResult(failure)
    }

    /**
     * 比对当前实际状态与撤销点的前提；不符返回 undo_stale。
     *
     * pkg 类比对「操作后应有的状态」：disable 的撤销点要求包当前仍处于 disabled，
     * 否则说明撤销点与设备状态已经脱节。file 类用「存在性 + size」做内容比对。
     */
    private suspend fun stateMismatch(ctx: ToolContext, meta: Meta): ApplyResult? {
        val path = meta.extra.stringOrNull("path").orEmpty()
        return when (meta.kind) {
            "file_new" -> {
                if (!PrivilegedFs.exists(ctx, path)) {
                    mismatch("目标文件已不存在，撤销点前提不成立", "exists", "missing")
                } else {
                    sizeMismatch(ctx, meta, path)
                }
            }
            "file_backup" -> when (meta.op) {
                "delete" -> {
                    if (PrivilegedFs.exists(ctx, path)) {
                        mismatch("目标路径已重新出现，删除后的状态已被其他操作改变", "absent", "exists")
                    } else {
                        null
                    }
                }
                else -> {
                    if (!PrivilegedFs.exists(ctx, path)) {
                        mismatch("目标文件已不存在，撤销点前提不成立", "exists", "missing")
                    } else {
                        sizeMismatch(ctx, meta, path)
                    }
                }
            }
            "pkg_enabled_state" -> {
                val pkg = meta.extra.stringOrNull("package").orEmpty()
                val expected = if (meta.op == "disable") "disabled" else "enabled"
                val actual = readPkgEnabled(ctx, pkg)
                when (actual) {
                    null -> mismatch("无法读取包 $pkg 的当前启用状态", expected, "unknown")
                    expected -> null
                    else -> mismatch(
                        "包 $pkg 当前为 $actual，与撤销点前提（$expected）不符，可能已被其他操作改变",
                        expected,
                        actual,
                    )
                }
            }
            else -> null
        }
    }

    private suspend fun sizeMismatch(ctx: ToolContext, meta: Meta, path: String): ApplyResult? {
        val expectedSize = meta.extra["new_size"]?.jsonPrimitive?.content?.toLongOrNull() ?: return null
        if (expectedSize < 0) return null
        val actualSize = PrivilegedFs.size(ctx, path)
        if (actualSize < 0 || actualSize == expectedSize) return null
        return mismatch(
            "目标文件内容已变化（当前 $actualSize 字节，撤销点记录 $expectedSize 字节）",
            "size=$expectedSize",
            "size=$actualSize",
        )
    }

    private fun mismatch(message: String, expected: String, actual: String): ApplyResult =
        ApplyResult(error = message, code = "undo_stale", expected = expected, actual = actual)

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
