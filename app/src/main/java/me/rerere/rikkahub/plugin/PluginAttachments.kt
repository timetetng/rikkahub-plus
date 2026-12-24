package me.rerere.rikkahub.plugin

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

internal const val MAX_PLUGIN_ATTACHMENT_BYTES = 12L * 1024 * 1024

internal data class PluginAttachmentData(
    val mime: String,
    val size: Long,
    val base64: String,
)

internal data class PluginAttachmentMeta(
    val mime: String?,
    val size: Long?,
)

/** 解析 data:<mime>;base64,<data>，返回 (mime, base64 正文)；非 base64 data URL 返回 null。 */
private fun parseBase64DataUrl(ref: String): Pair<String, String>? {
    if (!ref.startsWith("data:")) return null
    val comma = ref.indexOf(',')
    if (comma < 0) return null
    val header = ref.substring(5, comma)
    if (!header.endsWith(";base64")) return null
    val mime = header.removeSuffix(";base64").substringBefore(';').ifBlank { "application/octet-stream" }
    return mime to ref.substring(comma + 1)
}

private fun guessMimeByPath(ref: String): String? {
    val path = runCatching { Uri.parse(ref).path }.getOrNull() ?: ref
    val ext = path.substringAfterLast('.', "").lowercase()
    if (ext.isEmpty()) return null
    val byMap = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    if (byMap != null) return byMap
    return when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        "txt" -> "text/plain"
        "json" -> "application/json"
        "pdf" -> "application/pdf"
        else -> null
    }
}

private fun readLimited(input: InputStream, limit: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        total += n
        if (total > limit) throw IllegalArgumentException("attachment too large (limit ${limit / 1024 / 1024}MB)")
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

private fun readLocalFile(f: File): ByteArray {
    if (!f.isAbsolute) throw IllegalArgumentException("unsupported attachment url")
    if (!f.isFile) throw IllegalArgumentException("attachment not found: ${f.name}")
    if (f.length() > MAX_PLUGIN_ATTACHMENT_BYTES) {
        throw IllegalArgumentException("attachment too large (limit 12MB)")
    }
    return f.inputStream().use { readLimited(it, MAX_PLUGIN_ATTACHMENT_BYTES) }
}

/**
 * 按 UIMessagePart 的 url 读附件内容：
 * - `data:<mime>;base64,...`
 * - `content://`（经 ContentResolver）
 * - `file://` 或绝对文件路径
 * 超过 12MB 抛 IllegalArgumentException。
 */
internal suspend fun readPluginAttachment(context: Context, ref: String): PluginAttachmentData =
    withContext(Dispatchers.IO) {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("attachment url is empty")
        val dataUrl = parseBase64DataUrl(trimmed)
        if (dataUrl != null) {
            val (mime, b64) = dataUrl
            val estimated = b64.length.toLong() * 3 / 4
            if (estimated > MAX_PLUGIN_ATTACHMENT_BYTES) {
                throw IllegalArgumentException("attachment too large (limit 12MB)")
            }
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrElse {
                throw IllegalArgumentException("invalid base64 data url")
            }
            if (bytes.size > MAX_PLUGIN_ATTACHMENT_BYTES) {
                throw IllegalArgumentException("attachment too large (limit 12MB)")
            }
            return@withContext PluginAttachmentData(
                mime = mime,
                size = bytes.size.toLong(),
                base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
            )
        }
        val uri = Uri.parse(trimmed)
        val bytes: ByteArray
        val mime: String
        when (uri.scheme?.lowercase()) {
            "content" -> {
                val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                bytes = context.contentResolver.openInputStream(uri)?.use {
                    readLimited(it, MAX_PLUGIN_ATTACHMENT_BYTES)
                } ?: throw IllegalArgumentException("attachment not found")
                mime = type?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            }
            "file" -> {
                val path = uri.path ?: throw IllegalArgumentException("invalid file url")
                val f = File(path)
                bytes = readLocalFile(f)
                mime = guessMimeByPath(trimmed) ?: "application/octet-stream"
            }
            null -> {
                val f = File(trimmed)
                bytes = readLocalFile(f)
                mime = guessMimeByPath(trimmed) ?: "application/octet-stream"
            }
            else -> throw IllegalArgumentException("unsupported attachment url: ${uri.scheme}://")
        }
        PluginAttachmentData(
            mime = mime,
            size = bytes.size.toLong(),
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
        )
    }

/** 只取 mime/大小用于事件 payload（不读整份内容）；拿不到的字段为 null。 */
internal suspend fun pluginAttachmentMeta(context: Context, ref: String): PluginAttachmentMeta =
    withContext(Dispatchers.IO) {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) return@withContext PluginAttachmentMeta(null, null)
        val dataUrl = parseBase64DataUrl(trimmed)
        if (dataUrl != null) {
            val (mime, b64) = dataUrl
            return@withContext PluginAttachmentMeta(mime, b64.length.toLong() * 3 / 4)
        }
        val uri = Uri.parse(trimmed)
        when (uri.scheme?.lowercase()) {
            "content" -> {
                val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                val size = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length >= 0) afd.length else null
                    }
                }.getOrNull()
                PluginAttachmentMeta(mime, size)
            }
            "file" -> {
                val f = runCatching { File(uri.path ?: "") }.getOrNull()
                val exists = f != null && f.isAbsolute && f.isFile
                PluginAttachmentMeta(guessMimeByPath(trimmed), if (exists) f!!.length() else null)
            }
            null -> {
                val f = File(trimmed)
                val exists = f.isAbsolute && f.isFile
                PluginAttachmentMeta(guessMimeByPath(trimmed), if (exists) f.length() else null)
            }
            else -> PluginAttachmentMeta(null, null)
        }
    }

private suspend fun mediaPartJson(context: Context, type: String, url: String): JsonObject {
    val meta = runCatching { pluginAttachmentMeta(context, url) }.getOrNull()
    return buildJsonObject {
        put("type", type)
        put("url", url)
        meta?.mime?.takeIf { it.isNotBlank() }?.let { put("mime", it) }
        meta?.size?.let { put("size", it) }
    }
}

/**
 * user.message 事件里的 parts 数组：文字带全文，媒体带类型 + url 指针 + mime/size 元信息。
 * 未识别的 part 类型跳过。
 */
internal suspend fun buildPluginPartsJson(context: Context, parts: List<UIMessagePart>): JsonArray =
    buildJsonArray {
        for (part in parts) {
            when (part) {
                is UIMessagePart.Text -> add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", part.text)
                    }
                )

                is UIMessagePart.Image -> add(mediaPartJson(context, "image", part.url))
                is UIMessagePart.Video -> add(mediaPartJson(context, "video", part.url))
                is UIMessagePart.Audio -> add(mediaPartJson(context, "audio", part.url))
                is UIMessagePart.Document -> {
                    val meta = runCatching { pluginAttachmentMeta(context, part.url) }.getOrNull()
                    add(
                        buildJsonObject {
                            put("type", "document")
                            put("url", part.url)
                            put("fileName", part.fileName)
                            put("mime", part.mime)
                            meta?.size?.let { put("size", it) }
                        }
                    )
                }

                else -> Unit
            }
        }
    }
