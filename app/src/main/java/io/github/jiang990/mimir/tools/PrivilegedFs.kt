package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.privilege.ShellResult

/**
 * 需要碰文件系统时的**唯一**入口。
 *
 * 教训：`file` 改成走特权 shell 后，`undo` 的还原逻辑还在用 `java.io.File`（应用 uid），
 * 于是同一个路径「写得进去、删不掉」。逐工具修必然继续漏，所以统一收敛到这里：
 * 任何工具要读写设备文件，都走 [sh]，身份与 `shell` 一致（root 下就是 root）。
 */
object PrivilegedFs {

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    suspend fun sh(ctx: ToolContext, cmd: String, timeoutMs: Int = 15_000): ShellResult =
        ctx.shell.run(cmd, timeoutMs)

    suspend fun exists(ctx: ToolContext, path: String): Boolean =
        sh(ctx, "test -e ${quote(path)} && echo 1 || echo 0", 8_000).stdout.trim() == "1"

    suspend fun isDir(ctx: ToolContext, path: String): Boolean =
        sh(ctx, "test -d ${quote(path)} && echo 1 || echo 0", 8_000).stdout.trim() == "1"

    suspend fun size(ctx: ToolContext, path: String): Long =
        sh(ctx, "stat -c '%s' ${quote(path)} 2>/dev/null", 8_000).stdout.trim().toLongOrNull() ?: -1L

    /** 删除文件；成功返回 null，失败返回原因。 */
    suspend fun delete(ctx: ToolContext, path: String): String? {
        val r = sh(ctx, "rm -f ${quote(path)} 2>&1", 20_000)
        if (r.timedOut) return "删除超时：$path"
        if (exists(ctx, path)) {
            return "删除失败：$path（${r.stderr.trim().ifBlank { "仍在存在" }}）"
        }
        return null
    }

    /** 把 [source]（通常是 App cache 里的备份）写回 [target]，必要时建父目录。 */
    suspend fun restore(ctx: ToolContext, source: String, target: String): String? {
        val parent = target.substringBeforeLast('/', "")
        val cmd = buildString {
            if (parent.isNotEmpty()) append("mkdir -p ${quote(parent)} 2>/dev/null; ")
            append("cp -f ${quote(source)} ${quote(target)} 2>&1")
        }
        val r = sh(ctx, cmd, 30_000)
        if (r.timedOut) return "还原超时：$target"
        if (!exists(ctx, target)) return "还原失败：$target（${r.stderr.trim().ifBlank { "目标不存在" }}）"
        return null
    }

    /**
     * 目录递归体积（KB→字节）。
     *
     * 统计失败（超时/命令失败/输出不是数字）时返回 **-1**，而不是 0：
     * 0 会被读成「空目录」，让审阅者低估一次目录删除的代价（尤其是 `/`）。
     * 调用方必须把负数解释为「体积不可知」。
     */
    suspend fun duBytes(ctx: ToolContext, path: String): Long {
        // 根目录的递归体积没有可信数字：`du -sk /` 会跨 /proc、/sys，通常超时或被跳过。
        // 直接按「不可知」返回 -1，避免把 0 当成空目录交给审阅者。
        val normalized = path.trim().replace(Regex("/+"), "/").trimEnd('/')
        if (normalized.isEmpty()) return -1L
        return try {
            val r = sh(ctx, "du -sk ${quote(path)} 2>/dev/null", 15_000)
            if (r.timedOut || r.busy || r.exitCode != 0) {
                -1L
            } else {
                val kb = r.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
                if (kb == null || kb < 0L) -1L else kb * 1024
            }
        } catch (t: Throwable) {
            -1L
        }
    }
}
