package me.rerere.rikkahub.utils

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 落盘日志：把生成链路日志按会话分文件写到 app 私有目录，复现后直接翻文件。
 *
 * - files/logs/conv/<会话短 id>.log  该会话的生成链路（step 起点、护栏、取消、异常）
 * - files/logs/app-YYYY-MM-DD.log     全局事件（附会话短 id）
 *
 * 只保留最近 [KEEP_DAYS] 天，写入时顺便清理过期文件。
 */
object RhLog {
    private const val TAG = "RhLog"
    private const val KEEP_DAYS = 3L
    private val TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")

    @Volatile private var root: File? = null
    @Volatile private var lastPruneDay: LocalDate? = null
    private val lock = Any()

    fun init(context: Context) {
        // 优先外部私有目录 Android/data/<pkg>/files/logs，排查时可直接用文件工具读
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "logs")
        runCatching { dir.mkdirs() }
        root = dir
    }

    fun i(category: String, conversationId: Any?, message: String) = write("I", category, conversationId, message)
    fun w(category: String, conversationId: Any?, message: String) = write("W", category, conversationId, message)
    fun e(category: String, conversationId: Any?, message: String) = write("E", category, conversationId, message)

    private fun write(level: String, category: String, conversationId: Any?, message: String) {
        val dir = root ?: return
        val now = LocalDateTime.now()
        val cid = conversationId?.toString()?.take(8)
        val line = "${now.format(TIME)} $level/$category${if (cid != null) "[$cid]" else ""}: $message"
        synchronized(lock) {
            runCatching {
                if (cid != null) {
                    val convDir = File(dir, "conv").apply { mkdirs() }
                    File(convDir, "$cid.log").appendText(line + "\n")
                }
                File(dir, "app-${now.toLocalDate()}.log").appendText(line + "\n")
                prune(dir, now.toLocalDate())
            }.onFailure { Log.w(TAG, "write log failed", it) }
        }
    }

    private fun prune(dir: File, today: LocalDate) {
        if (lastPruneDay == today) return
        lastPruneDay = today
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24 * 3600 * 1000L
        fun sweep(d: File) {
            d.listFiles()?.forEach { f ->
                if (f.isDirectory) sweep(f) else if (f.lastModified() < cutoff) f.delete()
            }
        }
        sweep(dir)
    }

    /** 日志目录（排查用）。 */
    fun logDir(): File? = root
}
