package io.github.jiang990.mimir.tools

import android.util.Base64
import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.log.LogBus
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.ShellResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `file`（dev / sensitive）——文件读写，**走特权通道**。
 *
 * 关键点：read/write/list/stat/delete 全部通过 shell 后端执行，与 `shell` 同一个身份（root 下就是 root）。
 * 早期版本用 `java.io.File` 以应用 uid 执行，导致同一台机器上 `shell_ro` 是 uid 0、`file` 是 u0_aXXX，
 * 审批面板承诺的「以特权身份执行」与实际不符——那是审批机制失效，不只是 bug。
 *
 * 错误码分开：`permission_denied` / `not_a_directory` / `not_found` / `protected_path`。
 * 以前把 EACCES 归成「不是目录」，调用方会得出完全错误的结论。
 */
object FileTool : MimirTool {

    override val name: String = "file"
    override val description: String =
        "文件操作（走特权通道，与 shell 同身份）：read/write/list/stat/delete。路径不存在、权限不足、" +
            "目标不是目录会返回不同的错误码；删除系统关键目录会被 protected_path 拦下"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.FILE)

    private const val MAX_READ_BYTES = 1024 * 1024
    private const val MAX_LIST = 2000

    /**
     * 整树保护的路径：等于它、或位于它之下，都必须显式 `force:true`。
     *
     * 只收「整棵树都不该由 AI 随手删」的系统位置：`/system/bin` 被 `/system` 覆盖，
     * `/data/user/0`、`/data/system`、`/data/adb` 被 `/data` 覆盖。
     */
    private val TREE_PROTECTED_PATHS = listOf(
        "/system", "/system_root", "/vendor", "/product", "/apex", "/odm",
        "/boot", "/proc", "/dev", "/dev/block",
        "/data", "/efs", "/persist", "/metadata", "/init.rc",
    )

    /**
     * 已知挂载根：只用来识别「规范化后仍不在任何挂载点下」的畸形路径。
     *
     * `/system\x` 这类路径 app 自身无法 stat，旧逻辑会跳过存在性检查直接签发批准令牌，
     * 于是出现 `approval_required` + `preview.exists:false` 的自相矛盾结果。
     */
    private val KNOWN_MOUNT_ROOTS = listOf(
        "/system", "/system_ext", "/system_root", "/data", "/sdcard", "/storage",
        "/vendor", "/vendor_dlkm", "/product", "/odm", "/odm_dlkm", "/apex",
        "/boot", "/proc", "/dev", "/mnt", "/sys", "/etc", "/init", "/init.rc",
        "/acct", "/cache", "/config", "/linkerconfig", "/metadata", "/oem",
        "/persist", "/postinstall", "/root", "/tmp",
    )

    /**
     * 只保护自身的挂载根：删它本身要 `force:true`，但它下面的用户数据不继承保护。
     *
     * 为什么不能整树保护：`/sdcard` 下的 `Download`、`DCIM`、截图都是用户文件，
     * 用户要 AI 清理自己存储里的东西是正常需求；把整棵树判成「系统关键路径」
     * 会让 `file delete /sdcard/xxx.png` 被误拦（外部实测踩到过）。
     * `/` 也在这里：任何绝对路径都在 `/` 之下，前缀判定会把所有删除拦死。
     */
    private val SELF_ONLY_PROTECTED_PATHS = listOf(
        "/", "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0", "/mnt",
    )

    /**
     * 受保护路径下的可写例外：命中这些目录（或其子路径）时不做受保护判定。
     *
     * 必须放在前缀判定之前：`/data/local/tmp` 位于被保护的 `/data` 之下，
     * 但它是 shell 用户的常规临时目录，`file delete /data/local/tmp/x` 属于正常用法。
     * 例外只放行精确的子路径，不会顺带放行 `/data/local/other`。
     */
    private val WRITABLE_EXCEPTIONS = listOf(
        "/data/local/tmp",
    )

    /** 规范化：合并重复斜杠、去掉 `.`、折叠 `..`、去掉结尾斜杠。 */
    private fun normalizePath(raw: String): String {
        val collapsed = raw.trim().replace(Regex("/+"), "/")
        val stack = ArrayDeque<String>()
        for (part in collapsed.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isNotEmpty()) stack.removeLast()
                }
                else -> stack.addLast(part)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    private fun isWritableException(normalized: String): Boolean =
        WRITABLE_EXCEPTIONS.any { allowed ->
            normalized == allowed || normalized.startsWith("$allowed/")
        }

    /**
     * 受保护路径判定：可写例外优先放行，然后分「整树保护」和「仅保护自身」两档。
     *
     * @param path 用于在错误信息里展示的原始路径（提示用的是哪一档保护）
     */
    private fun isProtectedPath(normalized: String): Boolean {
        if (isWritableException(normalized)) return false
        if (normalized in SELF_ONLY_PROTECTED_PATHS) return true
        return TREE_PROTECTED_PATHS.any { guarded ->
            normalized == guarded || normalized.startsWith("$guarded/")
        }
    }

    private fun forceRequested(args: JsonObject): Boolean = args.booleanOrNull("force") == true

    private fun protectedPathError(path: String, normalized: String, identity: String): ToolResult =
        ToolResult.error(
            buildJsonObject {
                put("code", "protected_path")
                put("path", path)
                put("normalized_path", normalized)
                put(
                    "error",
                    if (normalized in SELF_ONLY_PROTECTED_PATHS) {
                        "这是挂载根，删除等于清空整个挂载点；确实要删请显式传 force:true（其下的普通文件不受保护）"
                    } else {
                        "这是系统关键路径（整树受保护），已拦截；确实要删请显式传 force:true"
                    },
                )
                put("identity", identity)
            }.toString(),
        )

    override fun mutating(args: JsonObject): Boolean {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        return op == "write" || op == "delete"
    }

    override fun validate(args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return "缺少参数 op（read|write|list|stat|delete）"
        if (op !in setOf("read", "write", "list", "stat", "delete")) {
            return "op 非法：$op（可选 read|write|list|stat|delete）"
        }
        val path = args.stringOrNull("path")?.trim()
        if (path.isNullOrBlank()) return "缺少参数 path"
        if (op == "write" && args.stringOrNull("data_b64") == null) return "write 需要参数 data_b64"
        if (op == "read") {
            // 以前是 coerce 静默夹取：limit=0 会变成 1 字节、limit=5000000 会截成 1 MiB，
            // 调用方拿到的数据与字面参数不符却没有任何信号。改成显式拒绝并给出正确用法。
            // offset 超过文件尾不在此列：那是分页读到末尾的正常终止，返回空内容。
            val offset = args.intOrNull("offset")
            if (offset != null && offset < 0) {
                return "invalid_arguments: 参数 offset 需 >= 0（当前 $offset）；分页请从 0 开始"
            }
            val limit = args.intOrNull("limit")
            if (limit != null && limit < 1) {
                return "invalid_arguments: 参数 limit 需 >= 1（当前 $limit）；要读全文请省略 limit"
            }
            if (limit != null && limit > MAX_READ_BYTES) {
                return "invalid_arguments: 参数 limit 需 <= $MAX_READ_BYTES（当前 $limit）；超过上限请配合 offset 分页"
            }
        }
        if (!path.startsWith("/")) return "invalid_arguments: path 必须是绝对路径（以 / 开头）：$path"
        if (path.any { it < ' ' || it == '\u007F' }) {
            return "invalid_arguments: 路径含控制字符（禁止 NUL/换行/制表符等）：${path.map { if (it < ' ' || it == '\u007F') "\\u%04x".format(it.code) else it.toString() }.joinToString("")}"
        }
        val normalized = normalizePath(path)
        // 反斜杠不是 Android 路径分隔符。若规范化后连已知挂载根都不匹配，说明这是畸形路径：
        // 这种路径 app 无法 stat，跳过存在性检查直接签令牌就会得到
        // `approval_required` 且 `preview.exists:false` 的矛盾结果，因此直接拒绝。
        if (normalized.contains('\\') && !hasKnownMountRoot(normalized)) {
            return "invalid_arguments: 路径不属于任何已知挂载点，疑似非法路径：$path"
        }
        if (op == "delete") {
            // 必须在签发批准令牌之前拦下：否则审阅者会先收到一条「删除 /system」的申请，
            // 批准后才被 call() 拒绝，受保护路径的承诺就失效了。
            if (isProtectedPath(normalized) && !forceRequested(args)) {
                // 「protected_path:」前缀由 ToolRegistry 识别为结构化错误码
                return "protected_path: 拒绝删除系统关键路径 $normalized；" +
                    "该路径属于受保护范围（判定发生在签发批准令牌之前），确实要删请显式传 force:true"
            }
        }
        // 存在性判定放在受保护判定之后：受保护的路径不必告诉调用方它存不存在。
        // 只查 app 自己能 stat 的位置——`/data/adb`、`/system` 这类 app uid 看不到的路径
        // 用 File.exists() 会把合法路径误判成不存在。
        val statTarget = when (op) {
            "delete" -> normalized
            "write" -> normalized.substringBeforeLast('/').ifEmpty { "/" }
            else -> null
        }
        if (statTarget != null && isAppReadableRoot(statTarget) && !java.io.File(statTarget).exists()) {
            return if (op == "write") {
                "not_found: 父目录不存在：$statTarget（write 不会自动建目录）"
            } else {
                "not_found: 路径不存在：$normalized（未签发批准令牌）"
            }
        }
        return null
    }

    /** 规范化后的路径是否落在某个已知挂载根（或其子路径）下。 */
    private fun hasKnownMountRoot(normalized: String): Boolean =
        normalized == "/" || KNOWN_MOUNT_ROOTS.any { root ->
            normalized == root || normalized.startsWith("$root/")
        }

    /** app 自身 uid 能 stat 的挂载根：只有这些位置适合在令牌前做存在性判定。 */
    private fun isAppReadableRoot(normalized: String): Boolean =
        listOf("/sdcard", "/storage/emulated/0", "/storage/self/primary").any { root ->
            normalized == root || normalized.startsWith("$root/")
        }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("read", "write", "list", "stat", "delete").forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                })
                put("description", "read/write/list/stat/delete")
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "绝对路径（必填，不能为空）")
                put("minLength", 1)
            }
            putJsonObject("data_b64") {
                put("type", "string")
                put("description", "write 必填：内容（Base64）")
            }
            putJsonObject("offset") {
                put("type", "integer")
                put("minimum", 0)
                put("description", "read 起始字节，默认 0；超过文件长度时返回空内容而非报错")
                put("x-error-hint", "分页请从 0 开始，按 limit 递增")
            }
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", MAX_READ_BYTES)
                put("description", "read 最多读取字节，默认 1 MiB，上限 1 MiB")
                put("x-error-hint", "要读全文请省略 limit；超过上限请配合 offset 分页")
            }
            putJsonObject("force") {
                put("type", "boolean")
                put("description", "delete 时允许删除系统关键路径（/system、/boot、/data/adb 等），默认 false；强制执行时返回 code=protected_path_forced")
            }
        }
        put("required", buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("op"))
            add(kotlinx.serialization.json.JsonPrimitive("path"))
        })
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return@withContext ToolResult.error("缺少参数 op")
        val pathText = args.stringOrNull("path")?.trim()
        if (pathText.isNullOrBlank()) return@withContext ToolResult.error("缺少参数 path")
        LogBus.info("file op=$op path=$pathText", tool = name)

        when (op) {
            "read" -> read(ctx, pathText, args)
            "write" -> write(ctx, pathText, args)
            "list" -> list(ctx, pathText)
            "stat" -> stat(ctx, pathText)
            "delete" -> delete(ctx, pathText, args)
            else -> ToolResult.error("不支持的 op：$op（可选 read|write|list|stat|delete）")
        }
    }

    // ---- 身份与错误归类 ----

    private suspend fun whoami(ctx: ToolContext): String {
        val r = ctx.shell.run("id", 3_000)
        return r.stdout.trim().ifBlank { "unknown" }
    }

    /** 把 shell 的失败翻译成稳定错误码，不再把 EACCES 说成「不是目录」。 */
    private fun failure(op: String, path: String, r: ShellResult, identity: String): ToolResult {
        val err = (r.stderr + "\n" + r.stdout).trim()
        val lower = err.lowercase()
        val (code, msg) = when {
            lower.contains("permission denied") || lower.contains("eacces") || lower.contains("operation not permitted") ->
                "permission_denied" to "权限不足：当前执行身份无权访问该路径"
            lower.contains("not a directory") -> "not_a_directory" to "路径不是目录"
            lower.contains("no such file") || lower.contains("not found") -> "not_found" to "路径不存在"
            lower.contains("is a directory") -> "is_a_directory" to "路径是目录"
            lower.contains("read-only file system") -> "read_only_fs" to "文件系统只读"
            r.timedOut -> "timeout" to "命令超时"
            r.busy -> "busy" to "shell 通道被占用，命令未执行"
            else -> "command_failed" to "命令执行失败"
        }
        return ToolResult.error(
            buildJsonObject {
                put("code", code)
                put("op", op)
                put("path", path)
                put("error", msg)
                put("identity", identity)
                put("exit_code", r.exitCode)
                put("detail", err.take(400))
            }.toString(),
        )
    }

    // ---- 各操作 ----

    private suspend fun stat(ctx: ToolContext, path: String): ToolResult {
        val identity = whoami(ctx)
        val r = ctx.shell.run("stat -c '%s|%Y|%F' ${quote(path)} 2>&1", 8_000)
        if (r.exitCode != 0 || r.stdout.isBlank()) return failure("stat", path, r, identity)
        val parts = r.stdout.trim().split('|')
        val size = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val mtime = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        val kind = parts.getOrNull(2).orEmpty()
        val isDir = kind.contains("directory")
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("size", if (isDir) 0L else size)
                put("mtime", mtime * 1000)
                put("is_dir", isDir)
                put("kind", kind)
                put("identity", identity)
            }.toString(),
        )
    }

    private suspend fun read(ctx: ToolContext, path: String, args: JsonObject): ToolResult {
        val identity = whoami(ctx)
        val offset = (args.intOrNull("offset") ?: 0).coerceAtLeast(0)
        val limit = (args.intOrNull("limit") ?: MAX_READ_BYTES).coerceIn(1, MAX_READ_BYTES)

        val st = ctx.shell.run("stat -c '%s|%F' ${quote(path)} 2>&1", 8_000)
        if (st.exitCode != 0 || st.stdout.isBlank()) return failure("read", path, st, identity)
        val stParts = st.stdout.trim().split('|')
        if (stParts.getOrNull(1).orEmpty().contains("directory")) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "is_a_directory")
                    put("path", path)
                    put("error", "目标是目录，read 只能读文件；查看内容请用 op=list")
                    put("identity", identity)
                }.toString(),
            )
        }
        val total = stParts.getOrNull(0)?.toLongOrNull() ?: 0L
        val start = offset.toLong().coerceAtMost(total)
        val want = minOf(limit.toLong(), total - start)
        val cmd = "tail -c +${start + 1} ${quote(path)} 2>/dev/null | head -c $want | base64 -w0"
        val r = ctx.shell.run(cmd, 20_000)
        if (r.timedOut || r.busy) return failure("read", path, r, identity)
        val b64 = r.stdout.trim()
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("offset", start)
                put("bytes_total", total)
                put("data_b64", b64)
                put("truncated", start + want < total)
                put("identity", identity)
            }.toString(),
        )
    }

    private suspend fun write(ctx: ToolContext, path: String, args: JsonObject): ToolResult {
        val identity = whoami(ctx)
        val dataB64 = args.stringOrNull("data_b64") ?: return ToolResult.error("write 需要参数 data_b64")
        val bytes = try {
            Base64.decode(dataB64, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            return ToolResult.error("data_b64 不是合法的 Base64：${e.message ?: "解码失败"}")
        }
        val parent = path.substringBeforeLast('/', "")
        val cmd = buildString {
            if (parent.isNotEmpty()) append("mkdir -p ${quote(parent)} 2>/dev/null; ")
            append("printf '%s' ${quote(bytes.joinToString("") { "%02x".format(it) })} | xxd -r -p > ${quote(path)} 2>&1")
        }
        val r = ctx.shell.run(cmd, 20_000)
        if (r.exitCode != 0 || !r.stderr.isBlank()) return failure("write", path, r, identity)
        val verify = ctx.shell.run("stat -c '%s' ${quote(path)} 2>&1", 5_000)
        val written = verify.stdout.trim().toLongOrNull() ?: -1L
        if (written != bytes.size.toLong()) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "write_incomplete")
                    put("path", path)
                    put("expected_bytes", bytes.size)
                    put("actual_bytes", written)
                    put("identity", identity)
                }.toString(),
            )
        }
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("bytes", bytes.size)
                put("identity", identity)
            }.toString(),
        )
    }

    private suspend fun list(ctx: ToolContext, dir: String): ToolResult {
        val identity = whoami(ctx)
        val st = ctx.shell.run("stat -c '%F' ${quote(dir)} 2>&1", 8_000)
        val kind = st.stdout.trim()
        if (st.exitCode != 0 || kind.isBlank()) return failure("list", dir, st, identity)
        if (!kind.contains("directory")) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "not_a_directory")
                    put("path", dir)
                    put("error", "路径存在但不是目录（类型：$kind）")
                    put("identity", identity)
                }.toString(),
            )
        }
        val r = ctx.shell.run(
            "find ${quote(dir)} -maxdepth 1 -mindepth 1 -exec stat -c '%n|%s|%Y|%F' {} + 2>&1",
            20_000,
        )
        if (r.exitCode != 0 && r.stdout.isBlank()) return failure("list", dir, r, identity)
        val entries = r.stdout.lines().mapNotNull { line ->
            val parts = line.split('|')
            if (parts.size < 4) return@mapNotNull null
            buildJsonObject {
                put("name", parts[0].substringAfterLast('/'))
                put("path", parts[0])
                put("type", if (parts[3].contains("directory")) "dir" else "file")
                put("size", parts[1].toLongOrNull() ?: 0L)
                put("mtime", (parts[2].toLongOrNull() ?: 0L) * 1000)
            }
        }
        val shown = entries.take(MAX_LIST)
        return ToolResult.ok(
            buildJsonObject {
                put("path", dir)
                put("entries", buildJsonArray { shown.forEach { add(it) } })
                put("returned", shown.size)
                put("total", entries.size)
                put("truncated", shown.size < entries.size)
                put("identity", identity)
            }.toString(),
        )
    }

    private suspend fun delete(ctx: ToolContext, path: String, args: JsonObject): ToolResult {
        val identity = whoami(ctx)
        val normalized = normalizePath(path)
        val forced = forceRequested(args)
        // 二次防线：validate() 已经在签发令牌前拦过；直接调用 call() 的入口仍然安全
        if (isProtectedPath(normalized) && !forced) {
            return protectedPathError(path, normalized, identity)
        }
        val st = ctx.shell.run("stat -c '%F' ${quote(path)} 2>&1", 8_000)
        if (st.exitCode != 0 || st.stdout.isBlank()) return failure("delete", path, st, identity)
        val isDir = st.stdout.contains("directory")
        val cmd = if (isDir) "rmdir ${quote(path)} 2>&1" else "rm -f ${quote(path)} 2>&1"
        val r = ctx.shell.run(cmd, 20_000)
        if (r.exitCode != 0 || r.stderr.isNotBlank()) return failure("delete", path, r, identity)
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("deleted", true)
                put("was_dir", isDir)
                put("identity", identity)
                if (isProtectedPath(normalized) && forced) {
                    // 强制放行要留在结果里，审阅/事后审计能看到这不是普通删除
                    put("code", "protected_path_forced")
                    put("note", "目标是系统关键路径，本次由调用方显式传 force:true 强制删除；操作不可回滚")
                }
            }.toString(),
        )
    }
}
