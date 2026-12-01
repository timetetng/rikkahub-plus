package me.rerere.rikkahub.data.compression

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * 非破坏性压缩视图。
 *
 * `Conversation.currentMessages` 永远不删：每次生成前，把活跃 block 覆盖的
 * 消息区间替换成一条 USER 摘要消息，再交给 `limitContext` 裁剪。
 *
 * 保护规则（第一版）：
 * - 最后一条 USER 消息永远不压；
 * - 最近 [DEFAULT_KEEP_RECENT_MESSAGES] 条 / [DEFAULT_KEEP_RECENT_TOKENS] tokens 不压；
 * - 压缩工具自身的调用消息不压（P1 的 ctx_*，这里先留好判断）。
 */
class CompressionEngine(
    private val store: CompressionStore,
) {
    fun loadState(conversationId: Uuid): CompressionState = store.load(conversationId)

    fun applyView(
        conversationId: Uuid?,
        messages: List<UIMessage>,
        keepRecentMessages: Int = DEFAULT_KEEP_RECENT_MESSAGES,
        keepRecentTokens: Int = DEFAULT_KEEP_RECENT_TOKENS,
    ): List<UIMessage> {
        if (conversationId == null || messages.isEmpty()) return messages

        val blocks = store.load(conversationId).activeBlocks()
        if (blocks.isEmpty()) return messages

        val indexById = HashMap<Uuid, Int>(messages.size)
        messages.forEachIndexed { index, message -> indexById[message.id] = index }
        val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
        val protectedFrom = protectedFromIndex(messages, keepRecentMessages, keepRecentTokens)

        val usable = mutableListOf<CompressionBlock>()
        var lastEnd = -1
        blocks
            .filter { indexById.containsKey(it.startMessageId) && indexById.containsKey(it.endMessageId) }
            .sortedBy { indexById.getValue(it.startMessageId) }
            .forEach { block ->
                val start = indexById.getValue(block.startMessageId)
                val end = indexById.getValue(block.endMessageId)
                if (start > end) return@forEach
                if (start <= lastEnd) return@forEach              // 和上一个块重叠：跳过
                if (end >= protectedFrom) return@forEach          // 碰到最近工作集
                if (lastUserIndex in start..end) return@forEach   // 含最后一条 USER
                if (containsCompressionToolCall(messages, start, end)) return@forEach
                usable += block
                lastEnd = end
            }
        if (usable.isEmpty()) return messages

        val blockByStart = usable.associateBy { indexById.getValue(it.startMessageId) }
        val view = ArrayList<UIMessage>(messages.size)
        var index = 0
        while (index < messages.size) {
            val block = blockByStart[index]
            if (block == null) {
                view += messages[index]
                index++
            } else {
                val end = indexById.getValue(block.endMessageId)
                view += summaryMessage(block, messages[end])
                index = end + 1
            }
        }
        return view
    }

    /** 当前视图相对原始消息省下的 token 数（无效块不算）。 */
    fun savedTokens(conversationId: Uuid): Int =
        store.load(conversationId).activeBlocks().sumOf { it.savingsTokens }

    private fun protectedFromIndex(
        messages: List<UIMessage>,
        keepRecentMessages: Int,
        keepRecentTokens: Int,
    ): Int {
        val byCount = (messages.size - keepRecentMessages).coerceAtLeast(0)
        var tokens = 0
        var index = messages.lastIndex
        while (index >= 0 && tokens < keepRecentTokens) {
            tokens += TokenEstimator.estimateMessages(listOf(messages[index]))
            index--
        }
        val byTokens = (index + 1).coerceAtLeast(0)
        // 两者都保护 → 取更靠前的起点（保护更多）
        return minOf(byCount, byTokens)
    }

    private fun containsCompressionToolCall(
        messages: List<UIMessage>,
        start: Int,
        end: Int,
    ): Boolean = (start..end).any { index ->
        messages[index].parts.any { part ->
            part is UIMessagePart.Tool && part.toolName.startsWith("ctx_")
        }
    }

    private fun summaryMessage(block: CompressionBlock, last: UIMessage): UIMessage = UIMessage(
        role = MessageRole.USER,
        parts = listOf(
            UIMessagePart.Text(
                buildString {
                    append("[Compressed history ${block.id} · T${block.tier} · ")
                    append("${block.sourceCount} messages · ")
                    append(formatTokens(block.originalTokens)).append(" → ")
                    append(formatTokens(block.summaryTokens)).append(" tokens]")
                    append('\n')
                    if (block.topic.isNotBlank()) {
                        append("主题：").append(block.topic).append('\n')
                    }
                    append(block.summary)
                }
            )
        ),
        createdAt = last.createdAt,
        finishedAt = last.finishedAt,
    )

    private fun formatTokens(tokens: Int): String = when {
        tokens >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", tokens / 1000.0)
        else -> tokens.toString()
    }

    companion object {
        const val DEFAULT_KEEP_RECENT_MESSAGES = 20
        const val DEFAULT_KEEP_RECENT_TOKENS = 20_000
    }
}
