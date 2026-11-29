package io.github.jiang990.mimir.tools

/**
 * 路径参数的统一校验入口。
 *
 * 以前每个工具各自手写一份保护判定，结果就是「修了 `file` 漏了 `download`」——
 * `download` 的 `path` 能直接往 `/data/adb`、`/system` 落盘，绕过了整个
 * `protected_path` 底线。这里把「什么路径可写」收成一处，任何接受路径参数的工具
 * 都必须经过 [checkWritable]，判定点在签发批准令牌之前。
 */
internal object PathPolicy {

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
    fun normalize(raw: String): String {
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

    fun isWritableException(normalized: String): Boolean =
        WRITABLE_EXCEPTIONS.any { allowed ->
            normalized == allowed || normalized.startsWith("$allowed/")
        }

    /** 可写例外优先放行，然后分「整树保护」和「仅保护自身」两档。 */
    fun isProtected(normalized: String): Boolean {
        if (isWritableException(normalized)) return false
        if (normalized in SELF_ONLY_PROTECTED_PATHS) return true
        return TREE_PROTECTED_PATHS.any { guarded ->
            normalized == guarded || normalized.startsWith("$guarded/")
        }
    }

    /** 规范化后的路径是否落在某个已知挂载根（或其子路径）下。 */
    fun hasKnownMountRoot(normalized: String): Boolean =
        normalized == "/" || KNOWN_MOUNT_ROOTS.any { root ->
            normalized == root || normalized.startsWith("$root/")
        }

    /** app 自身 uid 能 stat 的挂载根：只有这些位置适合在令牌前做存在性判定。 */
    fun isAppReadableRoot(normalized: String): Boolean =
        listOf("/sdcard", "/storage/emulated/0", "/storage/self/primary").any { root ->
            normalized == root || normalized.startsWith("$root/")
        }

    /**
     * 路径判定三态：放行 / 受阻 / 强制放行。
     *
     * 把「受保护」与「已用 force 穿透」分开表达，审批层才能把「带 force 写系统路径」
     * 标成需要人审的高危操作，而不是和普通写入混在一起。
     */
    sealed class PathDecision {
        /** 不在保护范围内，直接放行。 */
        object Allow : PathDecision()

        /** 受保护（或畸形路径）被拒绝；[forceable] 表示调用方是否还能用 force 穿透。 */
        data class Protected(val path: String, val forceable: Boolean, val reason: String) : PathDecision()

        /** 受保护，但调用方显式给了 force，放行并保留原始拒绝原因供审计。 */
        data class Forced(val path: String, val originalReason: String) : PathDecision()
    }

    /**
     * 统一判定入口：调用方据此决定放行、拒绝，或把「强制穿透」标记给审批层。
     *
     * @param rawPath 调用方传入的原始路径（用于报错时展示）
     * @param force 调用方是否显式要求强制执行
     * @param verb 文案里的动作词，如「删除」「写入」
     */
    fun decide(rawPath: String, force: Boolean, verb: String): PathDecision {
        val normalized = normalize(rawPath)
        // 反斜杠不是 Android 路径分隔符。若规范化后连已知挂载根都不匹配，说明这是畸形路径：
        // 这种路径 app 无法 stat，跳过判定直接执行会给出自相矛盾的结果，force 也不放行。
        if (normalized.contains('\\') && !hasKnownMountRoot(normalized)) {
            return PathDecision.Protected(
                path = normalized,
                forceable = false,
                reason = "路径不属于任何已知挂载点，疑似非法路径：$rawPath",
            )
        }
        if (!isProtected(normalized)) return PathDecision.Allow
        val reason = "系统关键路径 $normalized 受保护，拒绝${verb}；确实要${verb}请显式传 force:true"
        return if (force) {
            PathDecision.Forced(path = normalized, originalReason = reason)
        } else {
            PathDecision.Protected(path = normalized, forceable = true, reason = reason)
        }
    }

    /**
     * 写入/删除前的统一判定（[decide] 的薄封装，保留原有文案与调用方）。
     *
     * @return null = 允许；否则是带结构化错误码前缀的文案
     */
    fun checkWritable(rawPath: String, force: Boolean, verb: String): String? =
        when (val decision = decide(rawPath, force, verb)) {
            is PathDecision.Allow, is PathDecision.Forced -> null
            is PathDecision.Protected -> if (decision.forceable) {
                "protected_path: 拒绝${verb}系统关键路径 ${decision.path}；" +
                    "该路径属于受保护范围（判定发生在签发批准令牌之前），确实要${verb}请显式传 force:true"
            } else {
                "invalid_arguments: ${decision.reason}"
            }
        }
}
