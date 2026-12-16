package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.rikkahub.data.model.TaskTimerState
import me.rerere.rikkahub.data.model.elapsedAt
import me.rerere.rikkahub.data.model.formatDuration

/**
 * 会话页输入框工具行的任务计时小条：任务名 + 已用/预估。
 * 仅任务存在时显示；运行中每秒本地刷新，逾期时用错误色。
 */
@Composable
fun TaskTimerBar(
    timer: TaskTimerState,
    modifier: Modifier = Modifier,
) {
    if (!timer.active) return
    var nowMs by remember(timer.segmentStartMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timer.segmentStartMs, timer.running) {
        while (timer.running) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }
    val elapsed = timer.elapsedAt(nowMs)
    val overdue = timer.estimateMs > 0L && elapsed >= timer.estimateMs
    val color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (timer.running) "⏱ " else "⏸ ",
                style = MaterialTheme.typography.labelSmall,
                color = color,
            )
            Text(
                text = buildString {
                    append(timer.title.take(8))
                    append(' ')
                    append(formatDuration(elapsed))
                    if (timer.estimateMs > 0L) {
                        append('/')
                        append(formatDuration(timer.estimateMs))
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
