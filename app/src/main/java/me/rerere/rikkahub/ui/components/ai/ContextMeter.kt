package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.compression.CompressionBlock
import me.rerere.rikkahub.data.compression.CompressionState

/**
 * 聊天页的上下文占用小圆环（不挡视野）。
 * 点击打开压缩面板；有 provider usage 时用真实值，否则是 ≈ 估算。
 */
@Composable
fun ContextMeter(
    usedTokens: Int,
    windowTokens: Int,
    savedTokens: Int,
    estimated: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ratio = if (windowTokens > 0) {
        (usedTokens.toFloat() / windowTokens).coerceIn(0f, 1f)
    } else 0f
    val color = when {
        ratio >= 0.8f -> MaterialTheme.colorScheme.error
        ratio >= 0.6f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val track = MaterialTheme.colorScheme.surfaceVariant

    Box(
        modifier = modifier
            .size(26.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = 2.5.dp.toPx()
                val inset = stroke / 2
                val arcSize = Size(size.width - stroke, size.height - stroke)
                drawArc(
                    color = track,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke),
                )
                if (ratio > 0f) {
                    drawArc(
                        color = color,
                        startAngle = -90f,
                        sweepAngle = 360f * ratio,
                        useCenter = false,
                        topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            }
        Text(
            text = "${(ratio * 100).toInt()}",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.5.sp),
            color = color,
        )
    }
}

/** 压缩面板：看用量、看块、解压。P1 再加「立即压缩」。 */
@Composable
fun CompressionPanel(
    state: CompressionState,
    usedTokens: Int,
    windowTokens: Int,
    onDecompress: (CompressionBlock) -> Unit,
    onCompressNow: (() -> Unit)? = null,
    compressing: Boolean = false,
    onDismiss: () -> Unit,
) {
    val active = state.activeBlocks()
    val saved = active.sumOf { it.savingsTokens }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compression_panel_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${formatTokens(usedTokens)} / ${formatTokens(windowTokens)}" +
                        if (saved > 0) " · ${stringResource(R.string.context_meter_saved, formatTokens(saved))}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                if (active.isEmpty()) {
                    Text(
                        text = stringResource(R.string.compression_panel_empty),
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 400.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(active, key = { it.id }) { block ->
                            CompressionBlockRow(block = block, onDecompress = { onDecompress(block) })
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (onCompressNow != null) {
                Row {
                    TextButton(onClick = onCompressNow, enabled = !compressing) {
                        Text(if (compressing) "压缩中…" else "立即压缩")
                    }
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_ok)) }
                }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_ok)) }
            }
        },
    )
}

@Composable
private fun CompressionBlockRow(
    block: CompressionBlock,
    onDecompress: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${block.id} · T${block.tier} · ${block.sourceCount} msgs",
                style = MaterialTheme.typography.labelMedium,
            )
            TextButton(onClick = onDecompress) {
                Text(stringResource(R.string.compression_block_decompress))
            }
        }
        if (block.topic.isNotBlank()) {
            Text(text = block.topic, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            text = "${formatTokens(block.originalTokens)} → ${formatTokens(block.summaryTokens)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatTokens(tokens: Int): String = when {
    tokens >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", tokens / 1_000_000.0)
    tokens >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", tokens / 1000.0)
    else -> tokens.toString()
}
