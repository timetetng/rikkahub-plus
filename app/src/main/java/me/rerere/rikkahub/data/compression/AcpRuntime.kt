package me.rerere.rikkahub.data.compression

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.contextTokensFromUsage
import me.rerere.rikkahub.acp.core.AcpConfig
import me.rerere.rikkahub.acp.core.AcpContentType
import me.rerere.rikkahub.acp.core.AcpPipeline
import me.rerere.rikkahub.acp.core.AcpRuleRecord
import me.rerere.rikkahub.acp.core.AcpState
import me.rerere.rikkahub.acp.core.AcpTokenizer

/** ACP 在 App 侧的运行时：负责投影、管线、状态落盘。 */
class AcpRuntime(
    private val store: AcpStore,
    private val pipeline: AcpPipeline = AcpPipeline(),
) {
    data class ProcessResult(
        val messages: List<UIMessage>,
        val state: AcpState,
        val nudge: AcpPipeline.Nudge? = null,
        val terminalEscape: String? = null,
    )

    fun loadState(conversationId: Uuid): AcpState = store.load(conversationId)

    /** UI 上下文仪表用：无真实 usage 时，用 ACP prune/hide 后的视图做估算。 */
    fun estimateContextTokens(
        conversationId: Uuid,
        messages: List<UIMessage>,
        config: AcpConfig,
    ): Int = pipeline.estimateVisibleTokens(AcpAdapter.toCores(messages), store.load(conversationId))

    fun process(conversationId: Uuid, messages: List<UIMessage>, config: AcpConfig): ProcessResult {
        val state = store.load(conversationId)
        val cores = AcpAdapter.toCores(messages)
        // usage 按 prune 后的视图算；再和 UI 共享的真实 usage 取大值，
        // 这样 nudge 显示的数字与界面上下文仪表一致（界面读最后一次 assistant usage.contextTokens）
        val estimatedTokens = pipeline.estimateVisibleTokens(cores, state)
        val effectiveTokens = messages.contextTokensFromUsage() ?: estimatedTokens
        val result = pipeline.processTurn(
            AcpPipeline.ProcessTurnInput(
                messages = cores,
                state = state,
                config = config,
                tokenCount = effectiveTokens,
                renderTags = AcpPipeline.RenderStrategy.ALL,
            )
        )
        store.save(conversationId, result.state)
        return ProcessResult(
            messages = AcpAdapter.toUi(result.messages),
            state = result.state,
            nudge = result.nudge,
            terminalEscape = result.terminalEscape,
        )
    }

    fun applyCompression(
        conversationId: Uuid,
        messages: List<UIMessage>,
        config: AcpConfig,
        ranges: List<AcpPipeline.RangeSpec>,
    ): AcpPipeline.ApplyResult {
        val state = store.load(conversationId)
        val cores = AcpAdapter.toCores(messages)
        // 对齐 pi：block 记录创建它的 compress toolCallId，hide-compress-calls 才能保留 active 块的调用
        val currentCallId = cores.asReversed().firstOrNull {
            it.toolName == "compress" && it.contentType == AcpContentType.TOOL_CALL && it.toolCallId != null
        }?.toolCallId
        val boundRanges = ranges.map { spec ->
            if (spec.compressCallId == null) spec.copy(compressCallId = currentCallId) else spec
        }
        val result = pipeline.applyCompression(cores, state, config, boundRanges)
        store.save(conversationId, result.state)
        return result
    }

    fun decompress(conversationId: Uuid, blockIds: List<String>): List<String> {
        val state = store.load(conversationId)
        val found = blockIds.mapNotNull { state.blockById(it) }
        val updated = state.copy(
            blocks = state.blocks.map { block ->
                if (block.blockId in blockIds) block.copy(active = false) else block
            }
        )
        store.save(conversationId, updated)
        return found.map { it.blockId }
    }

    fun addRule(conversationId: Uuid, text: String): Result<AcpRuleRecord> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("rule text is empty"))
        if (trimmed.length > MAX_RULE_CHARS) {
            return Result.failure(IllegalArgumentException("rule exceeds $MAX_RULE_CHARS chars"))
        }
        val state = store.load(conversationId)
        if (state.rules.any { it.text == trimmed }) {
            return Result.failure(IllegalArgumentException("identical rule already exists"))
        }
        if (state.rules.size >= MAX_RULES) {
            return Result.failure(IllegalArgumentException("rule limit reached ($MAX_RULES)"))
        }
        val rule = AcpRuleRecord(id = "rule${state.nextRuleId}", text = trimmed)
        store.save(
            conversationId,
            state.copy(rules = state.rules + rule, nextRuleId = state.nextRuleId + 1),
        )
        return Result.success(rule)
    }

    fun rules(conversationId: Uuid): List<AcpRuleRecord> = store.load(conversationId).rules

    fun status(conversationId: Uuid, messages: List<UIMessage>, config: AcpConfig): String {
        val initial = store.load(conversationId)
        val cores = AcpAdapter.toCores(messages)
        val state = pipeline.reconcileLiveIds(initial, cores.map { it.id }.toSet())
        if (state !== initial) store.save(conversationId, state)
        val estimated = pipeline.estimateVisibleTokens(cores, state)
        val used = messages.contextTokensFromUsage() ?: estimated
        val blocks = state.activeBlocks()
        val saved = blocks.sumOf { it.compressedTokens }
        return buildString {
            append("used≈").append(used).append(" / ").append(config.modelContextLimit)
            append(" (").append(used * 100 / config.modelContextLimit.coerceAtLeast(1)).append("%)\n")
            append("blocks=").append(blocks.size).append(" saved≈").append(saved).append('\n')
            blocks.forEach { block ->
                append(block.blockId).append(" T").append(block.tier)
                append(" ").append(block.effectiveMessageIds.size).append(" msgs")
                if (block.topic.isNotBlank()) append(" · ").append(block.topic)
                append('\n')
            }
            if (state.rules.isNotEmpty()) {
                append("rules:\n")
                state.rules.forEach { append("- ").append(it.id).append(": ").append(it.text).append('\n') }
            }
        }
    }

    fun search(
        conversationId: Uuid,
        messages: List<UIMessage>,
        query: String,
        limit: Int = 20,
    ): String {
        val needle = query.trim()
        if (needle.isEmpty()) return "query is empty"
        val state = store.load(conversationId)
        val cores = AcpAdapter.toCores(messages)
        val hits = cores.withIndex().filter { (_, core) ->
            core.text.contains(needle, ignoreCase = true)
        }.take(limit)
        if (hits.isEmpty()) return "no matches for \"$needle\""
        return hits.joinToString("\n") { (index, core) ->
            val ref = state.messageRefs.byRaw[core.id] ?: "m?"
            val snippet = core.text.replace('\n', ' ').take(160)
            "$ref [${core.role.name.lowercase()}] $snippet"
        }
    }

    companion object {
        const val MAX_RULE_CHARS = 300
        const val MAX_RULES = 50

        fun nudgeText(nudge: AcpPipeline.Nudge?, terminalEscape: String?): String? {
            if (nudge == null || (!nudge.shouldInject && terminalEscape == null)) return null
            return buildString {
                append("[ACP context] usage=")
                append((nudge.contextUsage * 100).toInt()).append("%")
                if (nudge.contextLimit > 0) {
                    append(" (").append(nudge.contextTokens).append("/").append(nudge.contextLimit).append(")")
                }
                if (nudge.tier != null) append(" tier=").append(nudge.tier)
                append('\n')
                if (nudge.compressibleRanges.isNotEmpty()) {
                    append("compressible ranges: ")
                    append(nudge.compressibleRanges.take(16).joinToString(", ") { "${it.startRef}..${it.endRef}" })
                    append('\n')
                    append("Call compress ONCE with ALL ranges in content[]; never split them across multiple calls. ")
                    append("Write detailed summaries (target 2000-4000 tokens each): timeline, decisions, facts, code paths, errors, open tasks.\n")
                }
                if (nudge.tierTargetBlocks.isNotEmpty()) {
                    append("tier targets: ")
                    append(nudge.tierTargetBlocks.joinToString(", ") { it.blockId })
                    append('\n')
                }
                append("Use compress/decompress/search_context/acp_status as needed.")
                if (terminalEscape != null) append("\nterminal escape: ").append(terminalEscape)
            }
        }
    }
}
