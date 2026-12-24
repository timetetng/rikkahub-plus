package me.rerere.rikkahub.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.contextTokensFromUsage
import me.rerere.rikkahub.data.compression.AcpRuntime
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid

/**
 * 插件只读会话信息：会话摘要、消息摘要分页、单条消息详情。
 * 只使用现有数据（不触发生成或 ACP pipeline）；媒体 data: URL 不在详情里重复展开。
 */
class PluginSessionService(
    private val conversationRepository: ConversationRepository,
    private val acpRuntime: AcpRuntime,
    private val settingsStore: SettingsStore,
) {
    suspend fun summaryJson(conversationId: Uuid): String {
        val conversation = loadConversation(conversationId)
        return sessionSummary(conversation).toString()
    }

    suspend fun messagesJson(conversationId: Uuid, offset: Int, limit: Int): String {
        val conversation = loadConversation(conversationId)
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, MAX_PAGE_SIZE)
        val selected = conversation.messageNodes.mapNotNull { node ->
            node.messages.getOrNull(node.selectIndex)?.let { message -> node.id to message }
        }
        val page = selected.drop(safeOffset).take(safeLimit)
        val messages = buildJsonArray {
            page.forEachIndexed { index, (nodeId, message) ->
                add(messageSummary(message, nodeId, safeOffset + index))
            }
        }
        val nextOffset = safeOffset + page.size
        val hasMore = nextOffset < selected.size
        return buildJsonObject {
            put("conversationId", conversation.id.toString())
            put("total", selected.size)
            put("offset", safeOffset)
            put("limit", safeLimit)
            put("hasMore", hasMore)
            if (hasMore) put("nextOffset", nextOffset) else put("nextOffset", JsonNull)
            put("messages", messages)
        }.toString()
    }

    suspend fun messageJson(conversationId: Uuid, messageId: Uuid): String {
        val conversation = loadConversation(conversationId)
        val node = conversation.messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }
            ?: throw IllegalArgumentException("message not found: $messageId")
        val message = node.messages.first { it.id == messageId }
        val selected = node.messages.getOrNull(node.selectIndex)?.id == messageId
        return buildJsonObject {
            put("conversationId", conversation.id.toString())
            put("nodeId", node.id.toString())
            put("id", message.id.toString())
            put("role", message.role.name.lowercase())
            put("selected", selected)
            put("createdAt", message.createdAt.toString())
            putNullableString("finishedAt", message.finishedAt?.toString())
            putNullableString("modelId", message.modelId?.toString())
            put("model", modelJson(conversation, message.modelId) ?: JsonNull)
            put("usage", message.usage?.let(::usageJson) ?: JsonNull)
            put("partCount", message.parts.size)
            put("parts", buildJsonArray { message.parts.forEach { add(partJson(it)) } })
        }.toString()
    }

    private suspend fun loadConversation(conversationId: Uuid): Conversation {
        return conversationRepository.getConversationById(conversationId)
            ?: throw IllegalArgumentException("conversation not found: $conversationId")
    }

    private fun sessionSummary(conversation: Conversation): JsonObject {
        val settings = settingsStore.settingsFlow.value
        val selected = conversation.messageNodes.mapNotNull { node -> node.messages.getOrNull(node.selectIndex) }
        val assistant = settings.getAssistantById(conversation.assistantId)
        val acpState = acpRuntime.loadState(conversation.id)
        val activeBlocks = acpState.activeBlocks()
        val acp = buildJsonObject {
            put("enabled", settings.contextCompressionEnabled)
            put("windowTokens", settings.contextWindowTokens)
            put("activeBlocks", activeBlocks.size)
            put("totalBlocks", acpState.blocks.size)
            put("compressedTokens", activeBlocks.sumOf { it.compressedTokens })
            put("compressionCount", acpState.stats.compressionCount)
            put("tokensCompressed", acpState.stats.tokensCompressed)
            put("rules", acpState.rules.size)
            put("turn", acpState.turn)
        }
        val last = selected.lastOrNull()
        return buildJsonObject {
            put("id", conversation.id.toString())
            put("title", conversation.title)
            put("assistantId", conversation.assistantId.toString())
            put("assistantName", assistant?.name ?: "")
            put("createdAt", conversation.createAt.toString())
            put("updatedAt", conversation.updateAt.toString())
            put("pinned", conversation.isPinned)
            put("messageCount", selected.size)
            put("nodeCount", conversation.messageNodes.size)
            putNullableString("lastMessageId", last?.id?.toString())
            putNullableString("lastMessageRole", last?.role?.name?.lowercase())
            putNullableString("lastMessageAt", last?.createdAt?.toString())
            put("usage", aggregateUsage(selected) ?: JsonNull)
            put("model", modelJson(conversation, last?.modelId) ?: JsonNull)
            put("acp", acp)
        }
    }

    private fun messageSummary(message: UIMessage, nodeId: Uuid, index: Int): JsonObject {
        val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
        return buildJsonObject {
            put("id", message.id.toString())
            put("nodeId", nodeId.toString())
            put("index", index)
            put("role", message.role.name.lowercase())
            put("createdAt", message.createdAt.toString())
            putNullableString("finishedAt", message.finishedAt?.toString())
            putNullableString("modelId", message.modelId?.toString())
            put("usage", message.usage?.let(::usageJson) ?: JsonNull)
            put("partCount", message.parts.size)
            put("partTypes", JsonArray(message.parts.map(::partType).distinct().map { JsonPrimitive(it) }))
            put("toolNames", JsonArray(message.parts.mapNotNull(::toolName).distinct().map { JsonPrimitive(it) }))
            put("textLength", text.length)
            put("preview", if (text.length > PREVIEW_MAX_CHARS) text.take(PREVIEW_MAX_CHARS) else text)
        }
    }

    private fun aggregateUsage(messages: List<UIMessage>): JsonObject? {
        var prompt = 0
        var completion = 0
        var cached = 0
        var total = 0
        var calls = 0
        var any = false
        for (message in messages) {
            val usage = message.usage ?: continue
            any = true
            prompt += usage.promptTokens
            completion += usage.completionTokens
            cached += usage.cachedTokens
            total += usage.totalTokens
            calls += maxOf(usage.calls, 1)
        }
        if (!any) return null
        return buildJsonObject {
            put("promptTokens", prompt)
            put("completionTokens", completion)
            put("cachedTokens", cached)
            put("totalTokens", total)
            put("contextTokens", messages.contextTokensFromUsage() ?: 0)
            put("calls", calls)
        }
    }

    private fun usageJson(usage: TokenUsage): JsonObject = buildJsonObject {
        put("promptTokens", usage.promptTokens)
        put("completionTokens", usage.completionTokens)
        put("cachedTokens", usage.cachedTokens)
        put("totalTokens", usage.totalTokens)
        put("contextTokens", usage.contextTokens)
        put("calls", usage.calls)
    }

    private fun modelJson(conversation: Conversation, messageModelId: Uuid?): JsonObject? {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId)
        val resolvedId = messageModelId ?: assistant?.chatModelId ?: settings.chatModelId
        val model = settings.findModelById(resolvedId, fallback = settings.chatModelId) ?: return null
        val provider = model.findProvider(settings.providers)
        return buildJsonObject {
            put("id", model.id.toString())
            put("modelId", model.modelId)
            put("displayName", model.displayName)
            put("type", model.type.name.lowercase())
            if (provider != null) {
                put("providerId", provider.id.toString())
                put("providerName", provider.name)
            } else {
                put("providerId", JsonNull)
                put("providerName", JsonNull)
            }
        }
    }

    private fun partType(part: UIMessagePart): String = when (part) {
        is UIMessagePart.Text -> "text"
        is UIMessagePart.Image -> "image"
        is UIMessagePart.Video -> "video"
        is UIMessagePart.Audio -> "audio"
        is UIMessagePart.Document -> "document"
        is UIMessagePart.Reasoning -> "reasoning"
        is UIMessagePart.Tool -> "tool"
        is UIMessagePart.ServerTool -> "serverTool"
        is UIMessagePart.ToolCall -> "toolCall"
        is UIMessagePart.ToolResult -> "toolResult"
        UIMessagePart.Search -> "search"
    }

    private fun toolName(part: UIMessagePart): String? = when (part) {
        is UIMessagePart.Tool -> part.toolName
        is UIMessagePart.ServerTool -> part.toolName
        is UIMessagePart.ToolCall -> part.toolName
        is UIMessagePart.ToolResult -> part.toolName
        else -> null
    }

    @Suppress("DEPRECATION")
    private fun partJson(part: UIMessagePart): JsonObject = when (part) {
        is UIMessagePart.Text -> buildJsonObject {
            put("type", "text")
            put("text", part.text)
        }

        is UIMessagePart.Image -> buildJsonObject {
            put("type", "image")
            putMediaUrl(part.url)
            part.metadata?.let { put("metadata", it) }
        }

        is UIMessagePart.Video -> buildJsonObject {
            put("type", "video")
            putMediaUrl(part.url)
            part.metadata?.let { put("metadata", it) }
        }

        is UIMessagePart.Audio -> buildJsonObject {
            put("type", "audio")
            putMediaUrl(part.url)
            part.metadata?.let { put("metadata", it) }
        }

        is UIMessagePart.Document -> buildJsonObject {
            put("type", "document")
            putMediaUrl(part.url)
            put("fileName", part.fileName)
            put("mime", part.mime)
            part.metadata?.let { put("metadata", it) }
        }

        is UIMessagePart.Reasoning -> buildJsonObject {
            put("type", "reasoning")
            put("reasoning", part.reasoning)
            put("createdAt", part.createdAt.toString())
            putNullableString("finishedAt", part.finishedAt?.toString())
            put("reasoningType", part.reasoningType.name.lowercase())
            part.metadata?.let { put("metadata", it) }
        }

        UIMessagePart.Search -> buildJsonObject { put("type", "search") }

        is UIMessagePart.ToolCall -> buildJsonObject {
            put("type", "toolCall")
            put("toolCallId", part.toolCallId)
            put("toolName", part.toolName)
            put("arguments", part.arguments)
            put("approvalState", approvalStateName(part.approvalState))
        }

        is UIMessagePart.ToolResult -> buildJsonObject {
            put("type", "toolResult")
            put("toolCallId", part.toolCallId)
            put("toolName", part.toolName)
            put("arguments", part.arguments)
            put("content", part.content)
        }

        is UIMessagePart.ServerTool -> buildJsonObject {
            put("type", "serverTool")
            put("toolCallId", part.toolCallId)
            put("toolName", part.toolName)
            put("status", part.status.name.lowercase())
            part.input?.let { put("input", it) }
            part.output?.let { put("output", it) }
            part.metadata?.let { put("metadata", it) }
        }

        is UIMessagePart.Tool -> buildJsonObject {
            put("type", "tool")
            put("toolCallId", part.toolCallId)
            put("toolName", part.toolName)
            put("input", part.input)
            put("approvalState", approvalStateName(part.approvalState))
            put("output", buildJsonArray { part.output.forEach { add(partJson(it)) } })
            part.metadata?.let { put("metadata", it) }
        }
    }

    private fun JsonObjectBuilder.putMediaUrl(url: String) {
        if (url.startsWith("data:", ignoreCase = true)) {
            put("dataUrl", true)
            put("urlLength", url.length)
        } else {
            put("url", url)
        }
    }

    private fun approvalStateName(state: me.rerere.ai.ui.ToolApprovalState): String = when (state) {
        me.rerere.ai.ui.ToolApprovalState.Auto -> "auto"
        me.rerere.ai.ui.ToolApprovalState.Pending -> "pending"
        me.rerere.ai.ui.ToolApprovalState.Approved -> "approved"
        is me.rerere.ai.ui.ToolApprovalState.Denied -> "denied"
        is me.rerere.ai.ui.ToolApprovalState.Answered -> "answered"
    }

    private fun JsonObjectBuilder.putNullableString(key: String, value: String?) {
        put(key, if (value == null) JsonNull else JsonPrimitive(value))
    }

    private companion object {
        const val PREVIEW_MAX_CHARS = 200
        const val MAX_PAGE_SIZE = 200
    }
}
