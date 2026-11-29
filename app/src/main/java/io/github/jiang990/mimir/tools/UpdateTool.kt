package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.update.UpdateArtifact
import io.github.jiang990.mimir.BuildConfig
import io.github.jiang990.mimir.MimirApp
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.BackendManager
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.privilege.Level
import io.github.jiang990.mimir.update.UpdateCheckException
import io.github.jiang990.mimir.update.UpdateChecker
import io.github.jiang990.mimir.update.UpdateFailure
import io.github.jiang990.mimir.update.UpdateInfo
import io.github.jiang990.mimir.update.InstallOutcome
import io.github.jiang990.mimir.update.UpdateInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * `update`（dev / sensitive）——应用自更新：查询状态、联网检查、执行已下载的更新包。
 *
 * 复用现有 OTA 组件：
 * - [UpdateChecker.check] 匿名查 GitHub Releases，失败抛 [UpdateCheckException]（文案已脱敏）；
 * - [UpdateInstaller.install] 用 FileProvider 拉起系统安装器；
 * - 更新包由界面下载到 `cacheDir/update/`，本工具只负责发现和执行，不自己下载
 *   （避免一次工具调用里长时间阻塞在 200MB 网络传输上）。
 *
 * 检查结果缓存在进程内（[lastCheckedAt] / [lastInfo]），`status` 不发网络请求。
 */
object UpdateTool : MimirTool {

    override val name: String = "update"
    override val description: String =
        "查询/执行应用自更新：status=读当前版本与上次检查结果，check=联网查最新 Release，" +
            "download=只下载不安装（返回 sha256 与签名指纹，不签发批准令牌），" +
            "install=安装已下载的更新包（需批准；优先静默安装，否则拉起系统安装器）"
    override val pkg: ToolPackage = ToolPackage.DEV
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.NET)

    private val OPS = setOf("status", "check", "download", "install")

    /** 更新缓存目录名（与 [UpdateInstaller] 约定一致）。 */
    private const val UPDATE_DIR = "update"

    /** 进程内检查缓存：应用重启后清空，只用于 status 展示。 */
    @Volatile
    private var lastCheckedAt: Long? = null

    @Volatile
    private var lastInfo: UpdateInfo? = null

    /** 只有 install 会改变设备状态；status/check 都是只读。 */
    override fun mutating(args: JsonObject): Boolean =
        args.stringOrNull("op")?.trim()?.lowercase() == "install"

    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return "invalid_arguments: 缺少参数 op（status|check|download|install）"
        if (op !in OPS) return "invalid_arguments: op 非法：$op（可选 status|check|download|install）"
        val confirm = args["confirm"]
        if (confirm != null) {
            val primitive = confirm as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                return "invalid_arguments: confirm 需为字符串（批准令牌）"
            }
        }
        return null
    }

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("enum", buildJsonArray {
                    listOf("status", "check", "download", "install").forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                })
                put(
                    "description",
                    "status=读当前版本与上次检查结果（不联网）/ check=联网检查最新 Release / " +
                        "download=只下载不安装并返回 sha256 与签名指纹（不签发令牌）/ install=安装已下载的更新包",
                )
            }
            putJsonObject("confirm") {
                put("type", "string")
                put("description", "批准令牌：install 首次调用返回 approval_required，确认后带同一令牌重调")
            }
        }
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
        if (op.isNullOrBlank()) return ToolResult.error("缺少参数 op（status|check|download|install）")
        return when (op) {
            "status" -> status(ctx)
            "check" -> check(ctx)
            "download" -> download(ctx)
            "install" -> install(ctx)
            else -> ToolResult.error("不支持的 op：$op（可选 status|check|download|install）")
        }
    }

    // ---------------------------------------------------------------- status

    /** 状态快照：当前版本、上次检查结果、开关与已缓存安装包。 */
    private suspend fun status(ctx: ToolContext): ToolResult {
        val info = lastInfo
        val cached = findCachedApk(ctx)
        return ToolResult.ok(
            buildJsonObject {
                put("current_version", BuildConfig.VERSION_NAME)
                put("version_code", BuildConfig.VERSION_CODE)
                if (info == null) {
                    put("latest_tag", JsonNull)
                    put("latest_version", JsonNull)
                    put("latest_version_code", JsonNull)
                } else {
                    put("latest_tag", info.tag)
                    put("latest_version", info.versionName)
                    put("latest_version_code", info.versionCode)
                }
                put("update_available", info != null)
                val checkedAt = lastCheckedAt
                if (checkedAt == null) put("last_checked_at", JsonNull) else put("last_checked_at", checkedAt)
                // 开关以应用设置为准；silent_install 表示当前后端是否可用特权通道静默安装
                val current = runCatching {
                    (MimirApp.instance.settings.settings.first())
                }.getOrNull()
                val silentAvailable = hasPrivilegedShell(ctx)
                put("auto_update", current?.autoUpdate ?: false)
                put("silent_install", silentAvailable && (current?.silentInstall ?: false))
                put(
                    "update_settings_note",
                    "auto_update 表示检查到新版本后自动下载并安装；silent_install 为 true 时安装不弹系统安装器",
                )
                // 升级契约：谁发起、谁核对、哪些兜底由 App 侧保证。调用方不必猜。
                putJsonObject("upgrade_contract") {
                    put("controlled_by", "MCP 调用方；App 不会在无批准的情况下安装")
                    putJsonArray("flow") {
                        add(JsonPrimitive("check → 得知是否有新版（不下载）"))
                        add(JsonPrimitive("download → 下载并返回 sha256/signer_sha256/artifact_digest，不签发令牌"))
                        add(JsonPrimitive("核对 → 调用方用独立通道自行计算哈希比对"))
                        add(JsonPrimitive("install → 审批卡片绑定同一份 artifact_digest，文件被换即 update_artifact_changed"))
                    }
                    put("app_fallbacks", "静默安装默认关闭；关闭时 install 走系统安装器由用户确认；" +
                        "签名与已装版本不一致拒绝；缓存版本不高于已装版本返回 already_latest；" +
                        "auto_update 仅自动下载，是否自动安装单独由 silent_install 决定")
                }
                if (cached == null) {
                    put("cached_apk", JsonNull)
                } else {
                    putJsonObject("cached_apk") {
                        put("path", cached.absolutePath)
                        put("size_bytes", cached.length())
                        val code = cachedVersionCode(cached)
                        if (code == null) put("version_code", JsonNull) else put("version_code", code)
                    }
                }
            }.toString(),
        )
    }

    // ----------------------------------------------------------------- check

    /** 联网检查最新 Release；失败只暴露可枚举原因，不含 host/IP/异常类名。 */
    private suspend fun check(ctx: ToolContext): ToolResult {
        val info = try {
            withContext(Dispatchers.IO) { UpdateChecker.check(BuildConfig.VERSION_CODE) }
        } catch (e: UpdateCheckException) {
            return updateCheckFailed(e.failure, e.message)
        } catch (t: Throwable) {
            return updateCheckFailed(UpdateFailure.UNKNOWN, null)
        }

        // 请求成功（无论有没有新版本）都刷新进程内缓存时间
        lastCheckedAt = System.currentTimeMillis()
        lastInfo = info

        val cached = findCachedApk(ctx)
        return ToolResult.ok(
            buildJsonObject {
                put("checked", true)
                put("current_version", BuildConfig.VERSION_NAME)
                put("version_code", BuildConfig.VERSION_CODE)
                if (info == null) {
                    put("latest_tag", JsonNull)
                    put("latest_version", JsonNull)
                    put("latest_version_code", JsonNull)
                    put("update_available", false)
                    put("summary", "已是最新版本")
                } else {
                    put("latest_tag", info.tag)
                    put("latest_version", info.versionName)
                    put("latest_version_code", info.versionCode)
                    put("update_available", true)
                    put("apk_url", info.apkUrl)
                    put("apk_size_bytes", info.apkSizeBytes)
                    put("published_at", info.publishedAt)
                    put("summary", "发现新版本 ${info.versionName}")
                }
                val checkedAt = lastCheckedAt
                if (checkedAt == null) put("last_checked_at", JsonNull) else put("last_checked_at", checkedAt)
                if (cached == null) put("cached_apk", JsonNull) else put("cached_apk", cached.absolutePath)
            }.toString(),
        )
    }

    /** 检查失败的结构化返回：failure 是稳定枚举名，文案是可操作建议。 */
    private fun updateCheckFailed(failure: UpdateFailure, detail: String?): ToolResult {
        val message = when (failure) {
            UpdateFailure.RESERVED_ADDRESS -> "更新服务器被解析到保留地址，本机无法连通；请改用可用网络或代理"
            UpdateFailure.NETWORK -> "无法连接更新服务器，请检查网络或代理设置后重试"
            UpdateFailure.HTTP -> "更新服务器返回异常状态（可能被限流），请稍后重试或用浏览器手动下载"
            UpdateFailure.PARSE -> "更新服务器返回的数据无法解析，请稍后重试或用浏览器手动下载"
            UpdateFailure.NO_APK -> "最新版本没有可安装的安装包，请稍后重试或用浏览器手动下载"
            UpdateFailure.DOWNLOAD -> "下载安装包失败，请检查网络后重试"
            UpdateFailure.UNKNOWN -> "检查更新失败，请稍后重试或用浏览器手动下载"
        }
        return ToolResult.error(
            buildJsonObject {
                put("code", "update_check_failed")
                put("failure", failure.name.lowercase())
                put("error", message)
                if (!detail.isNullOrBlank()) put("detail", detail)
            }.toString(),
        )
    }

    // -------------------------------------------------------------- download

    /**
     * 只下载、不安装、**不签发批准令牌**：把「装不装」的决策留给调用方。
     *
     * 返回 sha256 / signer_sha256 / signer_matches_installed / artifact_digest，
     * 调用方核对无误后再走 install；install 的令牌绑定同一份 artifact_digest，
     * 文件在审批后被替换会得到 update_artifact_changed。
     */
    private suspend fun download(ctx: ToolContext): ToolResult {
        val info = try {
            withContext(Dispatchers.IO) { UpdateChecker.check(BuildConfig.VERSION_CODE) }
        } catch (e: UpdateCheckException) {
            return updateCheckFailed(e.failure, e.message)
        } catch (t: Throwable) {
            return updateCheckFailed(UpdateFailure.UNKNOWN, null)
        }
        lastCheckedAt = System.currentTimeMillis()
        lastInfo = info
        if (info == null) {
            return ToolResult.ok(
                buildJsonObject {
                    put("code", "no_update")
                    put("downloaded", false)
                    put("current_version", BuildConfig.VERSION_NAME)
                    put("version_code", BuildConfig.VERSION_CODE)
                    put("summary", "已是最新版本，无需下载")
                }.toString(),
            )
        }
        val file = try {
            UpdateInstaller.download(info) { }
        } catch (t: Throwable) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "update_download_failed")
                    put("failure", UpdateFailure.DOWNLOAD.name.lowercase())
                    put("error", "下载安装包失败，请检查网络或代理后重试")
                }.toString(),
            )
        }
        val artifact = UpdateArtifact.infoFor(ctx.appContext, file)
        val digest = UpdateArtifact.digest(artifact)
        return ToolResult.ok(
            buildJsonObject {
                put("code", "downloaded")
                put("downloaded", true)
                put("installed", false)
                put("path", file.absolutePath)
                put("bytes", artifact.sizeBytes)
                put("version_name", info.versionName)
                put("version_code", artifact.versionCode.takeIf { it > 0 } ?: info.versionCode)
                put("sha256", artifact.sha256)
                put("signer_sha256", artifact.signerSha256)
                put("signer_matches_installed", artifact.signerMatchesInstalled)
                put("artifact_digest", digest)
                put("next_step", "核对 sha256 与 signer_sha256 后调用 op=install；令牌与 artifact_digest 绑定")
            }.toString(),
        )
    }

    // --------------------------------------------------------------- install

    /** 安装已下载的更新包：优先特权通道静默安装，后端不可用时回落到系统安装器。 */
    private suspend fun install(ctx: ToolContext): ToolResult {
        val apk = findCachedApk(ctx)
            ?: return ToolResult.error(
                buildJsonObject {
                    put("code", "update_not_ready")
                    put("error", "没有已下载的更新包，请先在界面完成下载，或先执行 op=check 再下载")
                    put("hint", "先执行 op=download 下载并核对 sha256/签名指纹，再调用 op=install")
                }.toString(),
            )

        val artifact = UpdateArtifact.infoFor(ctx.appContext, apk)
        // 同版本重装没有意义，却会得到一张「完整可信」的安装卡片：先拦掉
        if (artifact.versionCode in 1..BuildConfig.VERSION_CODE.toLong()) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "already_latest")
                    put("path", apk.absolutePath)
                    put("cached_version_code", artifact.versionCode)
                    put("installed_version_code", BuildConfig.VERSION_CODE)
                    put("error", "缓存里的安装包不高于当前已安装版本，重装没有意义")
                    put("hint", "先执行 op=check 确认有新版，再执行 op=download 下载")
                }.toString(),
            )
        }
        // 验签前置：签名与当前安装版本不一致的包一律拒绝，系统安装器路径同样适用
        if (!artifact.signerMatchesInstalled) {
            return ToolResult.error(
                buildJsonObject {
                    put("code", "update_signature_mismatch")
                    put("path", apk.absolutePath)
                    put("signer_sha256", artifact.signerSha256)
                    put("error", "安装包签名与本机当前版本不一致，已拒绝安装")
                    put("hint", "请确认下载源是官方 Release；签名不一致的包不会被执行动作为安装")
                }.toString(),
            )
        }

        // 优先用特权通道静默安装（pm install -r -d）；后端不可用/未授权时回落到系统安装器。
        // silentInstall 内部已做「安装包不存在、复制失败、pm install 失败」的细分，
        // 这里只把 InstallOutcome 映射成三个稳定 code。
        val outcome = runCatching { UpdateInstaller.silentInstall(ctx.appContext, apk) }.getOrNull()
        when (outcome) {
            is InstallOutcome.InstalledSilently -> return ToolResult.ok(
                buildJsonObject {
                    put("code", "installed_silent")
                    put("installed", true)
                    put("path", apk.absolutePath)
                    put("size_bytes", apk.length())
                    put("silent_install", true)
                    put("note", "已通过特权通道静默安装；应用可能会被系统重启")
                }.toString(),
            )

            is InstallOutcome.Failed -> return ToolResult.error(
                buildJsonObject {
                    put("code", "install_failed")
                    put("path", apk.absolutePath)
                    put("error", "静默安装失败：${outcome.reason}")
                    put("hint", "可稍后重试，或在界面里用系统安装器手动安装")
                }.toString(),
            )

            // NeedsUser 或 silentInstall 调用异常：回落到系统安装器
            else -> Unit
        }

        val launched = runCatching { UpdateInstaller.install(ctx.appContext, apk) }.getOrDefault(false)
        return if (launched) {
            ToolResult.ok(
                buildJsonObject {
                    put("code", "install_needs_user")
                    put("installed", false)
                    put("path", apk.absolutePath)
                    put("size_bytes", apk.length())
                    put("silent_install", false)
                    put(
                        "note",
                        "没有可用的特权后端（或静默安装被拒绝），已拉起系统安装器；" +
                            "安装动作需要在设备上确认，并确保已授予「安装未知来源应用」权限",
                    )
                }.toString(),
            )
        } else {
            ToolResult.error(
                buildJsonObject {
                    put("code", "install_failed")
                    put("path", apk.absolutePath)
                    put("error", "无法拉起安装器：请确认已授予「安装未知来源应用」权限，且安装包完整")
                }.toString(),
            )
        }
    }

    /** 当前后端是否支持特权 shell（静默安装的前提）。 */
    private fun hasPrivilegedShell(ctx: ToolContext): Boolean = runCatching {
        val backend = BackendManager.get(ctx.appContext).current.value
        backend != null && backend.level != Level.RESTRICTED && Cap.SHELL in backend.capabilities()
    }.getOrDefault(false)

    // ----------------------------------------------------------------- 缓存

    /** 找 `cacheDir/update/` 下最新的 APK；不把 `.part` 当成品。 */
    private fun findCachedApk(ctx: ToolContext): File? {
        val dir = File(ctx.appContext.cacheDir, UPDATE_DIR)
        if (!dir.isDirectory) return null
        return dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".apk") && it.length() > 0L }
            ?.maxByOrNull { it.lastModified() }
    }

    /** 从 `mimir-<versionCode>.apk` 里解析版本号；解析不到返回 null。 */
    private fun cachedVersionCode(file: File): Int? =
        Regex("""(\d+)\.apk""").find(file.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
}
