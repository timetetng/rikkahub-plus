package me.rerere.rikkahub.data.compression

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.acp.core.AcpContentType
import me.rerere.rikkahub.acp.core.AcpCoreMessage
import me.rerere.rikkahub.acp.core.AcpRole
import me.rerere.rikkahub.acp.core.baseIdOf

/**
 * UIMessage <-> AcpCoreMessage 投影。
 *
 * 一条 UIMessage 可以拆成 text / reasoning / tool-call / tool-result 多条 core；
 * 视图重建时按 core id 的 base 部分重新聚合成 UIMessage，尽量保留 tool 配对。
 */
object AcpAdapter {

    fun toCores(messages: List<UIMessage>): List<AcpCoreMessage> = buildList {
        for (message in messages) {
            val role = message.role.toAcpRole()
            message.parts.forEachIndexed { index, part ->
                when (part) {
                    is UIMessagePart.Text -> add(
                        AcpCoreMessage(
                            id = "${message.id}#t$index",
                            role = role,
                            contentType = AcpContentType.TEXT,
                            text = stripAcpTags(part.text),
                        )
                    )

                    is UIMessagePart.Reasoning -> add(
                        AcpCoreMessage(
                            id = "${message.id}#r$index",
                            role = role,
                            contentType = AcpContentType.REASONING,
                            text = stripAcpTags(part.reasoning),
                        )
                    )

                    is UIMessagePart.Tool -> {
                        add(
                            AcpCoreMessage(
                                id = "${message.id}#c$index",
                                role = AcpRole.ASSISTANT,
                                contentType = AcpContentType.TOOL_CALL,
                                text = part.input,
                                toolName = part.toolName,
                                toolCallId = part.toolCallId,
                            )
                        )
                        if (part.output.isNotEmpty()) {
                            add(
                                AcpCoreMessage(
                                    id = "${message.id}#o$index",
                                    role = AcpRole.TOOL,
                                    contentType = AcpContentType.TOOL_RESULT,
                                    text = part.output.joinToString("\n") { outputText(it) },
                                    toolName = part.toolName,
                                    toolCallId = part.toolCallId,
                                )
                            )
                        }
                    }

                    is UIMessagePart.Image,
                    is UIMessagePart.Video,
                    is UIMessagePart.Audio,
                    is UIMessagePart.Document,
                    -> add(
                        AcpCoreMessage(
                            id = "${message.id}#m$index",
                            role = role,
                            contentType = AcpContentType.TEXT,
                            text = "",
                            hasMedia = true,
                        )
                    )

                    else -> Unit
                }
            }
        }
    }

    fun toUi(messages: List<AcpCoreMessage>): List<UIMessage> {
        val groups = mutableListOf<MutableList<AcpCoreMessage>>()
        for (message in messages) {
            val base = baseIdOf(message.id)
            val current = groups.lastOrNull()
            if (current != null && baseIdOf(current.first().id) == base) {
                current += message
            } else {
                groups += mutableListOf(message)
            }
        }
        return groups.map { group -> group.toUiMessage() }
    }

    private fun MutableList<AcpCoreMessage>.toUiMessage(): UIMessage {
        val first = first()
        val parts = mutableListOf<UIMessagePart>()
        val toolParts = LinkedHashMap<String, Int>()
        for (core in this) {
            when (core.contentType) {
                AcpContentType.TEXT -> {
                    if (core.text.isNotBlank()) parts += UIMessagePart.Text(core.text)
                }

                AcpContentType.REASONING -> {
                    if (core.text.isNotBlank()) parts += UIMessagePart.Reasoning(core.text)
                }

                AcpContentType.TOOL_CALL -> {
                    val callId = core.toolCallId ?: core.id
                    val existing = toolParts[callId]
                    if (existing == null) {
                        toolParts[callId] = parts.size
                        parts += UIMessagePart.Tool(
                            toolCallId = callId,
                            toolName = core.toolName ?: "tool",
                            input = core.text,
                        )
                    }
                }

                AcpContentType.TOOL_RESULT -> {
                    val callId = core.toolCallId ?: core.id
                    val index = toolParts[callId]
                    if (index == null) {
                        toolParts[callId] = parts.size
                        parts += UIMessagePart.Tool(
                            toolCallId = callId,
                            toolName = core.toolName ?: "tool",
                            input = "",
                            output = if (core.text.isBlank()) emptyList() else listOf(UIMessagePart.Text(core.text)),
                        )
                    } else {
                        val tool = parts[index] as UIMessagePart.Tool
                        parts[index] = tool.copy(
                            output = tool.output + UIMessagePart.Text(core.text),
                        )
                    }
                }
            }
        }
        if (parts.isEmpty()) {
            parts += UIMessagePart.Text("")
        }
        val role = when {
            first.summaryOfBlockId != null -> MessageRole.USER
            parts.any { it is UIMessagePart.Tool } -> MessageRole.ASSISTANT
            else -> first.role.toMessageRole()
        }
        val id = runCatching { Uuid.parse(baseIdOf(first.id)) }.getOrElse { Uuid.random() }
        return UIMessage(
            id = id,
            role = role,
            parts = parts,
        )
    }

    private fun outputText(part: UIMessagePart): String = when (part) {
        is UIMessagePart.Text -> part.text
        is UIMessagePart.Reasoning -> part.reasoning
        else -> ""
    }

    private val ACP_TAG_REGEX = Regex("""^<acp\b[^>]*>.*?</acp>\s*""", RegexOption.DOT_MATCHES_ALL)

    /** 去掉只给模型看的 ref 标签，避免它们出现在 UI / 落库消息里。 */
    fun stripAcpTags(text: String): String =
        if (text.startsWith("<acp")) text.replaceFirst(ACP_TAG_REGEX, "") else text

    fun stripAcpTags(messages: List<UIMessage>): List<UIMessage> = messages.map { message ->
        if (message.parts.none {
                (it is UIMessagePart.Text && it.text.startsWith("<acp")) ||
                    (it is UIMessagePart.Reasoning && it.reasoning.startsWith("<acp"))
            }) {
            message
        } else {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> part.copy(text = stripAcpTags(part.text))
                        is UIMessagePart.Reasoning -> part.copy(reasoning = stripAcpTags(part.reasoning))
                        else -> part
                    }
                }
            )
        }
    }

    private fun MessageRole.toAcpRole(): AcpRole = when (this) {
        MessageRole.SYSTEM -> AcpRole.SYSTEM
        MessageRole.USER -> AcpRole.USER
        MessageRole.ASSISTANT -> AcpRole.ASSISTANT
        MessageRole.TOOL -> AcpRole.TOOL
    }

    private fun AcpRole.toMessageRole(): MessageRole = when (this) {
        AcpRole.SYSTEM -> MessageRole.SYSTEM
        AcpRole.USER -> MessageRole.USER
        AcpRole.ASSISTANT -> MessageRole.ASSISTANT
        AcpRole.TOOL -> MessageRole.TOOL
    }
}
