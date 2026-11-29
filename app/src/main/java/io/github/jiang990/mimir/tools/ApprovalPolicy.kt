package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 哪些操作必须先经外部 AI 批准（服务端策略表，唯一事实来源）。
 *
 * 原则不是「一刀切只读」，而是按「会不会改变设备状态」分级：
 * - 只读查询（list/get/stat/read/截图/net/wait/diagnose/shell_ro）直接放行；
 * - 会写、会删、会装、会点、会重启的，先返回 `approval_required` 和一段
 *   可审阅的动作摘要，外部 AI 明确同意后才执行。
 *
 * `shell` / `su_shell` 一律需要批准（只读查询已拆到独立工具 `shell_ro`）。
 *
 * 返回 null 表示无需批准；返回字符串就是给调用方看的「将要做什么」。
 */
object ApprovalPolicy {

    fun requiresApproval(tool: MimirTool, args: JsonObject): String? {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        return when (tool.name) {
            "shell" -> "以当前特权后端身份执行任意命令，可能改变设备状态"
            "su_shell" -> "以 root 身份执行任意命令"
            "shell_ro" -> null
            "file" -> when (op) {
                "read", "list", "stat", null -> null
                "write" -> "写入文件 ${args.stringOrNull("path").orEmpty()}"
                "delete" -> "删除 ${args.stringOrNull("path").orEmpty()}"
                else -> "文件操作 $op"
            }
            "pkg_list" -> null
            "pkg_manage" -> {
                val target = args.stringOrNull("package").orEmpty()
                val wipe = if (args.booleanOrNull("clear") == true) "并擦除应用数据（不可恢复）" else ""
                when (op) {
                    "install" -> "安装应用 ${args.stringOrNull("apk_path").orEmpty()}${args.stringOrNull("url").orEmpty()}"
                    "uninstall" -> "卸载 $target（可能连同数据一起删除）$wipe"
                    "stop" -> "强制停止 $target$wipe"
                    "disable" -> "禁用 $target$wipe"
                    "enable" -> "启用 $target"
                    else -> "包管理操作 $op"
                }
            }
            "settings" -> when (op) {
                "get", null -> null
                "put" -> "修改 ${args.stringOrNull("ns").orEmpty()}/${args.stringOrNull("key").orEmpty()} = ${args.stringOrNull("value").orEmpty()}"
                else -> "设置操作 $op"
            }
            "input" -> "注入输入事件（${op ?: "tap"}）"
            "monkey" -> "对 ${args.stringOrNull("package").orEmpty()} 随机点击，可能触发付费/删除等不可逆操作"
            "job" -> when (op) {
                "start" -> "启动后台命令：${args.stringOrNull("cmd").orEmpty()}"
                "kill" -> "终止后台任务 ${args.stringOrNull("job_id").orEmpty()}"
                else -> null
            }
            "clipboard_get" -> null
            "undo" -> if (op == "apply") "还原一次破坏性操作（会写设备状态）" else null
            "clipboard_set" -> "覆盖剪贴板内容"
            "download" -> {
                // download 默认不审批；但 path 落在受保护范围且调用方显式 force 时，
                // 这是一次「强制穿透」，必须让人看一眼，不能和普通下载混在一起。
                val path = args.stringOrNull("path")?.trim().orEmpty()
                if (path.isEmpty()) {
                    null
                } else {
                    val decision = PathPolicy.decide(path, args.booleanOrNull("force") == true, "写入")
                    if (decision is PathPolicy.PathDecision.Forced) {
                        "写入受保护路径 ${decision.path}（强制放行）"
                    } else {
                        null
                    }
                }
            }
            "update" -> if (op == "install") "安装更新并重启应用（可能覆盖当前版本）" else null
            "screen" -> null
            "forward" -> if (op == "list" || op == null) null else {
                val local = args.stringOrNull("local").orEmpty()
                val remote = args.stringOrNull("remote").orEmpty()
                val lan = if (args.booleanOrNull("allow_lan") == true) "（将对局域网开放：监听 0.0.0.0）" else ""
                if (remote.isBlank()) "端口转发操作 $op：local=$local$lan" else "端口转发操作 $op：local=$local remote=$remote$lan"
            }
            "mcp_apps" -> null
            "crash", "perf", "activity", "net", "wait", "env", "app_info", "ui", "logcat", "diagnose" -> null
            else -> if (tool.risk == RiskLevel.DANGEROUS) "高危操作 ${tool.name}" else null
        }
    }
}
