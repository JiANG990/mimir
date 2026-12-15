package io.github.jiang990.mimir.tools

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

/**
 * `app_info`（dev / safe）——判断装的是不是新版（design.md §0.1）。
 *
 * 返回 versionName/versionCode、首装与更新时间、min/target SDK、ABI、
 * 签名证书 sha256、权限清单与是否系统应用。包不存在返回 error。
 */
object AppInfoTool : MimirTool {

    override val name: String = "app_info"
    override val description: String =
        "查询某个包的 versionName/versionCode、首装与更新时间、min/target SDK、ABI、签名 sha256、权限与是否系统应用"
    override val shortDescription: String = "查询指定应用的版本、签名、权限与 ABI"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = setOf(Cap.APP_INFO)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("package") {
                put("type", "string")
                put("description", "包名，如 io.github.jiang990.mimir（不能为空）")
                put("minLength", 1)
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("package")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val pkgName = args.stringOrNull("package")?.trim()
        if (pkgName.isNullOrBlank()) return ToolResult.error("缺少参数 package")

        val pm = ctx.appContext.packageManager
        return withContext(Dispatchers.IO) {
            val info = try {
                loadPackageInfo(pm, pkgName)
            } catch (e: PackageManager.NameNotFoundException) {
                return@withContext ToolResult.error("包不存在：$pkgName")
            } catch (t: Throwable) {
                return@withContext ToolResult.error("读取包信息失败：${t.message ?: t.javaClass.simpleName}")
            }

            val app = info.applicationInfo
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                legacyVersionCode(info)
            }

            ToolResult.ok(
                buildJsonObject {
                    put("package", info.packageName)
                    put("version_name", info.versionName ?: "")
                    put("version_code", versionCode)
                    put("first_install_time", info.firstInstallTime)
                    put("last_update_time", info.lastUpdateTime)
                    put("min_sdk", app?.minSdkVersion ?: 0)
                    put("target_sdk", app?.targetSdkVersion ?: 0)
                    // primaryCpuAbi / secondaryCpuAbi 不在公开 SDK 里（编译期不可见），
                    // 用 nativeLibraryDir 的末段作为该 APK 实际使用的 ABI。
                    put("abis", buildJsonArray {
                        val abi = app?.nativeLibraryDir?.trimEnd('/')?.substringAfterLast('/').orEmpty()
                        if (abi.isNotBlank()) add(kotlinx.serialization.json.JsonPrimitive(abi))
                    })
                    put("signatures_sha256", buildJsonArray {
                        signatureDigests(info).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    })
                    put("permissions", buildJsonArray {
                        (info.requestedPermissions ?: emptyArray()).forEach {
                            add(kotlinx.serialization.json.JsonPrimitive(it))
                        }
                    })
                    put("is_system", app != null && (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                }.toString(),
            )
        }
    }

    /** minSdk 26：API 28+ 用 GET_SIGNING_CERTIFICATES，26/27 退回 GET_SIGNATURES。 */
    private fun loadPackageInfo(pm: PackageManager, pkgName: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            loadPackageInfoLegacy(pm, pkgName)
        }

    @Suppress("DEPRECATION")
    private fun loadPackageInfoLegacy(pm: PackageManager, pkgName: String): PackageInfo =
        pm.getPackageInfo(pkgName, PackageManager.GET_SIGNATURES)

    @Suppress("DEPRECATION")
    private fun legacyVersionCode(info: PackageInfo): Long = info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun legacySignatures(info: PackageInfo): Array<Signature> = info.signatures ?: emptyArray()

    private fun signatureDigests(info: PackageInfo): List<String> {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners ?: emptyArray()
        } else {
            legacySignatures(info)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            digest.reset()
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}
