package me.rerere.rikkahub.utils

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** 模型选择「这轮不说话」时只输出这个标记，客户端把整条消息丢弃。 */
const val SILENT_REPLY_MARKER = "<<<SILENT>>>"

fun String.isSilentReply(): Boolean =
    trim().removeSurrounding("```").trim() == SILENT_REPLY_MARKER

fun UIMessage.isSilentReply(): Boolean {
    if (parts.any { it is UIMessagePart.Tool }) return false
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n")
    return text.isSilentReply()
}
