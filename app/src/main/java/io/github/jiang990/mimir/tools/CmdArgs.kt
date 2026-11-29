package io.github.jiang990.mimir.tools

/**
 * 命令串参数（`cmd`）的公共上限。
 *
 * 这个限制原本在 `job`、`shell`、`su_shell` 三个工具里各写一份，结果是补了两处漏了第三处。
 * 现在只有这一个定义：任何接受 `cmd` 的工具都必须调用 [lengthError]，并在 schema 里
 * 声明 `maxLength`，`selfcheck` 会按 schema 自动核对「声明了就必须拦住」。
 */
internal object CmdArgs {

    /**
     * 单条命令的最大字符数。
     *
     * 取值与 `clipboard_set` 的文本上限一致。上限的意义不只是防内存：写操作会先签发
     * 批准令牌，令牌的审批卡片要完整渲染命令文本，20 万字符的载荷会让 UI 侧卡死。
     */
    const val MAX_CMD_CHARS = 65_536

    /**
     * 长度校验。
     *
     * @return null = 通过；否则是带 `invalid_arguments:` 前缀的说明
     */
    fun lengthError(cmd: String?): String? {
        if (cmd == null || cmd.length <= MAX_CMD_CHARS) return null
        return "invalid_arguments: 参数 cmd 长度不得超过 $MAX_CMD_CHARS（当前 ${cmd.length}）"
    }
}
