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
    override val shortDescription: String = "读写、列目录、查看与删除设备文件"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.FILE)

    private const val MAX_READ_BYTES = 1024 * 1024

    /** 摘要计算的文件大小上限：超过后不再整文件哈希（只返回 sha256:null），避免大文件读一页也算全文。 */
    private const val MAX_DIGEST_BYTES = 64L * 1024 * 1024
    private const val MAX_LIST = 2000

    /** offset 上限：超过它就一定越界，越界与「读不到」必须由调用方通过 offset 回显自行判断。 */
    private const val MAX_OFFSET = 9_007_199_254_740_991L
    /** 写入上限与读取上限一致：1 MiB（Base64 解码后）。 */
    private const val MAX_WRITE_BYTES = MAX_READ_BYTES
    /** 1 MiB 字节按 Base64 展开后的最大字符数（含补齐）。 */
    private const val MAX_WRITE_B64_LENGTH = ((MAX_WRITE_BYTES + 2) / 3) * 4

    /** 写入/删除前的路径判定统一由同包的 [PathPolicy] 负责，避免各工具各写一份。 */
    private fun forceRequested(args: JsonObject): Boolean = args.booleanOrNull("force") == true

    private fun protectedPathError(path: String, normalized: String, identity: String): ToolResult =
        ToolResult.error(
            buildJsonObject {
                put("code", "protected_path")
                put("path", path)
                put("normalized_path", normalized)
                put(
                    "error",
                    "该路径属于受保护范围（系统关键路径或挂载点本身），已拦截；" +
                        "确实要删请显式传 force:true（挂载根下的普通文件不受保护）",
                )
                put("identity", identity)
            }.toString(),
        )

    override fun mutating(args: JsonObject): Boolean {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        return op == "write" || op == "delete"
    }

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return "缺少参数 op（read|write|list|stat|delete）"
        if (op !in setOf("read", "write", "list", "stat", "delete")) {
            return "op 非法：$op（可选 read|write|list|stat|delete）"
        }
        val path = args.stringOrNull("path")?.trim()
        if (path.isNullOrBlank()) return "缺少参数 path"
        if (op == "write") {
            // 非法 Base64 以前会一路走到审批：审阅者看到一张「写入 N 字节」的卡片，
            // 实际批准后才在 call() 里解码失败。必须在签发批准令牌之前拒绝。
            val dataB64 = args.stringOrNull("data_b64") ?: return "write 需要参数 data_b64"
            val decoded = try {
                Base64.decode(dataB64, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                return "invalid_arguments: data_b64 不是合法的 Base64（${e.message ?: "解码失败"}）"
            }
            if (decoded.size > MAX_WRITE_BYTES) {
                return "invalid_arguments: data_b64 解码后 ${decoded.size} 字节，" +
                    "超过写入上限 $MAX_WRITE_BYTES 字节（请拆分后用 shell 分块写入）"
            }
        }
        if (op == "read" || op == "list") {
            // offset/limit 对 read 是字节、对 list 是条目；两者都必须显式校验，
            // 不能静默夹取（以前 list 干脆完全忽略这两个参数，传了也返回整表）。
            // 「传了解析不了」同样拒绝，不再退回默认/0。
            if (args.containsKey("offset")) {
                val raw = (args["offset"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val offset = raw?.toLongOrNull()
                    ?: return "invalid_arguments: offset 需为整数（0..$MAX_OFFSET），" +
                        "当前值无法解析：${raw ?: "null"}；read 是字节偏移、list 是条目偏移，分页都从 0 开始"
                if (offset < 0) {
                    return "invalid_arguments: 参数 offset 需 >= 0（当前 $offset；read=字节偏移，list=条目偏移）"
                }
                if (offset > MAX_OFFSET) {
                    return "invalid_arguments: 参数 offset 需 <= $MAX_OFFSET（当前 $offset）"
                }
            }
            if (args.containsKey("limit")) {
                val raw = (args["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val limit = raw?.toIntOrNull()
                    ?: return "invalid_arguments: limit 需为整数，当前值无法解析：${raw ?: "null"}" +
                        "（read 按字节、list 按条目）"
                if (limit < 1) {
                    return "invalid_arguments: 参数 limit 需 >= 1（当前 $limit；read=字节数，list=条目数）"
                }
                if (op == "read" && limit > MAX_READ_BYTES) {
                    return "invalid_arguments: 参数 limit 需 <= $MAX_READ_BYTES（read 单次字节上限，当前 $limit）；" +
                        "超过上限请配合 offset 分页"
                }
                if (op == "list" && limit > MAX_LIST) {
                    return "invalid_arguments: 参数 limit 需 <= $MAX_LIST（list 单页条目上限，当前 $limit）"
                }
            }
        }
        if (!path.startsWith("/")) return "invalid_arguments: path 必须是绝对路径（以 / 开头）：$path"
        if (path.any { it < ' ' || it == '\u007F' }) {
            return "invalid_arguments: 路径含控制字符（禁止 NUL/换行/制表符等）：${path.map { if (it < ' ' || it == '\u007F') "\\u%04x".format(it.code) else it.toString() }.joinToString("")}"
        }
        val normalized = PathPolicy.normalize(path)
        // 反斜杠不是 Android 路径分隔符。若规范化后连已知挂载根都不匹配，说明这是畸形路径：
        // 这种路径 app 无法 stat，跳过存在性检查直接签令牌就会得到
        // `approval_required` 且 `preview.exists:false` 的矛盾结果，因此直接拒绝。
        if (normalized.contains('\\') && !PathPolicy.hasKnownMountRoot(normalized)) {
            return "invalid_arguments: 路径不属于任何已知挂载点，疑似非法路径：$path"
        }
        if (op == "delete" || op == "write") {
            // 必须在签发批准令牌之前拦下：否则审阅者会先收到一条「删除 /system」「写入 /data/adb」的
            // 申请，批准后才被 call() 拒绝，受保护路径的承诺就失效了。
            // write 与 delete / download 共用同一份 PathPolicy 判定——历史上 write 漏过一次。
            val verb = if (op == "write") "写入" else "删除"
            PathPolicy.checkWritable(path, forceRequested(args), verb)?.let { return it }
        }
        // 存在性判定放在受保护判定之后：受保护的路径不必告诉调用方它存不存在。
        // 只查 app 自己能 stat 的位置——`/data/adb`、`/system` 这类 app uid 看不到的路径
        // 用 File.exists() 会把合法路径误判成不存在。
        val statTarget = when (op) {
            "delete" -> normalized
            "write" -> normalized.substringBeforeLast('/').ifEmpty { "/" }
            else -> null
        }
        if (statTarget != null && PathPolicy.isAppReadableRoot(statTarget) && !java.io.File(statTarget).exists()) {
            return if (op == "write") {
                "not_found: 父目录不存在：$statTarget（write 不会自动建目录）"
            } else {
                "not_found: 路径不存在：$normalized（未签发批准令牌）"
            }
        }
        return null
    }



    /** 只在「write/delete + force=true」且路径确实受保护时返回该路径。 */
    override fun forcedPath(args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op != "write" && op != "delete") return null
        if (args.booleanOrNull("force") != true) return null
        val path = args.stringOrNull("path")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val verb = if (op == "write") "写入" else "删除"
        val decision = PathPolicy.decide(path, force = true, verb = verb)
        return (decision as? PathPolicy.PathDecision.Forced)?.path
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
                put("description", "write 必填：内容（Base64），解码后不得超过 1 MiB")
                put("maxLength", MAX_WRITE_B64_LENGTH)
            }
            putJsonObject("offset") {
                put("type", "integer")
                put("maximum", MAX_OFFSET)
                put("minimum", 0)
                put(
                    "description",
                    "read=字节偏移，list=条目偏移；默认 0。read 超过文件长度、list 超过 total 时返回空结果而非报错",
                )
                put("x-error-hint", "read 按字节、list 按条目分页，都从 0 开始递增")
            }
            putJsonObject("limit") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", MAX_READ_BYTES)
                put(
                    "description",
                    "read=最多读取字节（默认 1 MiB，上限 1 MiB）；list=最多返回条目（默认 $MAX_LIST，上限 $MAX_LIST）",
                )
                put("x-error-hint", "read 要读全文请省略 limit；list 默认整表，超过 MAX_LIST 时 truncated=true")
            }
            putJsonObject("if_digest") {
                put("type", "string")
                put(
                    "description",
                    "可选：上次 read 得到的 sha256（对文件原始字节计算，不是解码后的文本）。" +
                        "与当前文件摘要相同则只返回 {unchanged:true, sha256, bytes_total}、不返回 data_b64（省 token）；" +
                        "不同或未传则按现有行为返回内容，并在结果里带 sha256 供下次使用；" +
                        "非普通文件（如 /dev/zero）或超过 64 MiB 的文件不计算摘要，返回 sha256:null",
                )
            }
            putJsonObject("force") {
                put("type", "boolean")
                put(
                    "description",
                    "write 与 delete 都生效：显式允许写入或删除系统关键路径（/system、/boot、/data/adb 等），默认 false。" +
                        "带 force 的调用仍需审批，卡片会标 forced:true；批准执行成功后结果带 code=protected_path_forced",
                )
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
            "list" -> list(ctx, pathText, args)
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

    /** 对文件原始字节求 sha256；命令不可用或输出异常时返回 null（不影响正常读取）。 */
    private suspend fun fileSha256(ctx: ToolContext, path: String): String? {
        val r = ctx.shell.run("sha256sum ${quote(path)} 2>/dev/null", 10_000)
        if (r.timedOut || r.busy || r.exitCode != 0) return null
        val token = r.stdout.trim().substringBefore('\n').substringBefore(' ').trim()
        return token.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }?.lowercase()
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
        val offset = ((args["offset"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L)
            .coerceIn(0L, MAX_OFFSET)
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
        val start = if (total > 0) minOf(offset, total) else offset

        // 文件摘要按原始字节算（不是 Base64 解码后的文本），命中 if_digest 时直接返回
        // unchanged，不读正文、不做 Base64，省掉整个内容传输。
        // 只对常规文件算摘要：/dev/zero 这类字符设备、fifo 会读不完（sha256sum 卡死）；
        // 超过 MAX_DIGEST_BYTES 的大文件也不整文件哈希，避免读一页却要扫全文。
        val isRegularFile = stParts.getOrNull(1).orEmpty().contains("regular")
        val sha256 = if (isRegularFile && (total == 0L || total <= MAX_DIGEST_BYTES)) {
            fileSha256(ctx, path)
        } else {
            null
        }
        val wantDigest = args.stringOrNull("if_digest")?.trim()?.lowercase()
        if (!wantDigest.isNullOrEmpty() && sha256 != null && wantDigest == sha256) {
            return ToolResult.ok(
                buildJsonObject {
                    put("path", path)
                    put("unchanged", true)
                    put("sha256", sha256)
                    put("bytes_total", if (total > 0) total else start)
                    put("offset", start)
                    put("identity", identity)
                }.toString(),
            )
        }

        // 不依赖 st_size 的流式读取：procfs/sysfs 的 st_size 恒为 0，旧实现用
        // min(limit, total - start) 算出 want=0，/proc/version 这类文件会被静默读空。
        // tail|head 只按字节数截断，对伪文件与无限流（/dev/zero）同样成立——
        // head 读满 limit 即关闭管道，tail 随即结束；/dev/null 读 0 字节是正确结果。
        val cmd = "tail -c +${start + 1} ${quote(path)} 2>/dev/null | head -c $limit | base64 -w0"
        val r = ctx.shell.run(cmd, 20_000)
        if (r.timedOut || r.busy) return failure("read", path, r, identity)
        val b64 = r.stdout.trim()
        val readBytes = if (b64.isEmpty()) {
            0
        } else {
            try {
                Base64.decode(b64, Base64.DEFAULT).size
            } catch (e: IllegalArgumentException) {
                0
            }
        }

        // st_size > 0 时是真实大小；伪文件系统没有可用大小，只能给「偏移 + 实际读到」
        // 的估计值，此时读满 limit 即视为还有剩余（truncated）。
        val bytesTotal = if (total > 0) total else start + readBytes
        val truncated = if (total > 0) start + readBytes < total else readBytes >= limit
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("offset", start)
            // 请求越界时把「你要的位置」也带回去：否则调用方只看到 offset 被夹到文件尾，分不清是读完了还是越界
            if (offset > start) {
                put("offset_requested", offset)
                put("offset_out_of_range", true)
            }
                put("bytes_total", bytesTotal)
                if (sha256 == null) put("sha256", kotlinx.serialization.json.JsonNull) else put("sha256", sha256)
                put("data_b64", b64)
                put("truncated", truncated)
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
        val forcedWrite = PathPolicy.isProtected(PathPolicy.normalize(path)) && forceRequested(args)
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("bytes", bytes.size)
                put("identity", identity)
                if (forcedWrite) {
                    put("code", "protected_path_forced")
                    put("note", "目标是系统关键路径，本次由调用方显式传 force:true 强制写入")
                }
            }.toString(),
        )
    }

    private suspend fun list(ctx: ToolContext, dir: String, args: JsonObject): ToolResult {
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
        val total = entries.size
        // truncated 是「整表超过一页上限」，与分页无关；分页只截取 start..start+limit 这一段。
        val truncated = total > MAX_LIST
        // validate() 已拦下非法值；这里 coerce 只是直接调用 call() 时的纵深防御。
        val start = ((args["offset"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
        val pageSize = ((args["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?.toIntOrNull() ?: MAX_LIST).coerceIn(1, MAX_LIST)
        // offset 超过 total 时返回空页且 has_more=false；不回退到 0，也不报错。
        val page: List<JsonObject> = if (start >= total) {
            emptyList()
        } else {
            entries.subList(start.toInt(), minOf(start + pageSize, total.toLong()).toInt())
        }
        val hasMore = start + page.size < total
        return ToolResult.ok(
            buildJsonObject {
                put("path", dir)
                put("entries", buildJsonArray { page.forEach { add(it) } })
                put("offset", start)
                put("returned", page.size)
                put("total", total)
                put("has_more", hasMore)
                put("truncated", truncated)
                put("identity", identity)
            }.toString(),
        )
    }

    private suspend fun delete(ctx: ToolContext, path: String, args: JsonObject): ToolResult {
        val identity = whoami(ctx)
        val normalized = PathPolicy.normalize(path)
        val forced = forceRequested(args)
        // 二次防线：validate() 已经在签发令牌前拦过；直接调用 call() 的入口仍然安全
        if (PathPolicy.isProtected(normalized) && !forced) {
            return protectedPathError(path, normalized, identity)
        }
        val st = ctx.shell.run("stat -c '%F' ${quote(path)} 2>&1", 8_000)
        if (st.exitCode != 0 || st.stdout.isBlank()) {
            // `rm -f` 对不存在的路径是静默成功：以前先 stat 再 rm，stat 失败也必须
            // 明确区分「本来就没有」和「没权限看」，不能都用一句泛化错误糊过去。
            val msg = st.stdout + " " + st.stderr
            if (msg.contains("No such file", true) || msg.contains("not exist", true)) {
                return ToolResult.error(
                    buildJsonObject {
                        put("code", "delete_noop")
                        put("path", path)
                        put("deleted", false)
                        put("identity", identity)
                        put("note", "路径不存在，未做任何变更（没有签发过令牌，也没有调用 rm）")
                    }.toString(),
                )
            }
            return failure("delete", path, st, identity)
        }
        val isDir = st.stdout.contains("directory")
        val cmd = if (isDir) "rmdir ${quote(path)} 2>&1" else "rm -f ${quote(path)} 2>&1"
        val r = ctx.shell.run(cmd, 20_000)
        if (r.exitCode != 0 || r.stderr.isNotBlank()) return failure("delete", path, r, identity)
        // rm -f 的退出码永远可信不了：删完再 stat 一次，还在就不能报 deleted:true
        val after = ctx.shell.run("stat -c '%F' ${quote(path)} 2>&1", 8_000)
        if (after.exitCode == 0 && after.stdout.isNotBlank()) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "delete_incomplete")
                    put("path", path)
                    put("deleted", false)
                    put("identity", identity)
                    put("note", "rm 返回成功但路径仍然存在，可能是权限或挂载只读")
                }.toString(),
            )
        }
        return ToolResult.ok(
            buildJsonObject {
                put("path", path)
                put("deleted", true)
                put("was_dir", isDir)
                put("identity", identity)
                if (PathPolicy.isProtected(normalized) && forced) {
                    // 强制放行要留在结果里，审阅/事后审计能看到这不是普通删除
                    put("code", "protected_path_forced")
                    put("note", "目标是系统关键路径，本次由调用方显式传 force:true 强制删除；操作不可回滚")
                }
            }.toString(),
        )
    }
}
