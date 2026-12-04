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
import androidx.compose.foundation.text.selection.SelectionContainer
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
import me.rerere.rikkahub.acp.core.AcpBlock
import me.rerere.rikkahub.acp.core.AcpState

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

/**
 * 压缩面板：直接展示 ACP 真实状态（acp_status）和侧车里的块，逐个可解压。
 * 之前的版本读的是旧 CompressionStore，和生成时生效的 ACP 管线完全脱节。
 */
@Composable
fun CompressionPanel(
    state: AcpState,
    statusText: String,
    usedTokens: Int,
    windowTokens: Int,
    estimated: Boolean,
    onDecompress: (AcpBlock) -> Unit,
    onCompressNow: (() -> Unit)? = null,
    compressing: Boolean = false,
    onDismiss: () -> Unit,
) {
    val active = state.activeBlocks().sortedBy { it.blockId.removePrefix("b").toIntOrNull() ?: 0 }
    val pct = if (windowTokens > 0) (usedTokens * 100L / windowTokens).toInt() else 0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compression_panel_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${formatTokens(usedTokens)} / ${formatTokens(windowTokens)} ($pct%)" +
                        if (estimated) " · 估算" else " · provider",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                LazyColumn(
                    modifier = Modifier.heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        Text(
                            text = "acp_status",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (statusText.isNotBlank()) {
                        item {
                            SelectionContainer {
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                        fontSize = 10.sp,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    item {
                        HorizontalDivider()
                        Text(
                            text = "压缩块 · ${active.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (active.isEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.compression_panel_empty),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    } else {
                        items(active, key = { it.blockId }) { block ->
                            CompressionBlockRow(block = block, onDecompress = { onDecompress(block) })
                        }
                    }
                    if (state.rules.isNotEmpty()) {
                        item {
                            HorizontalDivider()
                            Text(
                                text = "规则 · ${state.rules.size}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        items(state.rules, key = { it.id }) { rule ->
                            Text(
                                text = "${rule.id}: ${rule.text}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
    block: AcpBlock,
    onDecompress: () -> Unit,
) {
    val summaryTokens = me.rerere.rikkahub.acp.core.AcpTokenizer.countTokens(block.summary)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${block.blockId} · T${block.tier} · ${block.effectiveMessageIds.size} msgs",
                style = MaterialTheme.typography.labelMedium,
            )
            TextButton(onClick = onDecompress) {
                Text(stringResource(R.string.compression_block_decompress))
            }
        }
        if (!block.startRef.isNullOrBlank() && !block.endRef.isNullOrBlank()) {
            Text(
                text = "${block.startRef}–${block.endRef}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (block.topic.isNotBlank()) {
            Text(text = block.topic, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            text = "${formatTokens(block.compressedTokens)} → ${formatTokens(summaryTokens)}",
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
