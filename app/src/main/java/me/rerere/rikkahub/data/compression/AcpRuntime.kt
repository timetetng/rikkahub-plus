package me.rerere.rikkahub.data.compression

import kotlin.uuid.Uuid
import me.rerere.rikkahub.BuildConfig
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.contextTokensFromUsage
import me.rerere.rikkahub.acp.core.AcpConfig
import me.rerere.rikkahub.acp.core.AcpContentType
import me.rerere.rikkahub.acp.core.AcpPipeline
import me.rerere.rikkahub.acp.core.AcpNudgeState
import me.rerere.rikkahub.acp.core.AcpRefMap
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

    /**
     * 分叉会话：把源会话的 ACP 状态（blocks / refs / rules）带到新会话。
     *
     * 只保留完全落在分叉点之前的块——跨过分叉点的块，摘要里含分叉点之后的内容。
     * refs 沿用原编号，后续分配不会和旧块撞号；tokenSnapshot / nudge 归属旧视图，不复制。
     */
    fun copyStateForFork(sourceId: Uuid, targetId: Uuid, messages: List<UIMessage>) {
        val state = store.load(sourceId)
        val liveIds = AcpAdapter.toCores(messages).map { it.id }.toSet()
        val blocks = state.blocks
            .filter { block -> block.effectiveMessageIds.isNotEmpty() && block.effectiveMessageIds.all { it in liveIds } }
            .let { kept ->
                // 高层块依赖低层块：被丢掉的下层块不能留着空引用
                val keptIds = kept.map { it.blockId }.toSet()
                kept.filter { block -> block.directBlockIds.all { it in keptIds } }
            }
        if (blocks.isEmpty() && state.rules.isEmpty()) return
        // refs 只留新会话里还活着的消息；编号继续沿用，后续分配不会和旧块撞号
        val byRaw = state.messageRefs.byRaw.filterKeys { it in liveIds }
        val byRef = state.messageRefs.byRef.filterValues { it in liveIds }
        store.save(
            targetId,
            state.copy(
                blocks = blocks,
                messageRefs = AcpRefMap(byRaw = byRaw, byRef = byRef),
                tokenSnapshot = emptyMap(),
                nudge = AcpNudgeState(),
                terminalStreak = 0,
                lastPassIds = emptyList(),
            ),
        )
    }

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

    /**
     * 手动「立即压缩」用：跑一遍和生成时相同的管线，拿到可压缩区间。
     * 同时把新分配的 refs 落盘，保证随后 applyCompression 能解析区间。
     */
    fun planCompression(
        conversationId: Uuid,
        messages: List<UIMessage>,
        config: AcpConfig,
    ): List<AcpPipeline.Range> {
        val state = store.load(conversationId)
        val cores = AcpAdapter.toCores(messages)
        val estimated = pipeline.estimateVisibleTokens(cores, state)
        val used = messages.contextTokensFromUsage() ?: estimated
        val turn = pipeline.processTurn(
            AcpPipeline.ProcessTurnInput(
                messages = cores,
                state = state,
                config = config,
                tokenCount = used,
                renderTags = AcpPipeline.RenderStrategy.ALL,
            )
        )
        if (turn.state != state) store.save(conversationId, turn.state)
        return turn.nudge?.compressibleRanges.orEmpty()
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

    fun removeRule(conversationId: Uuid, id: String): Boolean {
        val state = store.load(conversationId)
        if (state.rules.none { it.id == id }) return false
        store.save(conversationId, state.copy(rules = state.rules.filterNot { it.id == id }))
        return true
    }

    fun clearRules(conversationId: Uuid): Int {
        val state = store.load(conversationId)
        if (state.rules.isEmpty()) return 0
        store.save(conversationId, state.copy(rules = emptyList()))
        return state.rules.size
    }

    fun status(conversationId: Uuid, messages: List<UIMessage>, config: AcpConfig): String {
        val initial = store.load(conversationId)
        val cores = AcpAdapter.toCores(messages)
        val state = pipeline.reconcileLiveIds(initial, cores.map { it.id }.toSet())
        if (state !== initial) store.save(conversationId, state)

        val estimated = pipeline.estimateVisibleTokens(cores, state)
        val providerUsed = messages.contextTokensFromUsage()
        val used = providerUsed ?: estimated

        // 和真正发给模型的上下文跑同一条管线（assign refs → prune → hide compress calls），
        // 保证 acp_status 报告的就是 sent view，而不是原始会话视图（对齐 pi status-tool）。
        val turn = pipeline.processTurn(
            AcpPipeline.ProcessTurnInput(
                messages = cores,
                state = state,
                config = config,
                tokenCount = used,
                renderTags = AcpPipeline.RenderStrategy.ALL,
            )
        )
        val processed = turn.messages
        val viewState = turn.state
        val nudge = turn.nudge
        val active = viewState.activeBlocks().sortedBy { numericBlockId(it.blockId) }

        // CONTEXT BREAKDOWN：可见消息按 tool / text 分类，summary 单独算（同 acp-kernel collectVisible）
        val covered = viewState.coveredMessageIds()
        val toolCallNames = processed
            .filter { it.contentType == AcpContentType.TOOL_CALL && it.toolCallId != null && it.toolName != null }
            .associate { it.toolCallId!! to it.toolName!! }
        var totalTool = 0
        var totalText = 0
        val toolTokens = linkedMapOf<String, Int>()
        for (message in processed) {
            if (message.id in covered) continue
            val tokens = AcpTokenizer.countMessageTokens(message)
            if (tokens <= 0) continue
            if (message.isToolMessage) {
                totalTool += tokens
                val name = message.toolName
                    ?: message.toolCallId?.let { toolCallNames[it] }
                    ?: "tool"
                toolTokens[name] = (toolTokens[name] ?: 0) + tokens
            } else {
                totalText += tokens
            }
        }
        val summaryTokens = active.sumOf { AcpTokenizer.countTokens(it.summary) }
        val total = totalTool + totalText + summaryTokens

        return buildString {
            append("ACTIVE SURFACE: pack=default | host=rikkahub ").append(BuildConfig.VERSION_NAME)
            append("\n\nCONTEXT BREAKDOWN\n")
            append("  ").append(formatK(totalTool)).append(" tool (").append(pct(totalTool, total)).append("%) | ")
            append(formatK(totalText)).append(" text (").append(pct(totalText, total)).append("%) | ")
            append(formatK(summaryTokens)).append(" summaries (").append(pct(summaryTokens, total)).append("%)")
            if (toolTokens.isNotEmpty()) {
                append("\n  Top tools: ")
                append(
                    toolTokens.entries.sortedByDescending { it.value }.take(3)
                        .joinToString(", ") { "${it.key} (${pct(it.value, total)}%)" }
                )
            }

            append("\n\n")
            if (active.isEmpty()) {
                append("COMPRESSED BLOCKS\n  No compressed blocks.")
            } else {
                append("COMPRESSED BLOCKS — ").append(active.size).append(" active (")
                append(formatK(summaryTokens)).append(" summary, ")
                append(formatK(active.sumOf { it.compressedTokens })).append(" original)")
                val tierParts = listOf(1, 2, 3).mapNotNull { tier ->
                    val tierBlocks = active.filter { it.tier == tier }
                    if (tierBlocks.isEmpty()) null else {
                        "T$tier: ${formatK(tierBlocks.sumOf { AcpTokenizer.countTokens(it.summary) })} (${tierBlocks.size} blocks)"
                    }
                }
                if (tierParts.size > 1) append("\n  Tier usage: ").append(tierParts.joinToString(" | "))
                active.sortedByDescending { it.compressedTokens }.take(STATUS_BLOCK_LIMIT).forEach { block ->
                    append("\n  ").append(block.blockId).append(" (T").append(block.tier).append(")  ")
                    append(formatK(block.compressedTokens)).append("→")
                    append(formatK(AcpTokenizer.countTokens(block.summary)))
                    append("  ").append(block.effectiveMessageIds.size).append(" msgs  \"")
                    append(block.topic.ifBlank { "(no topic)" }).append('"')
                    if (block.startRef != null && block.endRef != null) {
                        append(" [").append(block.startRef).append("..").append(block.endRef).append(']')
                    }
                }
                if (active.size > STATUS_BLOCK_LIMIT) {
                    append("\n  ... and ").append(active.size - STATUS_BLOCK_LIMIT).append(" more blocks")
                }
            }

            append("\n\nTip: decompress/search_context to inspect a compressed range; acp_status after compress gives the authoritative reading. If summaries still exceed the target (many T1 blocks), pass a range spanning several old blocks ([startRef..endRef] above) to compress to distill them into a T2 block (or T2 blocks into T3).")

            if (providerUsed != null && providerUsed > 0 && config.modelContextLimit > 0) {
                append("\n\nEstimate: ").append(formatKLower(estimated))
                append(" (").append(pct(estimated, config.modelContextLimit)).append("%)")
                append("   |   Provider-reported: ").append(formatKLower(providerUsed))
                append(" (").append(pct(providerUsed, config.modelContextLimit)).append("%)")
            }

            if (nudge != null) {
                append("\n\nNudge: ").append(if (nudge.shouldInject) "ACTIVE" else "idle")
                append(" — ").append(nudge.reason)
                append("\n\n").append(formatRanges(nudge.compressibleRanges, nudge.protectedRanges))
            }

            append("\n\nDelegate usage: none this session.")

            val rules = viewState.rules
            if (rules.isNotEmpty()) {
                append("\n\nRules:\n")
                rules.forEach { append("- ").append(it.id).append(": ").append(it.text).append('\n') }
            }
        }
    }

    private data class StatusRange(
        var startRef: String,
        var endRef: String,
        val startPos: Int,
        var endPos: Int,
        var count: Int,
        var tokens: Int,
        var userMsgs: Int = 0,
        var compressibleTokens: Int = 0,
        var protectedTokens: Int = 0,
        var protectedTools: List<String> = emptyList(),
        val toolPct: Int = 0,
        val textPct: Int = 0,
    )

    private fun formatRanges(
        compressible: List<AcpPipeline.Range>,
        protectedRanges: List<AcpPipeline.Range>,
    ): String {
        if (compressible.isEmpty() && protectedRanges.isEmpty()) {
            return "[No specific ranges detected — compress any consumed content.]"
        }
        val entries = mutableListOf<StatusRange>()
        compressible.forEach { range ->
            entries += StatusRange(
                startRef = range.startRef,
                endRef = range.endRef,
                startPos = if (range.startIndex > 0) range.startIndex else refNum(range.startRef),
                endPos = if (range.endIndex > 0) range.endIndex else refNum(range.endRef),
                count = range.count,
                tokens = range.tokens,
                userMsgs = range.userMsgs,
                compressibleTokens = range.tokens,
                toolPct = range.toolPct,
                textPct = range.textPct,
            )
        }
        protectedRanges.forEach { range ->
            entries += StatusRange(
                startRef = range.startRef,
                endRef = range.endRef,
                startPos = if (range.startIndex > 0) range.startIndex else refNum(range.startRef),
                endPos = if (range.endIndex > 0) range.endIndex else refNum(range.endRef),
                count = range.count,
                tokens = range.tokens,
                protectedTokens = range.tokens,
                protectedTools = range.tools.ifEmpty { listOf("protected") },
            )
        }
        entries.sortWith(compareBy({ it.startPos }, { refNum(it.startRef) }))
        val merged = mutableListOf<StatusRange>()
        for (entry in entries) {
            val last = merged.lastOrNull()
            if (last != null && entry.startPos <= last.endPos + 1) {
                last.endRef = entry.endRef
                last.endPos = maxOf(last.endPos, entry.endPos)
                last.count += entry.count
                last.tokens += entry.tokens
                last.userMsgs += entry.userMsgs
                last.compressibleTokens += entry.compressibleTokens
                last.protectedTokens += entry.protectedTokens
                last.protectedTools = (last.protectedTools + entry.protectedTools).distinct()
            } else {
                merged += entry
            }
        }
        val lines = merged.map { range ->
            val userNote = if (range.userMsgs > 0) {
                " · ${range.userMsgs} user msg${if (range.userMsgs > 1) "s" else ""}"
            } else ""
            when {
                range.protectedTokens > 0 && range.compressibleTokens == 0 ->
                    "  ${range.startRef}–${range.endRef}  ${range.count} msgs  ${formatK(range.tokens)} " +
                        "[PROTECTED: ${range.protectedTools.joinToString(", ")} — not compressible]"
                range.protectedTokens > 0 ->
                    "  ${range.startRef}–${range.endRef}  ${range.count} msgs  ${formatK(range.tokens)} " +
                        "[${formatK(range.compressibleTokens)} compressible | " +
                        "${formatK(range.protectedTokens)} protected: ${range.protectedTools.joinToString(", ")}]$userNote"
                else ->
                    "  ${range.startRef}–${range.endRef}  ${range.count} msgs  ${formatK(range.tokens)} " +
                        "[tool ${range.toolPct}% | text ${range.textPct}%]$userNote"
            }
        }
        return "Compressible ranges (${merged.size}, oldest first):\n" + lines.joinToString("\n")
    }

    private fun formatK(tokens: Int): String =
        if (tokens >= 1_000) String.format("%.1fK", tokens / 1000.0) else tokens.toString()

    private fun formatKLower(tokens: Int): String =
        if (tokens >= 1_000) String.format("%.1fk", tokens / 1000.0) else tokens.toString()

    private fun pct(part: Int, total: Int): Int =
        if (part <= 0 || total <= 0) 0 else Math.round(part * 100.0 / total).toInt()

    private fun refNum(ref: String): Int =
        Regex("\\d+").find(ref)?.value?.toIntOrNull() ?: 0

    private fun numericBlockId(blockId: String): Int =
        blockId.removePrefix("b").toIntOrNull() ?: 0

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
        const val STATUS_BLOCK_LIMIT = 30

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
                    append(nudge.tierTargetBlocks.joinToString(", ") { block ->
                        val span = if (block.startRef != null && block.endRef != null) "(${block.startRef}..${block.endRef})" else ""
                        block.blockId + span
                    })
                    append('\n')
                    val targetTier = nudge.tier
                    if (targetTier != null && targetTier >= 2) {
                        append("Distill these ${nudge.tierTargetBlocks.size} T${targetTier - 1} block(s) into one T$targetTier block: call compress with content=[{startId: <first startRef>, endId: <last endRef>, summary: <shorter merged summary>, topic}]. A range covering active blocks absorbs them; do it in one call.\n")
                    }
                }
                append("Use compress/decompress/search_context/acp_status as needed.")
                if (terminalEscape != null) append("\nterminal escape: ").append(terminalEscape)
            }
        }
    }
}
