package io.github.jiang990.mimir.tools

/**
 * 只读命令闸门（服务端强制，不靠客户端自律）。
 *
 * `shell` / `su_shell` 带 `readonly: true` 时走这里：只放行「看一眼」类的命令，
 * 出现任何改写、串联、重定向、替换的迹象就直接拒绝。这是**白名单**而不是黑名单：
 * 不在表里的命令一律拒绝，宁可误杀也不放过。
 *
 * 明确的能力边界（不假装比实际更强）：
 * - 只做词法判断，不能阻止被白名单命令本身带出来的副作用（例如 `logcat -c` 会清缓冲区，
 *   它不在表里，但 `dumpsys` 之类的子命令无法穷举）；
 * - 因此这是「降低误操作概率」的护栏，不是沙箱；真要把权限收死，用全局只读模式。
 */
object ReadOnlyShell {

    /** 放行的首个词。全部是只读或查询语义。 */
    private val ALLOWED_HEADS = setOf(
        "ls", "ll", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "sed", "awk", "cut", "sort", "uniq", "tr", "jq",
        "stat", "file", "df", "du", "find", "readlink", "realpath", "md5sum", "sha1sum", "sha256sum",
        "id", "whoami", "uname", "uptime", "date", "getprop", "dumpsys", "pidof", "ps", "top", "free",
        "ip", "ss", "netstat", "ifconfig", "ping", "getenforce", "wm", "settings", "cmd", "pm", "am",
        "logcat", "which", "type", "printenv", "env", "mount", "lsblk", "cmdline",
    )

    /** 出现这些字符就说明想串联/重定向/替换，只读模式一律拒绝。 */
    private val FORBIDDEN_CHARS = listOf(";", "&", "|", ">", "<", "`", "$(", "\n", "\r", "&&", "||")

    /** 这些子命令即使首词在白名单里也会改状态，直接拒绝。 */
    private val FORBIDDEN_PATTERNS = listOf(
        " install", " uninstall", " clear", " disable", " enable", " delete", " remove",
        " reboot", " halt", " poweroff", " format", " wipe", " push", " pull",
        " setprop", " settings put", " cmd package", " am start", " am force-stop", " am kill",
        " kill ", " killall", " monkey", " screencap -p", " input ",
    )

    /** 返回 null 表示放行；返回字符串表示拒绝原因。 */
    fun rejectReason(command: String): String? {
        val cmd = command.trim()
        if (cmd.isEmpty()) return "命令为空"
        FORBIDDEN_CHARS.firstOrNull { cmd.contains(it) }?.let {
            return "只读模式不允许出现 `$it`（串联/重定向/命令替换）"
        }
        val head = cmd.substringBefore(' ').substringAfterLast('/')
        if (head !in ALLOWED_HEADS) {
            return "只读模式只放行查询类命令，`$head` 不在白名单内"
        }
        val lowered = " $cmd "
        FORBIDDEN_PATTERNS.firstOrNull { lowered.contains(it) }?.let {
            return "只读模式拒绝该子命令（命中 `$it`）"
        }
        return null
    }
}
