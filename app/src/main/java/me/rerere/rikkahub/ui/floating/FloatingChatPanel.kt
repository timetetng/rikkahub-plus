package me.rerere.rikkahub.ui.floating

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatService

/**
 * 悬浮聊天面板：最近 30 条消息 + 输入框，流式回复直接刷新。
 * 只渲染纯文本和工具/媒体占位，复杂内容回应用里看。
 */
@Composable
fun FloatingChatPanel(
    conversationId: Uuid,
    settingsStore: SettingsStore,
    chatService: ChatService,
    onClose: () -> Unit,
    onOpenConversation: () -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    val conversation by chatService.getConversationFlow(conversationId).collectAsStateWithLifecycle()
    val job by chatService.getGenerationJobStateFlow(conversationId).collectAsStateWithLifecycle(null)
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val assistantName = settings.getAssistantById(conversation.assistantId)?.name ?: "AI"
    val nodes = remember(conversation.messageNodes) { conversation.messageNodes.takeLast(30) }
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }

    val lastTextLength = nodes.lastOrNull()?.currentMessage?.parts
        ?.filterIsInstance<UIMessagePart.Text>()
        ?.sumOf { it.text.length } ?: 0
    LaunchedEffect(nodes.size, lastTextLength) {
        if (nodes.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(nodes.lastIndex) }
        }
    }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp,
        shadowElevation = 12.dp,
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = assistantName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onOpenConversation) { Text("打开") }
                TextButton(onClick = onClose) { Text("收起") }
            }
            HorizontalDivider()

            if (nodes.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "还没有消息，说点什么吧",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(nodes, key = { it.id.toString() }) { node ->
                        FloatingMessageRow(node = node, assistantName = assistantName)
                    }
                }
            }

            if (job != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "正在回复…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onStop) { Text("停止") }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f).heightIn(max = 120.dp).focusRequester(focusRequester),
                    placeholder = { Text("说点什么…") },
                    maxLines = 4,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (input.isNotBlank() && job == null) {
                            onSend(input.trim())
                            input = ""
                        }
                    }),
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = {
                        if (input.isNotBlank() && job == null) {
                            onSend(input.trim())
                            input = ""
                        }
                    },
                    enabled = input.isNotBlank() && job == null,
                ) {
                    Text(if (job == null) "发送" else "…")
                }
            }
        }
    }
}

@Composable
private fun FloatingMessageRow(node: MessageNode, assistantName: String) {
    val message = node.currentMessage
    val isUser = message.role == MessageRole.USER
    val text = message.parts.joinToString("\n") { part ->
        when (part) {
            is UIMessagePart.Text -> part.text
            is UIMessagePart.Image -> "[图片]"
            is UIMessagePart.Video -> "[视频]"
            is UIMessagePart.Audio -> "[语音]"
            is UIMessagePart.Document -> "[文件]"
            is UIMessagePart.Reasoning -> ""
            is UIMessagePart.Tool -> "🔧 ${part.toolName}"
            is UIMessagePart.ToolCall -> "🔧 ${part.toolName}"
            is UIMessagePart.ToolResult -> ""
            is UIMessagePart.ServerTool -> ""
            else -> ""
        }
    }.trim()
    if (text.isEmpty()) return

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .background(
                    color = if (isUser) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = RoundedCornerShape(14.dp),
                )
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth(0.86f),
        ) {
            Text(
                text = if (isUser) "你" else assistantName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isUser) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
