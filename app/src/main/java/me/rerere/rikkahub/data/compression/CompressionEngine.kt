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
 * - 压缩工具自身的调用消息不压（ctx_*）；acp_rule 也硬保护。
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

    data class CompressRange(val startIndex: Int, val endIndex: Int, val tokens: Int)

    /**
     * 选最老的可压缩区间：跳过已压缩块、最近工作集、最后 USER、ctx_* 调用。
     * 从最老开始累计，直到够 [desiredTokens]（或碰到保护边界），最多 [maxRanges] 段。
     */
    fun selectRanges(
        conversationId: Uuid,
        messages: List<UIMessage>,
        desiredTokens: Int,
        keepRecentMessages: Int = DEFAULT_KEEP_RECENT_MESSAGES,
        keepRecentTokens: Int = DEFAULT_KEEP_RECENT_TOKENS,
        maxRanges: Int = 2,
        maxRangeTokens: Int = 40_000,
    ): List<CompressRange> {
        if (messages.isEmpty()) return emptyList()
        val indexById = messages.withIndex().associate { it.value.id to it.index }
        val covered = BooleanArray(messages.size)
        store.load(conversationId).activeBlocks().forEach { block ->
            val start = indexById[block.startMessageId] ?: return@forEach
            val end = indexById[block.endMessageId] ?: return@forEach
            for (i in start..end) covered[i] = true
        }

        val protectedFrom = protectedFromIndex(messages, keepRecentMessages, keepRecentTokens)
        val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
        val result = mutableListOf<CompressRange>()
        var cursor = 0
        while (cursor < protectedFrom && result.size < maxRanges) {
            if (covered[cursor] || cursor == lastUser) {
                cursor++
                continue
            }
            var end = cursor
            var tokens = 0
            while (end < protectedFrom) {
                if (covered[end] || end == lastUser || containsCompressionToolCall(messages, end, end)) break
                tokens += TokenEstimator.estimateMessages(listOf(messages[end]))
                // 单段别超过摘要模型的输入预算；不够就多段
                if (tokens >= desiredTokens || tokens >= maxRangeTokens) break
                end++
            }
            if (end > cursor) {
                result += CompressRange(cursor, end, tokens)
                cursor = end + 1
            } else {
                cursor++
            }
        }
        return result
    }

    /**
     * 写入一个压缩块。区间必须是当前消息里的连续段，且不能和活跃块重叠。
     */
    fun addBlock(
        conversationId: Uuid,
        messages: List<UIMessage>,
        range: CompressRange,
        summary: String,
        topic: String,
    ): CompressionBlock? {
        if (range.startIndex !in messages.indices || range.endIndex !in messages.indices) return null
        if (range.startIndex > range.endIndex) return null
        val state = store.load(conversationId)
        val indexById = messages.withIndex().associate { it.value.id to it.index }
        val overlaps = state.activeBlocks().any { block ->
            val start = indexById[block.startMessageId] ?: return@any false
            val end = indexById[block.endMessageId] ?: return@any false
            start <= range.endIndex && end >= range.startIndex
        }
        if (overlaps) return null

        val nextNumber = (state.blocks.mapNotNull { it.id.removePrefix("b").toIntOrNull() }.maxOrNull() ?: 0) + 1
        val block = CompressionBlock(
            id = "b$nextNumber",
            startMessageId = messages[range.startIndex].id,
            endMessageId = messages[range.endIndex].id,
            startIndex = range.startIndex,
            endIndex = range.endIndex,
            topic = topic,
            summary = AcpAdapter.stripAcpTags(summary),
            originalTokens = range.tokens,
            summaryTokens = TokenEstimator.estimateText(summary),
            sourceCount = range.endIndex - range.startIndex + 1,
            createdAt = System.currentTimeMillis(),
        )
        store.update(conversationId) { it.copy(blocks = it.blocks + block) }
        return block
    }

    /**
     * 紧急兜底：95% 仍压不下去时，只改发送视图，从最老开始丢消息。
     * 保留最后一条 USER 和最后 [keepTail] 条；原始会话不动。
     */
    fun emergencyTrim(
        messages: List<UIMessage>,
        maxTokens: Int,
        keepTail: Int = 4,
    ): List<UIMessage> {
        if (maxTokens <= 0 || messages.isEmpty()) return messages
        var total = TokenEstimator.estimateMessages(messages)
        if (total <= maxTokens) return messages
        val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
        val keepFrom = maxOf(0, messages.size - keepTail, if (lastUser >= 0) lastUser else 0)
        val dropped = BooleanArray(messages.size)
        var index = 0
        while (index < keepFrom && total > maxTokens) {
            // acp_rule 硬保护：紧急裁剪也不能丢
            if (!containsCompressionToolCall(messages, index, index)) {
                total -= TokenEstimator.estimateMessages(listOf(messages[index]))
                dropped[index] = true
            }
            index++
        }
        if (dropped.none { it }) return messages
        return messages.filterIndexed { i, _ -> !dropped[i] }
    }

    /** 区间是否允许被压：在界内、不碰保护窗、不含最后 USER / ctx_* 调用、不与活跃块重叠。 */
    fun canCompress(
        conversationId: Uuid,
        messages: List<UIMessage>,
        start: Int,
        end: Int,
        keepRecentMessages: Int = DEFAULT_KEEP_RECENT_MESSAGES,
        keepRecentTokens: Int = DEFAULT_KEEP_RECENT_TOKENS,
    ): Boolean {
        if (start !in messages.indices || end !in messages.indices || start > end) return false
        val protectedFrom = protectedFromIndex(messages, keepRecentMessages, keepRecentTokens)
        if (end >= protectedFrom) return false
        val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
        if (lastUser in start..end) return false
        if (containsCompressionToolCall(messages, start, end)) return false
        val indexById = messages.withIndex().associate { it.value.id to it.index }
        return store.load(conversationId).activeBlocks().none { block ->
            val blockStart = indexById[block.startMessageId] ?: return@none false
            val blockEnd = indexById[block.endMessageId] ?: return@none false
            blockStart <= end && blockEnd >= start
        }
    }

    /** 解压 = 标记失效，块本身保留。 */
    fun deactivateBlock(conversationId: Uuid, blockId: String): CompressionBlock? {
        var changed: CompressionBlock? = null
        store.update(conversationId) { state ->
            state.copy(
                blocks = state.blocks.map { block ->
                    if (block.id == blockId && block.active) {
                        block.copy(active = false).also { changed = it }
                    } else {
                        block
                    }
                }
            )
        }
        return changed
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
    ): Boolean = (start..end.coerceAtMost(messages.lastIndex)).any { index ->
        messages[index].parts.any { part ->
            part is UIMessagePart.Tool &&
                (part.toolName.startsWith("ctx_") || part.toolName == RULE_TOOL_NAME)
        }
    }

    // ---- 持久规则（acp_rule）----

    data class RuleAddResult(val rule: RuleRecord? = null, val error: String? = null)

    fun listRules(conversationId: Uuid): List<RuleRecord> = store.load(conversationId).rules

    /** 记录一条规则；校验与 acp-kernel 一致：trim 后非空、≤300 字、不重复、最多 50 条。 */
    fun addRule(conversationId: Uuid, text: String): RuleAddResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return RuleAddResult(error = "rule text is empty — provide the reminder to record.")
        }
        if (trimmed.length > MAX_RULE_CHARS) {
            return RuleAddResult(
                error = "${trimmed.length} chars exceeds the $MAX_RULE_CHARS-char limit — keep rules short and principle-level."
            )
        }
        val state = store.load(conversationId)
        val duplicate = state.rules.firstOrNull { it.text == trimmed }
        if (duplicate != null) {
            return RuleAddResult(error = "identical rule already exists (${duplicate.id}) — no change.")
        }
        if (state.rules.size >= MAX_RULES) {
            return RuleAddResult(error = "rule limit reached ($MAX_RULES) — remove or clear outdated rules first.")
        }
        val highest = state.rules.mapNotNull { rule ->
            RULE_ID_PATTERN.find(rule.id)?.groupValues?.get(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        val next = maxOf(state.nextRuleId, highest + 1)
        val rule = RuleRecord(id = "rule$next", text = trimmed)
        store.update(conversationId) { it.copy(rules = it.rules + rule, nextRuleId = next + 1) }
        return RuleAddResult(rule = rule)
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
        const val RULE_TOOL_NAME = "acp_rule"
        const val MAX_RULES = 50
        const val MAX_RULE_CHARS = 300
        private val RULE_ID_PATTERN = Regex("^rule(\\d+)$")
    }
}
