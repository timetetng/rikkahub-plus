package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.time.LocalDate

/**
 * 把 Logging 里的 HTTP 请求日志逐条追加到文件，方便进程外排查（UI 里的日志只在内存里）。
 *
 * - files/logs/http/http-YYYY-MM-DD.jsonl：一行一条 RequestLog JSON，只留最近 3 天
 */
object RequestLogFile {
    private const val TAG = "RequestLogFile"
    private const val KEEP_DAYS = 3L

    @Volatile
    private var dir: File? = null

    fun init(context: Context) {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val d = File(base, "logs/http")
        runCatching { d.mkdirs() }
        dir = d
        Logging.setSink { entry ->
            val root = dir ?: return@setSink
            if (entry !is LogEntry.RequestLog) return@setSink
            val today = LocalDate.now()
            val file = File(root, "http-${today}.jsonl")
            val line = JsonInstant.encodeToString(LogEntry.RequestLog.serializer(), entry)
            file.appendText(line + "\n")
            prune(root, today)
        }
        Log.i(TAG, "http logs dir=$d")
    }

    @Volatile
    private var lastPruneDay: LocalDate? = null

    private fun prune(root: File, today: LocalDate) {
        if (lastPruneDay == today) return
        lastPruneDay = today
        val cutoff = today.minusDays(KEEP_DAYS)
        root.listFiles()?.forEach { f ->
            val date = f.name.removePrefix("http-").removeSuffix(".jsonl")
            val d = runCatching { LocalDate.parse(date) }.getOrNull()
            if (d != null && d.isBefore(cutoff)) runCatching { f.delete() }
        }
    }
}
