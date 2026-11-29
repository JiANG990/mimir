package io.github.jiang990.mimir.tools

/**
 * 包名的统一校验入口。
 *
 * 包名会被拼进 shell 命令（`pm uninstall …`、`am force-stop …`）并进入审批卡片的
 * action 摘要，所以必须在签发批准令牌之前就把字符集卡死：`com.x;echo PWNED`、
 * `com.x$(id)`、反引号、换行、`../../etc` 这类载荷一个都不能过。
 *
 * 规则：只允许字母、数字、下划线、点；必须以字母开头；段数不限（`android`、`a.b` 都合法）；
 * 每段以字母开头；总长度 1..255。首尾空白由调用方先 `trim()` 再传入。
 */
internal object PackageNames {

    private val RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*$")

    private const val MIN_LEN = 1
    private const val MAX_LEN = 255

    /** 返回 null 表示合法，否则返回中文拒绝原因（由调用方加 `invalid_arguments:` 前缀）。 */
    fun validate(raw: String): String? {
        if (raw.isEmpty()) {
            return "包名不能为空（只允许字母、数字、下划线和点，必须以字母开头，长度 $MIN_LEN..$MAX_LEN）"
        }
        if (raw.length > MAX_LEN) {
            return "包名长度需在 $MIN_LEN..$MAX_LEN 之间（当前 ${raw.length}）"
        }
        val illegal = raw.firstOrNull { !(it.isLetterOrDigit() && it.code < 128) && it != '_' && it != '.' }
        if (illegal != null) {
            return "包名含非法字符 ${describeChar(illegal)}（只允许字母、数字、下划线和点，" +
                "必须以字母开头，长度 $MIN_LEN..$MAX_LEN；分号、\$、反引号、换行、斜杠等一律拒绝）"
        }
        if (!RE.matches(raw)) {
            return "包名格式非法：${raw.take(64)}（需形如 com.example.app 或 android：每段以字母开头，" +
                "只允许字母、数字、下划线和点，长度 $MIN_LEN..$MAX_LEN）"
        }
        return null
    }

    /** 把控制字符转成可读形式，避免报错信息里出现裸换行把日志/审批卡片撕开。 */
    private fun describeChar(ch: Char): String = when {
        ch == '\n' -> "\"\\n\""
        ch == '\r' -> "\"\\r\""
        ch == '\t' -> "\"\\t\""
        ch == ';' -> "\";\""
        ch == '`' -> "\"`\""
        ch == '$' -> "\"\\$\""
        ch == '/' -> "\"/\""
        ch == '\\' -> "\"\\\\\""
        ch.isISOControl() -> "U+${ch.code.toString(16).uppercase().padStart(4, '0')}"
        else -> "\"$ch\""
    }
}
