package io.github.jiang990.mimir.tools

import android.content.pm.ApplicationInfo
import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `pkg_list`（core / safe）——只读列包（design.md §6.4 拆分自原 `pkg` 的 `list`）。
 *
 * 直接问 PackageManager，**不走 shell**：不依赖特权后端，也不需要 `pm` 命令。
 * 因此可以放心标成只读（风险 SAFE、`readOnly=true`），annotations 不再被迫写成「可能写入」。
 *
 * 逐包字段：`package` / `apk_path` / `system` / `enabled` / `version_name` / `label` / `stock_remnant`。
 * 单个包取 label 失败只把该字段置空，不影响整体结果。
 */
object PkgListTool : MimirTool {

    override val name: String = "pkg_list"
    override val description: String =
        "只读列出已安装应用（包名、APK 路径、是否系统应用、是否启用、版本名、应用名、是否 del-app 残留）；默认只列第三方"
    override val shortDescription: String = "列出已安装应用及版本、路径与启用状态"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.PKG)

    override val readOnly: Boolean = true

    /** ColorOS 预装被卸载后残留的目录前缀。 */
    private const val DEL_APP_PREFIX = "/my_stock/del-app/"

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("include_system") {
                put("type", "boolean")
                put("description", "是否包含系统应用；默认 false，只列第三方应用")
                put("default", false)
            }
        }
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val includeSystem = args.booleanOrNull("include_system") ?: false
        return withContext(Dispatchers.IO) { listPackages(ctx, includeSystem) }
    }

    private fun listPackages(ctx: ToolContext, includeSystem: Boolean): ToolResult {
        val pm = ctx.appContext.packageManager
        val infos = try {
            pm.getInstalledPackages(0)
        } catch (t: Throwable) {
            return ToolResult.error("读取已安装应用失败：${t.message ?: t.javaClass.simpleName}")
        }

        val entries = infos.mapNotNull { info ->
            val app = info.applicationInfo ?: return@mapNotNull null
            val system = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && system) return@mapNotNull null

            val apkPath = app.sourceDir ?: ""
            // 取不到名字只让该字段为空，不能因为一个包整体失败。
            val label = try {
                pm.getApplicationLabel(app).toString()
            } catch (t: Throwable) {
                ""
            }

            info.packageName to buildJsonObject {
                put("package", info.packageName)
                put("apk_path", apkPath)
                put("system", system)
                put("enabled", app.enabled)
                put("version_name", info.versionName ?: "")
                put("label", label)
                put("stock_remnant", apkPath.startsWith(DEL_APP_PREFIX))
            }
        }.sortedBy { it.first }

        val text = buildJsonObject {
            put("count", entries.size)
            put("include_system", includeSystem)
            put("packages", buildJsonArray { entries.forEach { add(it.second) } })
        }.toString()
        return ToolResult.ok(text)
    }
}
