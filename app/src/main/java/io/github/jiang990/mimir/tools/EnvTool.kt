package io.github.jiang990.mimir.tools

import android.os.Build
import android.os.SystemClock
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `env`（dev / safe）——环境事实（design.md §0.1）。
 *
 * 全部来自 Android 框架 API（Build / Resources / Configuration），不依赖 shell，
 * 因此任何后端下都能返回真实值。
 */
object EnvTool : MimirTool {

    override val name: String = "env"
    override val description: String =
        "返回 SDK 版本、ABI、屏幕宽高与密度、locale、机型、厂商、产品名、build id、Java VM 与开机时长，无参数"
    override val shortDescription: String = "读取 SDK、ABI、屏幕密度、机型等环境信息"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.ENV)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("required", buildJsonArray {})
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val resources = ctx.appContext.resources
        val metrics = resources.displayMetrics
        val configuration = resources.configuration
        val locale = configuration.locales[0].toLanguageTag()

        val text = buildJsonObject {
            put("sdk_int", Build.VERSION.SDK_INT)
            put("abi", buildJsonArray { Build.SUPPORTED_ABIS.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            putJsonObject("screen") {
                put("w", metrics.widthPixels)
                put("h", metrics.heightPixels)
                put("density_dpi", metrics.densityDpi)
            }
            put("locale", locale)
            put("model", Build.MODEL)
            put("manufacturer", Build.MANUFACTURER)
            put("product", Build.PRODUCT)
            put("build_id", Build.ID)
            put("java_vm", listOfNotNull(
                System.getProperty("java.vm.name"),
                System.getProperty("java.vm.version"),
            ).joinToString(" ").trim())
            put("uptime_s", SystemClock.elapsedRealtime() / 1000L)
        }.toString()
        return ToolResult.ok(text)
    }
}
