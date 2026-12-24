package me.rerere.rikkahub.plugin

import android.content.Context
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import me.rerere.rikkahub.plugin.api.PluginFileInfo
import me.rerere.rikkahub.plugin.api.PluginFileRead
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

internal const val MAX_PLUGIN_FILE_SAVE_BYTES = 32L * 1024 * 1024
internal const val MAX_PLUGIN_FILE_BYTES = 512L * 1024 * 1024
internal const val MAX_PLUGIN_FILES_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
internal const val MAX_PLUGIN_FILES_COUNT = 1000
internal const val MAX_PLUGIN_FILE_WRITERS = 8

internal data class PluginSavedFileMeta(
    val id: String,
    val url: String,
    val fileName: String,
    val mime: String,
    val size: Long,
)

internal data class PluginFileWriterInfo(
    val id: String,
    val fileName: String,
    val mime: String,
)

/**
 * 插件生成文件的落盘目录：`filesDir/plugin-files/<pluginId>/`。
 * 只允许在插件自己的目录内新建/追加文件，不接受任意路径；生成的文件独立于插件卸载，
 * 已发到聊天的 document part 不会因插件被删而失效。
 */
internal class PluginFileService(
    private val context: Context,
    pluginId: String,
) : AutoCloseable {
    private data class WriterState(
        val id: String,
        val fileName: String,
        val mime: String,
        val file: File,
        val out: FileOutputStream,
        var size: Long = 0,
    )

    private val rootDir = File(File(context.filesDir, "plugin-files"), pluginId)
    private val lock = Any()
    private val writers = LinkedHashMap<String, WriterState>()

    fun save(name: String, mime: String?, text: String?, base64: String?): PluginSavedFileMeta {
        return synchronized(lock) {
            if (text != null && base64 != null) {
                throw IllegalArgumentException("text and base64 are mutually exclusive")
            }
            if (text == null && base64 == null) {
                throw IllegalArgumentException("text or base64 is required")
            }
            val safeName = sanitizeFileName(name)
            val resolvedMime = resolveMime(mime, safeName)
            val bytes = if (text != null) {
                text.toByteArray(Charsets.UTF_8)
            } else {
                val raw = base64!!
                val estimated = raw.length.toLong() * 3 / 4
                if (estimated > MAX_PLUGIN_FILE_SAVE_BYTES) {
                    throw IllegalArgumentException(
                        "file too large (save limit ${MAX_PLUGIN_FILE_SAVE_BYTES / 1024 / 1024}MB)"
                    )
                }
                try {
                    Base64.decode(raw, Base64.DEFAULT)
                } catch (t: Throwable) {
                    throw IllegalArgumentException("invalid base64")
                }
            }
            if (bytes.size > MAX_PLUGIN_FILE_SAVE_BYTES) {
                throw IllegalArgumentException(
                    "file too large (save limit ${MAX_PLUGIN_FILE_SAVE_BYTES / 1024 / 1024}MB)"
                )
            }
            ensureRoot()
            checkQuotaFor(bytes.size.toLong())
            val id = newId()
            val file = targetFile(id, safeName)
            try {
                FileOutputStream(file).use { it.write(bytes) }
            } catch (t: Throwable) {
                runCatching { file.delete() }
                throw IOException("write file failed: ${t.message ?: "io error"}")
            }
            recentMeta(id, file, safeName, resolvedMime, bytes.size.toLong())
        }
    }

    fun begin(name: String, mime: String?): PluginFileWriterInfo {
        return synchronized(lock) {
            if (writers.size >= MAX_PLUGIN_FILE_WRITERS) {
                throw IllegalStateException("too many open file writers (limit $MAX_PLUGIN_FILE_WRITERS)")
            }
            val safeName = sanitizeFileName(name)
            val resolvedMime = resolveMime(mime, safeName)
            ensureRoot()
            checkQuotaFor(0)
            val id = newId()
            val file = targetFile(id, safeName)
            val out = try {
                FileOutputStream(file)
            } catch (t: Throwable) {
                runCatching { file.delete() }
                throw IOException("open file failed: ${t.message ?: "io error"}")
            }
            writers[id] = WriterState(id, safeName, resolvedMime, file, out)
            PluginFileWriterInfo(id, safeName, resolvedMime)
        }
    }

    fun appendBase64(id: String, base64: String): Long {
        return synchronized(lock) {
            val w = requireWriter(id)
            val remaining = MAX_PLUGIN_FILE_BYTES - w.size
            val estimated = base64.length.toLong() * 3 / 4
            if (estimated > remaining + 2) {
                failWriter(id, "file too large (limit ${MAX_PLUGIN_FILE_BYTES / 1024 / 1024}MB)")
            }
            val bytes = try {
                Base64.decode(base64, Base64.DEFAULT)
            } catch (t: Throwable) {
                failWriter(id, "invalid base64")
            }
            appendBytes(w, bytes)
            w.size
        }
    }

    fun appendBytes(id: String, bytes: ByteArray): Long {
        return synchronized(lock) {
            val w = requireWriter(id)
            appendBytes(w, bytes)
            w.size
        }
    }

    fun appendText(id: String, text: String): Long {
        return synchronized(lock) {
            val w = requireWriter(id)
            appendBytes(w, text.toByteArray(Charsets.UTF_8))
            w.size
        }
    }

    fun finish(id: String): PluginSavedFileMeta {
        return synchronized(lock) {
            val w = requireWriter(id)
            writers.remove(id)
            try {
                w.out.flush()
            } catch (_: Throwable) {
            }
            runCatching { w.out.close() }
            val size = w.file.length()
            if (totalUsage() > MAX_PLUGIN_FILES_TOTAL_BYTES) {
                runCatching { w.file.delete() }
                throw IllegalStateException(
                    "plugin files quota exceeded (limit ${MAX_PLUGIN_FILES_TOTAL_BYTES / 1024 / 1024 / 1024}GB)"
                )
            }
            if (!w.file.isFile) throw IOException("file missing after write")
            recentMeta(w.id, w.file, w.fileName, w.mime, size)
        }
    }

    fun list(): List<PluginSavedFileMeta> {
        return synchronized(lock) {
            val files = rootDir.listFiles() ?: return emptyList()
            files.asSequence()
                .filter { it.isFile }
                .mapNotNull { file ->
                    val meta = metaFromFile(file) ?: return@mapNotNull null
                    runCatching {
                        PluginSavedFileMeta(
                            id = meta.first,
                            url = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).toString(),
                            fileName = meta.second,
                            mime = resolveMime(null, meta.second),
                            size = file.length(),
                        )
                    }.getOrNull()
                }
                .sortedBy { it.fileName.lowercase() }
                .toList()
        }
    }

    fun read(id: String, maxBytes: Long = 12L * 1024 * 1024): PluginFileRead {
        val safeId = id.trim()
        if (!Regex("^f[0-9a-f]{12}$").matches(safeId)) {
            throw IllegalArgumentException("invalid file id")
        }
        return synchronized(lock) {
            val file = rootDir.listFiles()?.firstOrNull { it.isFile && it.name.startsWith("$safeId-") }
                ?: throw IllegalArgumentException("file not found: $safeId")
            if (file.length() > maxBytes) {
                throw IllegalArgumentException("file too large to read (limit ${maxBytes / 1024 / 1024}MB)")
            }
            val meta = metaFromFile(file) ?: throw IllegalArgumentException("invalid plugin file: ${file.name}")
            val bytes = file.readBytes()
            val info = PluginFileInfo(
                id = meta.first,
                url = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).toString(),
                fileName = meta.second,
                mime = resolveMime(null, meta.second),
                size = bytes.size.toLong(),
            )
            PluginFileRead(info, Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
    }

    private fun metaFromFile(file: File): Pair<String, String>? {
        val dash = file.name.indexOf('-')
        if (dash <= 0 || dash + 1 >= file.name.length) return null
        val id = file.name.substring(0, dash)
        if (!Regex("^f[0-9a-f]{12}$").matches(id)) return null
        return id to file.name.substring(dash + 1)
    }

    fun cancel(id: String): Boolean {
        return synchronized(lock) {
            val w = writers.remove(id)
            if (w == null) {
                false
            } else {
                runCatching { w.out.close() }
                runCatching { w.file.delete() }
                true
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            val ids = writers.keys.toList()
            for (id in ids) {
                val w = writers.remove(id) ?: continue
                runCatching { w.out.close() }
                runCatching { w.file.delete() }
            }
        }
    }

    private fun appendBytes(w: WriterState, bytes: ByteArray) {
        val next = w.size + bytes.size
        if (next > MAX_PLUGIN_FILE_BYTES) {
            failWriter(w.id, "file too large (limit ${MAX_PLUGIN_FILE_BYTES / 1024 / 1024}MB)")
        }
        try {
            w.out.write(bytes)
            w.size = next
        } catch (t: Throwable) {
            failWriter(w.id, "write file failed: ${t.message ?: "io error"}")
        }
    }

    private fun requireWriter(id: String): WriterState =
        writers[id] ?: throw IllegalStateException("file writer not found or already closed")

    private fun failWriter(id: String, message: String): Nothing {
        val w = writers.remove(id)
        if (w != null) {
            runCatching { w.out.close() }
            runCatching { w.file.delete() }
        }
        throw IllegalStateException(message)
    }

    private fun ensureRoot() {
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw IOException("cannot create plugin files directory")
        }
        if (!rootDir.isDirectory) throw IOException("plugin files path is not a directory")
    }

    private fun targetFile(id: String, fileName: String): File {
        val file = File(rootDir, "$id-$fileName")
        val rootPath = rootDir.canonicalFile.path + File.separator
        if (!file.canonicalFile.path.startsWith(rootPath)) {
            throw IllegalArgumentException("invalid file path")
        }
        return file
    }

    private fun newId(): String {
        repeat(8) {
            val id = "f" + UUID.randomUUID().toString().replace("-", "").take(12)
            if (writers[id] == null && !targetExists(id)) return id
        }
        throw IOException("cannot allocate file id")
    }

    private fun targetExists(id: String): Boolean {
        val files = rootDir.listFiles() ?: return false
        return files.any { it.name.startsWith("$id-") }
    }

    private fun totalUsage(): Long {
        val files = rootDir.listFiles() ?: return 0
        var total = 0L
        for (f in files) {
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun checkQuotaFor(additionalBytes: Long) {
        val files = rootDir.listFiles() ?: emptyArray()
        if (files.count { it.isFile } >= MAX_PLUGIN_FILES_COUNT) {
            throw IllegalStateException("too many files (limit $MAX_PLUGIN_FILES_COUNT)")
        }
        var total = 0L
        for (f in files) if (f.isFile) total += f.length()
        if (total + additionalBytes > MAX_PLUGIN_FILES_TOTAL_BYTES) {
            throw IllegalStateException(
                "plugin files quota exceeded (limit ${MAX_PLUGIN_FILES_TOTAL_BYTES / 1024 / 1024 / 1024}GB)"
            )
        }
    }

    private fun recentMeta(
        id: String,
        file: File,
        fileName: String,
        mime: String,
        size: Long,
    ): PluginSavedFileMeta {
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse { t ->
            runCatching { file.delete() }
            throw IOException("cannot expose file: ${t.message ?: "file provider failed"}")
        }
        return PluginSavedFileMeta(
            id = id,
            url = uri.toString(),
            fileName = fileName,
            mime = mime,
            size = size,
        )
    }

    private fun sanitizeFileName(raw: String): String {
        val replaced = buildString {
            for (ch in raw) {
                when {
                    ch.code < 32 || ch.code == 127 -> append('_')
                    ch in "\\/:*?\"<>|" -> append('_')
                    else -> append(ch)
                }
            }
        }
        val trimmed = replaced.trim().trimEnd('.', ' ')
        return trimmed.take(100).ifBlank { "file" }
    }

    private fun resolveMime(rawMime: String?, fileName: String): String {
        val given = rawMime?.trim()?.substringBefore(';')?.trim()
        if (!given.isNullOrEmpty() && isSafeMime(given)) return given
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            val byMap = runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull()
            if (!byMap.isNullOrBlank()) return byMap
            return when (ext) {
                "txt", "log", "md" -> "text/plain"
                "json" -> "application/json"
                "html", "htm" -> "text/html"
                "csv" -> "text/csv"
                "pdf" -> "application/pdf"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "mp4" -> "video/mp4"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "wav" -> "audio/wav"
                "ogg", "oga" -> "audio/ogg"
                "flac" -> "audio/flac"
                "zip" -> "application/zip"
                "apk" -> "application/vnd.android.package-archive"
                else -> "application/octet-stream"
            }
        }
        return "application/octet-stream"
    }

    private fun isSafeMime(mime: String): Boolean {
        if (mime.length > 128) return false
        val slash = mime.indexOf('/')
        if (slash <= 0 || slash == mime.lastIndex) return false
        return mime.all { it.code in 33..126 && it != ';' }
    }
}
