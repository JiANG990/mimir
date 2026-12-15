package io.github.jiang990.mimir.tools

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `monkey`（debug / dangerous）——限定包名的 monkey 压测，返回是否崩溃与可复现 seed（design.md §0.3）。
 *
 * 安全约束：
 * - `package` 必填，且用 PackageManager 拒绝系统应用（`FLAG_SYSTEM`），避免乱点系统 UI；
 * - `events` 上限 1000，默认 300；
 * - 只跑指定包（`-p`），不动其他应用。
 *
 * 崩溃不当作工具错误：`crashed=true` 是有效结果；从输出里抓 `// CRASH` / `// NOT RESPONDING`
 * 段落裁剪到 40 行，`-v` 的其余噪声全部丢弃。
 */
object MonkeyTool : MimirTool {

    override val name: String = "monkey"
    override val description: String =
        "在指定应用上跑 monkey 随机事件（默认 300 次、节流 200ms），返回是否崩溃、崩溃摘要与可复现 seed。" +
            "拒绝系统应用；events 上限 1000；dangerous 工具。"
    override val shortDescription: String = "对指定应用跑随机事件并给出崩溃摘要"
    override val pkg: ToolPackage = ToolPackage.DEBUG
    override val risk: RiskLevel = RiskLevel.DANGEROUS
    override val requiredCaps: Set<Cap> = setOf(Cap.MONKEY)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("package") {
                put("type", "string")
                put("description", "目标应用包名（不能是系统应用）")
            }
            putJsonObject("events") {
                put("type", "integer")
                put("description", "随机事件数，默认 300，上限 1000")
                put("minimum", 1)
                put("maximum", 1000)
                put("default", 300)
            }
            putJsonObject("throttle_ms") {
                put("type", "integer")
                put("description", "事件间隔毫秒，默认 200，范围 0–1000")
                put("minimum", 0)
                put("maximum", 1000)
                put("default", 200)
            }
            putJsonObject("seed") {
                put("type", "integer")
                put("description", "可选：随机种子，复现问题时传入上次返回的 seed")
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("package")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val pkgName = args.stringOrNull("package")?.trim()
        if (pkgName.isNullOrEmpty()) return@withContext ToolResult.error("缺少参数 package")
        if (!PACKAGE_PATTERN.matches(pkgName)) {
            return@withContext ToolResult.error("参数 package 非法：$pkgName")
        }
        val events = (args.intOrNull("events") ?: 300).coerceIn(1, 1000)
        val throttleMs = (args.intOrNull("throttle_ms") ?: 200).coerceIn(0, 1000)
        val seed = args.intOrNull("seed")

        // 系统应用一律拒绝：monkey 可能点进设置、拨号等界面。
        val isSystemApp = try {
            val info = ctx.appContext.packageManager.getApplicationInfo(pkgName, 0)
            (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        } catch (e: PackageManager.NameNotFoundException) {
            return@withContext ToolResult.error("包未安装：$pkgName")
        }
        if (isSystemApp) {
            return@withContext ToolResult.error("拒绝在系统应用上运行 monkey：$pkgName（FLAG_SYSTEM 应用不在调试范围内）")
        }

        // monkey 本身是长命令，按事件数×节流估算预算，并压在 ShellRunner 上限之内。
        val budgetMs = (events.toLong() * throttleMs + 8_000).coerceIn(10_000L, 25_000L).toInt()
        val base = "monkey -p $pkgName -v --throttle $throttleMs --ignore-timeouts --ignore-crashes"
        val command = if (seed != null) "$base -s $seed $events" else "$base $events"
        var result = ctx.shell.run(command, budgetMs)
        if (result.exitCode == 127 && result.stdout.isBlank()) {
            // 个别镜像 PATH 里没有 monkey，退回绝对路径再试一次。
            result = ctx.shell.run("/system/bin/$command", budgetMs)
        }
        if (result.timedOut) {
            return@withContext ToolResult.error(
                buildJsonObject {
                    put("error", "monkey 超时（${budgetMs}ms）")
                    put("package", pkgName)
                    put("events", events)
                    put("seed", seed ?: -1)
                }.toString(),
            )
        }

        val crashed = result.stdout.contains("// CRASH") ||
            result.stdout.contains("// NOT RESPONDING") ||
            Regex("""ANR in """).containsMatchIn(result.stdout)
        val actualSeed = seed
            ?: Regex("""seed=(\d+)""").find(result.stdout)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val summary = summaryLines(result.stdout)
        val crashExcerpt = crashExcerpt(result.stdout)

        val text = buildJsonObject {
            put("crashed", crashed)
            put("exit_code", result.exitCode)
            put("package", pkgName)
            put("events", events)
            put("throttle_ms", throttleMs)
            if (actualSeed != null) put("seed", actualSeed)
            put("summary", summary)
            if (crashed) {
                put("crash_excerpt", buildJsonArray { crashExcerpt.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()
        ToolResult.ok(text)
    }

    /** 只保留 monkey 的结论行，`-v` 的事件流水全部丢掉。 */
    private fun summaryLines(stdout: String): String {
        val keywords = listOf("Events injected", "Dropped", "Network stats", "Monkey finished", "No activities")
        return stdout.lines()
            .map { it.trim() }
            .filter { line -> keywords.any { line.contains(it) } }
            .take(6)
            .joinToString("; ")
            .ifBlank { "（monkey 输出中没有汇总行）" }
            .take(400)
    }

    /** 从 `// CRASH` / `// NOT RESPONDING` 处开始，最多 40 行、总字符有上限。 */
    private fun crashExcerpt(stdout: String): List<String> {
        val lines = stdout.lines()
        val start = lines.indexOfFirst {
            it.contains("// CRASH") || it.contains("// NOT RESPONDING") || it.contains("ANR in ")
        }
        if (start < 0) return emptyList()
        val out = mutableListOf<String>()
        var used = 0
        for (line in lines.drop(start)) {
            if (out.size >= MAX_CRASH_LINES) break
            val clipped = line.trim().take(MAX_LINE_CHARS)
            if (used + clipped.length > CRASH_CHAR_BUDGET) break
            out.add(clipped)
            used += clipped.length
        }
        return out
    }

    private val PACKAGE_PATTERN = Regex("""[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+""")
    private const val MAX_CRASH_LINES = 40
    private const val MAX_LINE_CHARS = 240
    private const val CRASH_CHAR_BUDGET = 2_500
}
