package io.github.jiang990.mimir.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.jiang990.mimir.mcp.intOrNull
import io.github.jiang990.mimir.mcp.stringOrNull
import io.github.jiang990.mimir.privilege.Cap
import io.github.jiang990.mimir.shell.ShellRunner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.FileOutputStream

/**
 * `screen`（core / sensitive）——截图（design.md §6.6）。
 *
 * 走特权后端的 `screencap -p`，文件落在应用私有 `cacheDir`（绝对路径，Root
 * 身份可写；同时尽力把目录放开给 shell 身份，避免 Shizuku 档写不进去）。
 * 只返回文件路径与尺寸，不回 base64。
 *
 * `scale` 小于 1 时在 App 进程内用 [Bitmap] 缩放后覆盖原文件；缩放失败则退回
 * 原始整图，不做假报。返回的 `scaled` 字段如实反映是否真的缩放过。
 */
object ScreenTool : MimirTool {

    override val name: String = "screen"
    override val description: String = "截取当前屏幕，返回 PNG 文件路径与宽高（不返回 base64）"
    override val shortDescription: String = "截取当前屏幕并返回 PNG 路径与宽高"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SENSITIVE
    override val requiredCaps: Set<Cap> = setOf(Cap.SCREEN)

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("op") {
                put("type", "string")
                put("description", "操作类型，目前仅 capture")
                put("enum", buildJsonArray { add(JsonPrimitive("capture")) })
            }
            putJsonObject("scale") {
                put("type", "number")
                put("description", "缩放比例，0.1–1.0，默认 1.0（原尺寸）；需要省流量时显式传小值")
                put("minimum", 0.1)
                put("maximum", 1.0)
                put("default", 1.0)
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("description", "截图命令超时毫秒，默认 15000，上限 30000")
                put("minimum", 100)
                put("maximum", ShellRunner.MAX_TIMEOUT_MS)
                put("default", ShellRunner.DEFAULT_TIMEOUT_MS)
            }
        }
        put("required", buildJsonArray { add(JsonPrimitive("op")) })
    }

    /**
     * 参数校验：必须在签发批准令牌之前把 scale 值域拦下。
     *
     * 以前只在 `call()` 里 `coerceIn(0.1, 1.0)`：`scale=0` / `99` / `-1` 都会被静默夹到边界
     * 然后正常截图，调用方拿到一张并非自己要求尺寸的图却毫无察觉。schema 早就声明了
     * `minimum:0.1`、`maximum:1.0`，声明与实现对不上，这里把声明变成可执行检查。
     * 不传 scale 仍是 1.0 原图，合法路径行为不变。
     */
    override fun validate(args: JsonObject): String? {
        rejectUnknownArguments(args)?.let { return it }
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return "缺少参数 op（目前仅支持 capture）"
        if (op != "capture") return "未知 op：$op（目前仅支持 capture）"

        if (!args.containsKey("scale")) return null
        val raw = (args["scale"] as? JsonPrimitive)?.contentOrNull
        val scale = raw?.toDoubleOrNull()
        if (scale == null) {
            return "invalid_arguments: scale 需为数字，且在 ${MIN_SCALE}..${MAX_SCALE} 之间（当前 ${raw ?: "null"}）"
        }
        if (scale !in MIN_SCALE..MAX_SCALE) {
            return "invalid_arguments: scale 需在 ${MIN_SCALE}..${MAX_SCALE} 之间（当前 $raw）"
        }
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val op = args.stringOrNull("op")?.trim()?.lowercase()
            ?: return ToolResult.error("缺少参数 op")
        if (op != "capture") return ToolResult.error("未知 op：$op（目前仅支持 capture）")

        // 默认 1.0：不传 scale 就是原图。以前默认 0.5 却把字段叫 scaled，
        // 调用方会把「默认行为」误读成「自己要求缩放过」。
        val rawScale = (args["scale"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        // validate() 已拦住越界值；这里的 coerceIn 只是纵深防御（例如直接调用 call() 的场景）。
        val scale = (rawScale ?: 1.0).coerceIn(MIN_SCALE, MAX_SCALE)
        val timeoutMs = (args.intOrNull("timeout_ms") ?: ShellRunner.DEFAULT_TIMEOUT_MS)
            .coerceIn(100, ShellRunner.MAX_TIMEOUT_MS)

        return capture(ctx, scale, timeoutMs, requested = rawScale != null)
    }

    private suspend fun capture(
        ctx: ToolContext,
        scale: Double,
        timeoutMs: Int,
        requested: Boolean = true,
    ): ToolResult {
        val cacheDir = ctx.appContext.cacheDir
        // 尽力放开 cacheDir 权限：screencap 可能以 shell（uid 2000）身份运行。
        cacheDir.setReadable(true, false)
        cacheDir.setWritable(true, false)
        cacheDir.setExecutable(true, false)

        val raw = File(cacheDir, "screen-${System.currentTimeMillis()}.png")
        val command = "screencap -p ${quote(raw.absolutePath)}"
        val result = ctx.shell.run(command, timeoutMs)
        if (result.timedOut) {
            raw.delete()
            return ToolResult.error("截图超时（${timeoutMs}ms）")
        }
        if (result.exitCode != 0) {
            raw.delete()
            return ToolResult.error(
                "截图失败：${result.stderr.ifBlank { "exit=${result.exitCode}" }}",
            )
        }
        if (!raw.exists() || raw.length() <= 0L) {
            raw.delete()
            return ToolResult.error("截图失败：未生成文件 ${raw.absolutePath}")
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(raw.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            raw.delete()
            return ToolResult.error("截图失败：无法解析 PNG（${raw.absolutePath}）")
        }

        var width = bounds.outWidth
        var height = bounds.outHeight
        var finalFile = raw
        var scaled = false

        if (scale < 0.999) {
            val targetWidth = (width * scale).toInt().coerceAtLeast(1)
            val targetHeight = (height * scale).toInt().coerceAtLeast(1)
            val scaledFile = File(cacheDir, "screen-scaled-${System.currentTimeMillis()}.png")
            val bitmap = BitmapFactory.decodeFile(raw.absolutePath)
            if (bitmap != null) {
                try {
                    val resized = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
                    val scaledWidth = resized.width
                    val scaledHeight = resized.height
                    FileOutputStream(scaledFile).use { out ->
                        resized.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    if (resized !== bitmap) resized.recycle()
                    if (scaledFile.length() > 0L) {
                        width = scaledWidth
                        height = scaledHeight
                        finalFile = scaledFile
                        scaled = true
                        raw.delete()
                    } else {
                        scaledFile.delete()
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }

        val text = buildJsonObject {
            put("op", "capture")
            put("path", finalFile.absolutePath)
            put("width", width)
            put("height", height)
            put("bytes", finalFile.length())
            put("scale", scale)
            put("scaled", scaled)
            // 区分「调用方要求缩放」和「服务端默认缩放」：不传 scale 时默认原图，
            // scale_requested 说明这个比例是调用方给的还是默认值。
            put("scale_requested", requested)
            put("scale_origin", if (requested) "argument" else "default")
            put("command", command)
        }.toString()
        return ToolResult.ok(text)
    }

    private fun quote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    /** 与 schema 的 minimum / maximum 保持一致。 */
    private const val MIN_SCALE = 0.1
    private const val MAX_SCALE = 1.0
}
