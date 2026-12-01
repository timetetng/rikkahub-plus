package me.rerere.rikkahub.acp.host

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.acp.core.AcpContentType
import me.rerere.rikkahub.acp.core.AcpCoreMessage
import me.rerere.rikkahub.acp.core.AcpRole
import me.rerere.rikkahub.acp.core.baseIdOf

/**
 * UIMessage <-> CoreMessage 投影。
 *
 * 只用于“发送视图”的构造；原始 UIMessage 永远不改、不落库。
 * 图片/附件消息保留原始 part，避免回程时丢 URL。
 */
object UIMessageAcpAdapter {

    data class Projection(
        val coreMessages: List<AcpCoreMessage>,
        /** baseId -> 原始 parts，回程时用于保留媒体和未改动的结构。 */
        val originalParts: Map<String, List<UIMessagePart>>,
    )

    fun toCore(messages: List<UIMessage>): Projection {
        val core = mutableListOf<AcpCoreMessage>()
        val origins = LinkedHashMap<String, List<UIMessagePart>>()

        for (message in messages) {
            val baseId = message.id.toString()
            origins[baseId] = message.parts
            val role = message.role.toAcpRole()

            message.parts.forEachIndexed { index, part ->
                when (part) {
                    is UIMessagePart.Text -> {
                        val id = if (message.parts.count { it is UIMessagePart.Text } > 1) {
                            "$baseId#p$index"
                        } else {
                            baseId
                        }
                        core += AcpCoreMessage(
                            id = id,
                            role = role,
                            contentType = AcpContentType.TEXT,
                            text = part.text,
                        )
                    }

                    is UIMessagePart.Reasoning -> core += AcpCoreMessage(
                        id = "$baseId#r$index",
                        role = role,
                        contentType = AcpContentType.REASONING,
                        text = part.reasoning,
                    )

                    is UIMessagePart.Tool -> {
                        val callCoreId = "$baseId#t${part.toolCallId}c"
                        val resultCoreId = "$baseId#t${part.toolCallId}r"
                        core += AcpCoreMessage(
                            id = callCoreId,
                            role = AcpRole.ASSISTANT,
                            contentType = AcpContentType.TOOL_CALL,
                            text = part.input,
                            toolName = part.toolName,
                            toolCallId = part.toolCallId,
                        )
                        if (part.output.isNotEmpty()) {
                            core += AcpCoreMessage(
                                id = resultCoreId,
                                role = AcpRole.TOOL,
                                contentType = AcpContentType.TOOL_RESULT,
                                text = part.output.joinToString("\n") { it.toPlainText() },
                                toolName = part.toolName,
                                toolCallId = part.toolCallId,
                            )
                        }
                    }

                    is UIMessagePart.Image,
                    is UIMessagePart.Video,
                    is UIMessagePart.Audio,
                    is UIMessagePart.Document,
                    -> core += AcpCoreMessage(
                        id = "$baseId#p$index",
                        role = role,
                        contentType = AcpContentType.TEXT,
                        text = part.toPlainText(),
                        hasMedia = true,
                    )

                    else -> {
                        // 旧 tool_call/tool_result/server_tool 等：按纯文本处理，避免丢内容。
                        val text = part.toPlainText()
                        if (text.isNotBlank()) {
                            core += AcpCoreMessage(
                                id = "$baseId#p$index",
                                role = role,
                                contentType = AcpContentType.TEXT,
                                text = text,
                            )
                        }
                    }
                }
            }
        }

        return Projection(coreMessages = core, originalParts = origins)
    }

    fun fromCore(projection: Projection, cores: List<AcpCoreMessage>): List<UIMessage> {
        val groups = LinkedHashMap<String, MutableList<AcpCoreMessage>>()
        for (core in cores) {
            groups.getOrPut(baseIdOf(core.id)) { mutableListOf() }.add(core)
        }

        val result = mutableListOf<UIMessage>()
        for ((baseId, group) in groups) {
            val first = group.first()
            if (first.text.startsWith(SUMMARY_HEADER) || baseId.startsWith(SUMMARY_ID_PREFIX)) {
                result += UIMessage(
                    id = parseUuidOrRandom(baseId),
                    role = MessageRole.SYSTEM,
                    parts = listOf(UIMessagePart.Text(first.text)),
                )
                continue
            }

            val original = projection.originalParts[baseId]
            val parts = if (original != null && original.any { it is UIMessagePart.Image || it is UIMessagePart.Video || it is UIMessagePart.Audio || it is UIMessagePart.Document }) {
                rebuildWithOriginalMedia(original, group)
            } else {
                rebuildFromCores(group)
            }
            if (parts.isEmpty()) continue

            result += UIMessage(
                id = parseUuidOrRandom(baseId),
                role = first.role.toMessageRole(),
                parts = parts,
            )
        }
        return result
    }

    private fun rebuildWithOriginalMedia(
        original: List<UIMessagePart>,
        group: List<AcpCoreMessage>,
    ): List<UIMessagePart> {
        val textCores = ArrayDeque(group.filter { it.contentType == AcpContentType.TEXT && !it.hasMedia })
        val reasoningCores = group.filter { it.contentType == AcpContentType.REASONING }.toMutableList()
        val toolCores = group.filter { it.contentType == AcpContentType.TOOL_CALL || it.contentType == AcpContentType.TOOL_RESULT }

        return original.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    val core = textCores.removeFirstOrNull()
                    if (core == null) null else UIMessagePart.Text(core.text, part.metadata)
                }

                is UIMessagePart.Reasoning -> {
                    val core = reasoningCores.removeFirstOrNull()
                    if (core == null) null else UIMessagePart.Reasoning(
                        reasoning = core.text,
                        metadata = part.metadata,
                        reasoningType = part.reasoningType,
                    )
                }

                is UIMessagePart.Tool -> {
                    val call = toolCores.firstOrNull { it.toolCallId == part.toolCallId && it.contentType == AcpContentType.TOOL_CALL }
                    val res = toolCores.firstOrNull { it.toolCallId == part.toolCallId && it.contentType == AcpContentType.TOOL_RESULT }
                    if (call == null) {
                        null
                    } else {
                        part.copy(
                            input = call.text,
                            output = res?.text?.takeIf { it.isNotEmpty() }?.let { listOf(UIMessagePart.Text(it)) }
                                ?: emptyList(),
                        )
                    }
                }

                else -> part
            }
        }
    }

    private fun rebuildFromCores(group: List<AcpCoreMessage>): List<UIMessagePart> {
        val parts = mutableListOf<UIMessagePart>()
        val results = group
            .filter { it.contentType == AcpContentType.TOOL_RESULT }
            .associateBy { it.toolCallId }

        for (core in group) {
            when (core.contentType) {
                AcpContentType.TEXT -> parts += UIMessagePart.Text(core.text)
                AcpContentType.REASONING -> parts += UIMessagePart.Reasoning(reasoning = core.text)
                AcpContentType.TOOL_CALL -> {
                    val result = results[core.toolCallId]
                    parts += UIMessagePart.Tool(
                        toolCallId = core.toolCallId.orEmpty(),
                        toolName = core.toolName.orEmpty(),
                        input = core.text,
                        output = result?.text?.takeIf { it.isNotEmpty() }?.let { listOf(UIMessagePart.Text(it)) }
                            ?: emptyList(),
                    )
                }

                AcpContentType.TOOL_RESULT -> Unit
            }
        }
        return parts
    }

    private fun UIMessagePart.toPlainText(): String = when (this) {
        is UIMessagePart.Text -> text
        is UIMessagePart.Reasoning -> reasoning
        is UIMessagePart.Image -> "[image]"
        is UIMessagePart.Video -> "[video]"
        is UIMessagePart.Audio -> "[audio]"
        is UIMessagePart.Document -> "[document:$fileName]"
        is UIMessagePart.Tool -> output.joinToString("\n") { it.toPlainText() }
        is UIMessagePart.ServerTool -> output?.toString().orEmpty()
        is UIMessagePart.ToolResult -> content.toString()
        is UIMessagePart.ToolCall -> arguments
        else -> ""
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

    private fun parseUuidOrRandom(raw: String): Uuid =
        runCatching { Uuid.parse(raw) }.getOrNull() ?: Uuid.random()

    private const val SUMMARY_HEADER = "[Compressed conversation section]"
    private const val SUMMARY_ID_PREFIX = "acp_summary_"
}
