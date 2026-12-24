package me.rerere.rikkahub.ui.components.message

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Share08
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.Locale

private const val FILE_CARD_PREFS = "file_open_defaults"
private const val TAG = "FileCard"
private const val MAX_CACHE_COPY_BYTES = 512L * 1024 * 1024
private const val APK_MIME = "application/vnd.android.package-archive"

private val EXTRA_MIME = mapOf(
    "apk" to "application/vnd.android.package-archive",
    "md" to "text/markdown",
    "markdown" to "text/markdown",
    "json" to "application/json",
    "txt" to "text/plain",
    "log" to "text/plain",
    "typ" to "text/plain",
    "csv" to "text/csv",
    "html" to "text/html",
    "htm" to "text/html",
    "xml" to "text/xml",
    "mp4" to "video/mp4",
    "m4v" to "video/mp4",
    "webm" to "video/webm",
    "mkv" to "video/x-matroska",
    "mov" to "video/quicktime",
    "mp3" to "audio/mpeg",
    "m4a" to "audio/mp4",
    "wav" to "audio/wav",
    "flac" to "audio/flac",
    "ogg" to "audio/ogg",
    "pdf" to "application/pdf",
    "zip" to "application/zip",
    "7z" to "application/x-7z-compressed",
    "rar" to "application/vnd.rar",
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "webp" to "image/webp",
    "gif" to "image/gif",
)

private data class FileTarget(
    val uri: Uri?,
    val path: String?,
    val size: Long?,
)

private data class OpenWithApp(
    val component: ComponentName,
    val label: String,
    val icon: Drawable?,
)

private fun effectiveDocumentMime(fileName: String, declared: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    if (ext == "apk") return APK_MIME
    val guessed = if (ext.isNotEmpty()) {
        EXTRA_MIME[ext] ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    } else null
    val declaredOk = declared.isNotBlank() && declared != "text/*" && declared != "*/*" &&
        !(declared == "application/octet-stream" && guessed != null)
    return when {
        declaredOk -> declared
        guessed != null -> guessed
        declared.isNotBlank() -> declared
        else -> "*/*"
    }
}

private fun openDefaultKey(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return if (ext.isNotBlank()) "ext:$ext" else "name:$fileName"
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

private fun copyToCacheUri(context: Context, file: File): Uri? {
    if (file.length() > MAX_CACHE_COPY_BYTES) return null
    return runCatching {
        val dir = File(context.cacheDir, "shared_files").apply { mkdirs() }
        val out = File(dir, file.name)
        file.inputStream().use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", out)
    }.getOrNull()
}

private fun resolveFileTarget(context: Context, rawUrl: String): FileTarget {
    val raw = rawUrl.trim()
    if (raw.isEmpty()) return FileTarget(null, null, null)
    val uri = if (raw.startsWith("/")) Uri.fromFile(File(raw)) else Uri.parse(raw)
    return when (uri.scheme?.lowercase()) {
        "content" -> {
            val size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) afd.length else null
                }
            }.getOrNull()
            FileTarget(uri, uri.toString(), size)
        }

        "file", null -> {
            val path = uri.path ?: raw
            val file = File(path)
            if (!file.isFile) return FileTarget(null, file.absolutePath, null)
            val contentUri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull() ?: copyToCacheUri(context, file)
            FileTarget(contentUri, file.absolutePath, file.length())
        }

        else -> FileTarget(null, raw, null)
    }
}

private fun buildViewIntent(uri: Uri, mime: String): Intent = Intent(Intent.ACTION_VIEW).apply {
    setDataAndType(uri, mime)
    clipData = ClipData.newRawUri("", uri)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

private fun Context.startActivitySafe(intent: Intent) {
    if (this !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    startActivity(intent)
}

private fun queryOpenWithApps(context: Context, uri: Uri, mime: String): List<OpenWithApp> {
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    val pm = context.packageManager
    val list = runCatching { pm.queryIntentActivities(intent, 0) }
        .getOrDefault(emptyList())
    return list.mapNotNull { ri ->
        val ai = ri.activityInfo ?: return@mapNotNull null
        if (ai.packageName == context.packageName) return@mapNotNull null
        OpenWithApp(
            component = ComponentName(ai.packageName, ai.name),
            label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(ai.packageName),
            icon = runCatching { ri.loadIcon(pm) }.getOrNull(),
        )
    }.distinctBy { it.component }
}

/**
 * 聊天里的文件卡片（QQ/微信风格）：点击用对应应用打开，长按可换打开方式、设默认、分享等。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileCard(
    part: UIMessagePart.Document,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fileName = part.fileName.ifBlank { "file" }
    val mime = remember(fileName, part.mime) { effectiveDocumentMime(fileName, part.mime) }
    val target = remember(context, part.url) { resolveFileTarget(context, part.url) }
    val key = remember(fileName) { openDefaultKey(fileName) }
    val prefs = remember(context) { context.getSharedPreferences(FILE_CARD_PREFS, Context.MODE_PRIVATE) }
    val ext = remember(fileName) { fileName.substringAfterLast('.', "").uppercase(Locale.US) }
    val sizeText = target.size?.let { formatFileSize(it) }

    var showMenu by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    var showInstallPermission by remember { mutableStateOf(false) }

    fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    /** Android 8+ 打开 apk 的系统安装器前，应用必须有「安装未知应用」权限，否则安装器会直接静默退出。 */
    fun ensureInstallPermission(): Boolean {
        if (mime != APK_MIME || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (context.packageManager.canRequestPackageInstalls()) return true
        showInstallPermission = true
        return false
    }

    fun openInstallSettings() {
        runCatching {
            context.startActivitySafe(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                )
            )
        }.onFailure { toast("无法打开设置：${it.message ?: "未知错误"}") }
    }

    fun chooserWithGrant(intent: Intent, title: String): Intent =
        Intent.createChooser(intent, title).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = intent.clipData
        }

    fun launchExplicit(component: ComponentName) {
        if (!ensureInstallPermission()) return
        val uri = target.uri
        if (uri == null) {
            toast("文件不存在或无法访问")
            return
        }
        val intent = buildViewIntent(uri, mime).setComponent(component)
        runCatching { context.startActivitySafe(intent) }.onFailure {
            toast("打开失败：${it.message ?: "未知错误"}")
        }
    }

    fun launchSystemView(uri: Uri) {
        val intent = buildViewIntent(uri, mime)
        try {
            context.startActivitySafe(intent)
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivitySafe(chooserWithGrant(intent, "打开 $fileName"))
            } catch (_: Throwable) {
                toast("没有可打开此文件的应用")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "launch view failed", t)
            toast("没有可打开此文件的应用")
        }
    }

    fun launchDefault() {
        if (!ensureInstallPermission()) return
        val uri = target.uri
        if (uri == null) {
            toast("文件不存在或无法访问")
            return
        }
        val saved = prefs.getString(key, null)
        if (!saved.isNullOrBlank()) {
            val component = ComponentName.unflattenFromString(saved)
            if (component != null) {
                val intent = buildViewIntent(uri, mime).setComponent(component)
                if (runCatching { context.startActivitySafe(intent); true }.getOrDefault(false)) return
                prefs.edit().remove(key).apply()
            }
        }
        launchSystemView(uri)
    }

    fun launchChooser() {
        if (!ensureInstallPermission()) return
        val uri = target.uri
        if (uri == null) {
            toast("文件不存在或无法访问")
            return
        }
        runCatching {
            context.startActivitySafe(chooserWithGrant(buildViewIntent(uri, mime), "选择打开方式"))
        }.onFailure { toast("无法打开选择器") }
    }

    fun shareFile() {
        val uri = target.uri
        if (uri == null) {
            toast("文件不存在或无法访问")
            return
        }
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivitySafe(chooserWithGrant(send, "分享 $fileName"))
        }.onFailure { toast("分享失败") }
    }

    fun copyPath() {
        val path = target.path ?: return
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("path", path))
            toast("已复制路径")
        }.onFailure { toast("复制失败") }
    }

    Surface(
        modifier = modifier.combinedClickable(
            onClick = { launchDefault() },
            onLongClick = { showMenu = true },
        ),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 2.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = HugeIcons.File02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOfNotNull(
                        ext.takeIf { it.isNotBlank() && it.length <= 6 },
                        sizeText,
                    ).joinToString(" · ").ifBlank { mime },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }

    if (showMenu) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showMenu = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOfNotNull(mime, sizeText).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                FileActionRow(
                    icon = HugeIcons.FileView,
                    title = "打开",
                    subtitle = "用默认应用打开",
                ) {
                    showMenu = false
                    launchDefault()
                }
                FileActionRow(
                    icon = HugeIcons.File02,
                    title = "选择打开方式…",
                    subtitle = "每次选择用哪个应用打开",
                ) {
                    showMenu = false
                    launchChooser()
                }
                FileActionRow(
                    icon = HugeIcons.Copy01,
                    title = "修改默认打开方式…",
                    subtitle = "为 .${ext.ifBlank { "文件" }} 指定默认应用",
                ) {
                    showMenu = false
                    showPicker = true
                }
                FileActionRow(
                    icon = HugeIcons.Share08,
                    title = "转发 / 分享…",
                    subtitle = "发到 QQ、微信等应用",
                ) {
                    showMenu = false
                    shareFile()
                }
                if (target.path != null) {
                    FileActionRow(
                        icon = HugeIcons.Copy01,
                        title = "复制路径",
                        subtitle = target.path,
                    ) {
                        showMenu = false
                        copyPath()
                    }
                }
            }
        }
    }

    if (showPicker) {
        val apps = remember(showPicker, target.uri, mime) {
            target.uri?.let { queryOpenWithApps(context, it, mime) } ?: emptyList()
        }
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text("默认打开方式") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = if (apps.isEmpty()) "没有找到可打开此文件的应用" else "选择打开 .${ext.ifBlank { "此文件" }} 的默认应用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (apps.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        apps.forEach { app ->
                            val saved = prefs.getString(key, null) == app.component.flattenToString()
                            val iconBitmap: ImageBitmap? = remember(app.icon) {
                                app.icon?.let { d ->
                                    runCatching { d.toBitmap(72, 72).asImageBitmap() }.getOrNull()
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        prefs.edit().putString(key, app.component.flattenToString()).apply()
                                        showPicker = false
                                        launchExplicit(app.component)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (iconBitmap != null) {
                                    androidx.compose.foundation.Image(
                                        bitmap = iconBitmap,
                                        contentDescription = null,
                                        modifier = Modifier.size(28.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = HugeIcons.File02,
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                                Text(
                                    text = app.label,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (saved) {
                                    Text(
                                        text = "当前默认",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    prefs.edit().remove(key).apply()
                    showPicker = false
                    toast("已设为每次询问")
                }) { Text("每次询问") }
            },
            dismissButton = {
                TextButton(onClick = { showPicker = false }) { Text("取消") }
            },
        )
    }

    if (showInstallPermission) {
        AlertDialog(
            onDismissRequest = { showInstallPermission = false },
            title = { Text("需要允许安装应用") },
            text = { Text("RikkaHub 还没有「安装未知应用」权限。去设置里允许后再点这张安装包卡片就能安装了。") },
            confirmButton = {
                TextButton(onClick = {
                    showInstallPermission = false
                    openInstallSettings()
                }) { Text("去设置") }
            },
            dismissButton = {
                TextButton(onClick = { showInstallPermission = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun FileActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(22.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
