package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Video01
import java.util.Locale

internal fun isPlayableMediaUrl(url: String): Boolean =
    url.startsWith("http://", ignoreCase = true) ||
        url.startsWith("https://", ignoreCase = true) ||
        url.startsWith("data:", ignoreCase = true)

/** 把 part.metadata.headers（JSON 对象）读成请求头，给 ExoPlayer 的 HTTP 数据源用。 */
fun mediaPartHeaders(metadata: JsonObject?): Map<String, String> {
    val headers = metadata?.get("headers") as? JsonObject ?: return emptyMap()
    return headers.mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.contentOrNull?.let { key to it }
    }.toMap()
}

/** 直链视频/音频的应用内播放弹窗（ExoPlayer + 自定义请求头，如 B 站直链的 Referer）。 */
@OptIn(UnstableApi::class)
@Composable
fun MediaPlayerDialog(
    url: String,
    headers: Map<String, String> = emptyMap(),
    isAudio: Boolean = false,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val exoPlayer = remember(url, headers) {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        if (headers.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(headers)
        }
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(Uri.parse(url)))
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer.release() }
    }
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(if (isAudio) 2f else 16f / 9f),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = true
                        }
                    },
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismissRequest) { Text("关闭") }
                }
            }
        }
    }
}

private data class VideoPreview(
    val frame: ImageBitmap?,
    val durationMs: Long?,
)

/** 读一帧预览图 + 时长；失败返回空（卡片退回渐变占位）。 */
private fun loadVideoPreview(
    context: Context,
    url: String,
    headers: Map<String, String>,
): VideoPreview {
    if (url.startsWith("data:", ignoreCase = true)) return VideoPreview(null, null)
    val retriever = MediaMetadataRetriever()
    return try {
        when {
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) ->
                retriever.setDataSource(url, headers)

            url.startsWith("content://") -> retriever.setDataSource(context, Uri.parse(url))
            url.startsWith("file://") -> {
                val path = Uri.parse(url).path ?: return VideoPreview(null, null)
                retriever.setDataSource(path)
            }

            url.startsWith("/") -> retriever.setDataSource(url)
            else -> return VideoPreview(null, null)
        }
        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()
        val frame = runCatching {
            val timeUs = when {
                duration != null && duration > 3000 -> 1_000_000L
                duration != null && duration > 0 -> duration * 1000L / 3
                else -> 1_000_000L
            }
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime()
        }.getOrNull()
        VideoPreview(frame?.asImageBitmap(), duration)
    } catch (t: Throwable) {
        VideoPreview(null, null)
    } finally {
        runCatching { retriever.release() }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
}

/** 媒体来源的短标签（域名后两段；data URL 显示“内嵌媒体”）。 */
private fun mediaSourceLabel(url: String): String {
    if (url.startsWith("data:", ignoreCase = true)) return "内嵌媒体"
    val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty().removePrefix("www.")
    if (host.isBlank()) return "在线媒体"
    val parts = host.split(".")
    return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else host
}

/** 工具输出里的视频/音频 part：视频是带预览的卡片，点一下弹应用内播放器。 */
@Composable
fun MediaPartButton(
    part: UIMessagePart,
    modifier: Modifier = Modifier,
) {
    val url = when (part) {
        is UIMessagePart.Video -> part.url
        is UIMessagePart.Audio -> part.url
        else -> return
    }
    val isAudio = part is UIMessagePart.Audio
    val headers = remember(part.metadata) { mediaPartHeaders(part.metadata) }
    var show by remember(url) { mutableStateOf(false) }
    val source = remember(url) { mediaSourceLabel(url) }
    var preview by remember(url) { mutableStateOf<VideoPreview?>(null) }
    val context = LocalContext.current

    LaunchedEffect(url, headers, isAudio) {
        if (isAudio) return@LaunchedEffect
        preview = withContext(Dispatchers.IO) {
            loadVideoPreview(context.applicationContext, url, headers)
        }
    }

    if (isAudio) {
        Surface(
            onClick = { show = true },
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 1.dp,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = HugeIcons.MusicNote03,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "音频",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = source,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = HugeIcons.Play,
                            contentDescription = "播放",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    } else {
        Surface(
            onClick = { show = true },
            modifier = modifier.widthIn(max = 290.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF121A26),
            tonalElevation = 1.dp,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF0F1723), Color(0xFF253247), Color(0xFF3B4E68))
                        )
                    ),
            ) {
                val frame = preview?.frame
                if (frame != null) {
                    Image(
                        bitmap = frame,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                    )
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.Black.copy(alpha = 0.08f),
                                        Color.Black.copy(alpha = 0.12f),
                                        Color.Black.copy(alpha = 0.62f),
                                    )
                                )
                            )
                    )
                } else {
                    Icon(
                        imageVector = HugeIcons.Video01,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.08f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .size(96.dp),
                    )
                }
                Surface(
                    color = Color.Black.copy(alpha = 0.35f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Play,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = "视频",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = CircleShape,
                        color = Color.White,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = HugeIcons.Play,
                                contentDescription = "播放",
                                tint = Color(0xFF121A26),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = source,
                        color = Color.White.copy(alpha = 0.88f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = preview?.durationMs?.let { formatDuration(it) } ?: "点击播放",
                        color = Color.White.copy(alpha = 0.72f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }

    if (show) {
        MediaPlayerDialog(
            url = url,
            headers = headers,
            isAudio = isAudio,
            onDismissRequest = { show = false },
        )
    }
}
