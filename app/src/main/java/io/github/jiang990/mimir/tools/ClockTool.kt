package io.github.jiang990.mimir.tools

import android.os.SystemClock
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * `clock`（core / safe）——设备时钟基线，无参数、只读、无需批准。
 *
 * 跨机时间参数（`logcat since_ms`、日志时间戳对齐、崩溃时刻换算）都需要「设备现在几点」。
 * 注意边界：本服务没有任何主机时间来源，无法知道主机与设备之间的偏移，所以这里**不提供**
 * `host_offset`，只给设备时钟与提示，调用方自己拿本值与自己的时间做差。
 */
object ClockTool : MimirTool {

    override val name: String = "clock"
    override val description: String =
        "返回设备时区、当前 epoch 毫秒、UTC 可读时间、时区偏移与开机时长；跨机时间对齐时以本值为基线"
    override val shortDescription: String = "读取设备时区与当前时间，用于跨机对齐"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = emptySet()

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("required", buildJsonArray {})
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val nowMs = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val zoned = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val utcText = zoned
            .withZoneSameInstant(ZoneOffset.UTC)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val elapsedMs = SystemClock.elapsedRealtime()

        return ToolResult.ok(
            buildJsonObject {
                put("timezone", zone.id)
                put("epoch_ms", nowMs)
                put("utc", utcText)
                put("zone_offset_minutes", zoned.offset.totalSeconds / 60)
                put("elapsed_realtime_ms", elapsedMs)
                put("uptime_s", elapsedMs / 1000L)
                put(
                    "hint",
                    "本服务只能提供设备时钟，没有主机时间来源，因此不提供 host_offset；" +
                        "调用方用 epoch_ms 与自己的时间做差即可得到设备与本机的偏移",
                )
            }.toString(),
        )
    }
}
