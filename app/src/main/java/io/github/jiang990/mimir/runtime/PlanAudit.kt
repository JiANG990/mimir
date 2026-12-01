package io.github.jiang990.mimir.runtime

import android.content.Context
import io.github.jiang990.mimir.log.LogBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * `plan` 计划授权的落盘审计（JSONL 追加写）。
 *
 * 背景：`LogBus` 只是内存环形 200 条、重启即清空，`RunHistory` 只记进程死亡。
 * submit / apply 这类「整份清单一次批准」的决定需要事后可查，所以单独落一份文件。
 *
 * 约束：
 * 1. 文件上限 [MAX_BYTES]，越界后只保留最后 [KEEP_LINES] 行——审计不是取证归档，
 *    不允许无限增长；
 * 2. 写失败一律吞掉（审计失败绝不能让工具调用失败），只留一条 [LogBus] WARN；
 * 3. 只写结构化 JSON，不写 confirm 令牌原文；参数摘要统一由
 *    `ApprovalBinding.sanitized` 生成（已脱敏、已截断）。
 */
object PlanAudit {

    const val FILE_NAME: String = "plan_audit.jsonl"

    private const val MAX_BYTES = 256 * 1024L
    private const val KEEP_LINES = 200

    /** `tail` 的硬上限：查询入口不允许把大文件拖进内存/响应。 */
    const val MAX_TAIL_LINES = 500

    /** 追加写与裁剪共用一把锁：避免两个协程同时重写临时文件。 */
    private val writeLock = Mutex()

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /**
     * 追加一条审计事件。永不抛出：写入/裁剪失败只写一条 WARN。
     */
    suspend fun record(context: Context, event: JsonObject) {
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                runCatching {
                    val target = file(context)
                    target.appendText(event.toString() + "\n")
                    trimIfNeeded(target)
                }.onFailure { t ->
                    LogBus.warn("plan 审计写入失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    /**
     * 返回最后 [limit] 行（默认 100，上限 [MAX_TAIL_LINES]）。
     *
     * 从文件尾部往前读窗口，而不是整文件读入；文件本身已被 [MAX_BYTES] 限住。
     * 读失败返回空列表（只读入口，宁可空也不要抛给 MCP 层）。
     */
    suspend fun tail(context: Context, limit: Int = 100): List<String> = withContext(Dispatchers.IO) {
        writeLock.withLock {
            runCatching {
                val n = limit.coerceIn(1, MAX_TAIL_LINES)
                readTailLines(file(context), n)
            }.getOrElse { t ->
                LogBus.warn("plan 审计读取失败：${t.message ?: t.javaClass.simpleName}")
                emptyList()
            }
        }
    }

    /**
     * 从尾部按窗口读取最多 [limit] 行。窗口不足时成倍扩大，直到凑够行数或读到文件头。
     * 起点不在文件开头时丢掉第一行（可能是被窗口切断的半行）。
     */
    private fun readTailLines(target: File, limit: Int): List<String> {
        val length = target.length()
        if (length <= 0L) return emptyList()
        var window = minOf(length, 64L * 1024)
        while (true) {
            val start = (length - window).coerceAtLeast(0L)
            val bytes = ByteArray((length - start).toInt())
            RandomAccessFile(target, "r").use { raf ->
                raf.seek(start)
                raf.readFully(bytes)
            }
            var text = String(bytes, Charsets.UTF_8)
            if (start > 0L) {
                val newline = text.indexOf('\n')
                text = if (newline >= 0) text.substring(newline + 1) else ""
            }
            val lines = text.split('\n').filter { it.isNotBlank() }
            if (lines.size >= limit || start == 0L) {
                return if (lines.size <= limit) lines else lines.takeLast(limit)
            }
            window = minOf(length, window * 4)
        }
    }

    /** 超过 [MAX_BYTES] 时重写为「最后 [KEEP_LINES] 行」，用临时文件 + rename 替换。 */
    private fun trimIfNeeded(target: File) {
        if (target.length() <= MAX_BYTES) return
        val kept = readTailLines(target, KEEP_LINES)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
        runCatching {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.onFailure {
            tmp.delete()
            throw it
        }
    }
}
