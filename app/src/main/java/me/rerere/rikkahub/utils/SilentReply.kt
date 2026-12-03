package me.rerere.rikkahub.utils

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** 模型选择「这轮不说话」时只输出这个标记，客户端把整条消息丢弃。 */
const val SILENT_REPLY_MARKER = "<<<SILENT>>>"

fun String.isSilentReply(): Boolean =
    trim().removeSurrounding("```").trim() == SILENT_REPLY_MARKER

/** 流式期间标记还没输完时也算静默，避免 <<<SILENT 闪在气泡里。 */
fun String.isSilentReplyPrefix(): Boolean {
    val text = trimStart().removePrefix("```").trimStart()
    return text.isNotEmpty() && SILENT_REPLY_MARKER.startsWith(text)
}

fun UIMessage.isSilentReply(): Boolean {
    if (role != MessageRole.ASSISTANT) return false
    if (parts.any { it is UIMessagePart.Tool }) return false
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n")
    return text.isSilentReply()
}

/** 流式期间标记还没输完时也算静默；带工具调用的消息不算。 */
fun UIMessage.isSilentReplyPrefix(): Boolean {
    if (role != MessageRole.ASSISTANT) return false
    if (parts.any { it is UIMessagePart.Tool }) return false
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n")
    return text.isSilentReplyPrefix()
}
