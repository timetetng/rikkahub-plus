package me.rerere.rikkahub.acp.core

/**
 * acp-kernel 管线的 Kotlin 首版移植。
 *
 * 已实现：assign-refs / sync-blocks / prune / render-refs / T1 applyCompression。
 * 尚未实现（下一步）：recommend / nudge / hide calls / emergency truncate / T2-T3。
 */
class AcpPipeline(
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    data class ProcessTurnInput(
        val messages: List<AcpCoreMessage>,
        val state: AcpState,
        val config: AcpConfig,
        val tokenCount: Int,
        val renderTags: RenderStrategy = RenderStrategy.ALL,
    )

    enum class RenderStrategy { ALL, TEXT_ONLY, NONE }

    data class ProcessTurnResult(
        val messages: List<AcpCoreMessage>,
        val state: AcpState,
        val nudge: AcpNudge? = null,
        val terminalEscape: String? = null,
    )

    data class Nudge(
        val shouldInject: Boolean = false,
        val reason: String = "",
    )

    data class RangeSpec(
        val startRef: String,
        val endRef: String,
        val summary: String,
        val topic: String = "",
        val compressCallId: String? = null,
    )

    data class ApplyResult(
        val state: AcpState,
        val blocksCreated: Int,
        val errors: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
    )

    fun processTurn(input: ProcessTurnInput): ProcessTurnResult {
        var state = input.state

        // 1. assign refs
        val assign = AcpRefs.assign(
            messages = input.messages,
            existing = state.messageRefs,
            nextIndex = AcpRefs.highestUsedIndex(state.messageRefs) + 1,
            isProtected = { isHardProtected(it, input.config) },
        )
        state = state.copy(messageRefs = assign.map)

        // 2. sync blocks
        state = syncBlocks(input.messages, state, input.config.promotionThreshold)

        // 3. prune
        var view = prune(input.messages, state)

        // 4-9. filter / hide calls / recommend / nudge / emergency: 先保持 no-op
        val nudge = decideNudgeNoop()

        // 10. render refs
        if (input.renderTags != RenderStrategy.NONE) {
            val rendered = renderRefs(view, state, input.config, input.renderTags)
            view = rendered.messages
            state = state.copy(tokenSnapshot = rendered.tokenSnapshot)
        }

        return ProcessTurnResult(
            messages = view,
            state = state.copy(lastPassIds = input.messages.map { it.id }),
            nudge = nudge,
        )
    }

    fun applyCompression(
        messages: List<AcpCoreMessage>,
        stateInput: AcpState,
        config: AcpConfig,
        ranges: List<RangeSpec>,
    ): ApplyResult {
        var state = stateInput
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        var created = 0

        for (spec in ranges) {
            val start = state.messageRefs.byRef[spec.startRef]
            val end = state.messageRefs.byRef[spec.endRef]
            if (start == null || end == null) {
                errors += "unknown ref ${spec.startRef}..${spec.endRef}"
                continue
            }
            val startIndex = messages.indexOfFirst { it.id == start }
            val endIndex = messages.indexOfFirst { it.id == end }
            if (startIndex < 0 || endIndex < 0 || startIndex > endIndex) {
                errors += "invalid range ${spec.startRef}..${spec.endRef}"
                continue
            }
            if (isRangeProtected(messages, startIndex, endIndex, state, config)) {
                errors += "range ${spec.startRef}..${spec.endRef} is protected"
                continue
            }
            val rangeIds = messages.subList(startIndex, endIndex + 1).map { it.id }
            val overlaps = state.activeBlocks().any { block ->
                block.effectiveMessageIds.any { it in rangeIds }
            }
            if (overlaps) {
                errors += "range ${spec.startRef}..${spec.endRef} overlaps an active block"
                continue
            }

            val (runId, withRun) = state.allocateRunId()
            state = withRun
            val directIds = rangeIds.filter { it !in state.coveredMessageIds() }
            val (blockId, withBlock) = state.allocateBlockId()
            state = withBlock

            val block = AcpBlock(
                blockId = blockId,
                runId = runId,
                tier = 1,
                topic = spec.topic,
                summary = spec.summary,
                directMessageIds = directIds,
                effectiveMessageIds = directIds,
                compressedTokens = AcpTokenizer.estimateTokens(
                    messages.subList(startIndex, endIndex + 1),
                ),
                createdAt = now(),
                active = true,
                compressCallId = spec.compressCallId,
                startRef = spec.startRef,
                endRef = spec.endRef,
            )
            state = state.copy(
                blocks = state.blocks + block,
                stats = state.stats.copy(
                    tokensCompressed = state.stats.tokensCompressed + block.compressedTokens,
                    compressionCount = state.stats.compressionCount + 1,
                ),
            )
            created++
        }

        return ApplyResult(
            state = state,
            blocksCreated = created,
            errors = errors,
            warnings = warnings,
        )
    }

    // ---- nodes ----

    fun syncBlocks(messages: List<AcpCoreMessage>, stateInput: AcpState, promotionThreshold: Int): AcpState {
        val presentIds = messages.map { it.id }.toSet()
        val presentBases = messages.map { baseIdOf(it.id) }.toSet()
        val consumed = stateInput.blocks.flatMap { it.directBlockIds }.toSet()

        val blocks = stateInput.blocks.map { block ->
            when {
                block.blockId in consumed -> block.copy(active = false)
                block.expanded -> block.copy(active = false)
                else -> {
                    val stillPresent = block.effectiveMessageIds.any { baseIdOf(it) in presentBases } ||
                        presentIds.contains("acp_summary_${block.blockId}")
                    block.copy(active = stillPresent)
                }
            }
        }

        val liveRefs = messages.mapNotNull { stateInput.messageRefs.byRaw[it.id] }.toSet()
        val snapshot = stateInput.tokenSnapshot.filterKeys { it in liveRefs }

        return stateInput.copy(blocks = blocks, tokenSnapshot = snapshot)
            .advanceSurvival(promotionThreshold)
    }

    fun prune(messages: List<AcpCoreMessage>, state: AcpState): List<AcpCoreMessage> {
        val active = state.activeBlocks()
        if (active.isEmpty()) return messages

        val coveredBases = active
            .flatMap { it.effectiveMessageIds }
            .map { baseIdOf(it) }
            .toSet()
        if (coveredBases.isEmpty()) return messages

        val baseIndex = HashMap<String, Int>()
        messages.forEachIndexed { index, message ->
            baseIndex.putIfAbsent(baseIdOf(message.id), index)
        }
        val summaryIndex = HashMap<String, Int>()
        messages.forEachIndexed { index, message ->
            if (message.id.startsWith(SUMMARY_ID_PREFIX)) summaryIndex[message.id] = index
        }

        data class Anchor(val block: AcpBlock, val insertAt: Int)
        val anchors = active.map { block ->
            val existing = summaryIndex["$SUMMARY_ID_PREFIX${block.blockId}"]
            val earliest = block.effectiveMessageIds
                .mapNotNull { baseIndex[baseIdOf(it)] }
                .minOrNull() ?: 0
            Anchor(block, existing ?: earliest)
        }.sortedBy { it.insertAt }

        val firstUserIndex = messages.indexOfFirst { it.role == AcpRole.USER }
        val anchoredSummaryIds = anchors.map { "$SUMMARY_ID_PREFIX${it.block.blockId}" }.toSet()
        val out = mutableListOf<AcpCoreMessage>()
        var anchorCursor = 0

        messages.forEachIndexed { index, message ->
            while (anchorCursor < anchors.size && anchors[anchorCursor].insertAt == index) {
                out += renderSummary(anchors[anchorCursor].block)
                anchorCursor++
            }
            if (index == firstUserIndex) {
                out += message
                return@forEachIndexed
            }
            if (baseIdOf(message.id) in coveredBases) return@forEachIndexed
            if (message.id in anchoredSummaryIds) return@forEachIndexed
            out += message
        }
        while (anchorCursor < anchors.size) {
            out += renderSummary(anchors[anchorCursor].block)
            anchorCursor++
        }

        return stripOrphanedToolResults(stripOrphanedToolCalls(stripOrphanedReasoning(out)))
    }

    data class RenderResult(
        val messages: List<AcpCoreMessage>,
        val tokenSnapshot: Map<String, Int>,
    )

    fun renderRefs(
        messages: List<AcpCoreMessage>,
        state: AcpState,
        config: AcpConfig,
        strategy: RenderStrategy,
    ): RenderResult {
        val snapshot = state.tokenSnapshot.toMutableMap()
        val out = messages.map { message ->
            val ref = state.messageRefs.byRaw[message.id]
            if (ref == null || ref == AcpRefs.BLOCKED) return@map message
            if (strategy == RenderStrategy.TEXT_ONLY && message.contentType != AcpContentType.TEXT) {
                return@map message
            }
            val clean = stripOwnTag(message.text, ref)
            val tokens = snapshot.getOrPut(ref) { AcpTokenizer.countTokens(clean) } + message.thinkingTokens
            val type = message.toolName ?: message.contentType.name.lowercase().replace('_', '-')
            val prefix = "<acp tokens=\"${formatTokens(tokens)}\" type=\"$type\">$ref</acp>\n"
            message.copy(text = prefix + clean)
        }
        return RenderResult(out, snapshot)
    }

    // ---- helpers ----

    fun isHardProtected(message: AcpCoreMessage, config: AcpConfig): Boolean {
        if (message.hasMedia) return true
        val tool = message.toolName ?: return false
        return config.protectedTools.any { matchesToolPattern(tool, it) }
    }

    private fun isRangeProtected(
        messages: List<AcpCoreMessage>,
        start: Int,
        end: Int,
        state: AcpState,
        config: AcpConfig,
    ): Boolean {
        val protectedRefs = protectedRefs(messages, state, config)
        for (index in start..end) {
            val ref = state.messageRefs.byRaw[messages[index].id] ?: continue
            if (ref in protectedRefs) return true
            if (isHardProtected(messages[index], config)) return true
        }
        return false
    }

    private fun protectedRefs(
        messages: List<AcpCoreMessage>,
        state: AcpState,
        config: AcpConfig,
    ): Set<String> {
        val refs = mutableSetOf<String>()
        val visible = messages.filter { message ->
            val ref = state.messageRefs.byRaw[message.id]
            !message.hasMedia &&
                ref != null && ref != AcpRefs.BLOCKED &&
                !isSyntheticOrCovered(message, state)
        }
        if (config.preserveRecentMessages > 0) {
            visible.takeLast(config.preserveRecentMessages).forEach { message ->
                state.messageRefs.byRaw[message.id]?.let { refs += it }
            }
        }
        if (config.preserveRecentTokens > 0) {
            var tokens = 0
            for (i in visible.indices.reversed()) {
                if (tokens >= config.preserveRecentTokens) break
                val message = visible[i]
                state.messageRefs.byRaw[message.id]?.let { refs += it }
                tokens += AcpTokenizer.countMessageTokens(message)
            }
        }
        // 最后一条 USER 永远保护
        messages.lastOrNull { it.role == AcpRole.USER }?.let { lastUser ->
            state.messageRefs.byRaw[lastUser.id]?.let { refs += it }
        }
        return refs
    }

    private fun isSyntheticOrCovered(message: AcpCoreMessage, state: AcpState): Boolean {
        if (message.text.startsWith(SUMMARY_HEADER)) return true
        val covered = state.coveredMessageIds()
        return message.id in covered
    }

    private fun renderSummary(block: AcpBlock): AcpCoreMessage {
        val header = if (block.topic.isNotBlank()) "$SUMMARY_HEADER — ${block.topic}" else SUMMARY_HEADER
        val text = if (block.summary.isBlank()) header else "$header\n${block.summary.trim()}"
        return AcpCoreMessage(
            id = "$SUMMARY_ID_PREFIX${block.blockId}",
            role = AcpRole.SYSTEM,
            contentType = AcpContentType.TEXT,
            text = text,
            summaryOfBlockId = block.blockId,
        )
    }

    private fun stripOrphanedToolResults(messages: List<AcpCoreMessage>): List<AcpCoreMessage> {
        val known = messages.filter { it.contentType == AcpContentType.TOOL_CALL }
            .mapNotNull { it.toolCallId }.toSet()
        return messages.filter {
            it.contentType != AcpContentType.TOOL_RESULT || it.toolCallId == null || it.toolCallId in known
        }
    }

    private fun stripOrphanedToolCalls(messages: List<AcpCoreMessage>): List<AcpCoreMessage> {
        val known = messages.filter { it.contentType == AcpContentType.TOOL_RESULT }
            .mapNotNull { it.toolCallId }.toSet()
        return messages.filter {
            it.contentType != AcpContentType.TOOL_CALL ||
                it.toolCallId == null ||
                it.toolName == "compress" ||
                it.toolCallId in known
        }
    }

    private fun stripOrphanedReasoning(messages: List<AcpCoreMessage>): List<AcpCoreMessage> {
        val drop = mutableSetOf<Int>()
        var i = 0
        while (i < messages.size) {
            if (messages[i].contentType != AcpContentType.REASONING) {
                i++
                continue
            }
            var j = i
            while (j + 1 < messages.size && messages[j + 1].contentType == AcpContentType.REASONING) j++
            val companion = messages.getOrNull(j + 1)
            val hasCompanion = companion != null &&
                companion.role == AcpRole.ASSISTANT &&
                (companion.contentType == AcpContentType.TEXT || companion.contentType == AcpContentType.TOOL_CALL)
            if (!hasCompanion) for (k in i..j) drop += k
            i = j + 1
        }
        if (drop.isEmpty()) return messages
        return messages.filterIndexed { index, _ -> index !in drop }
    }

    private fun stripOwnTag(text: String, ref: String): String {
        val prefix = "<acp "
        if (!text.startsWith(prefix)) return text
        val close = text.indexOf("</acp>")
        if (close < 0) return text
        val tag = text.substring(0, close + 6)
        return if (tag.contains(">$ref</acp>")) text.removeRange(0, close + 6).removePrefix("\n") else text
    }

    private fun formatTokens(tokens: Int): String = when {
        tokens < 1_000 -> tokens.toString()
        tokens < 10_000 -> String.format(java.util.Locale.US, "%.1fK", tokens / 1_000.0)
        else -> "${Math.round(tokens / 1_000.0)}K"
    }

    private fun matchesToolPattern(tool: String, pattern: String): Boolean {
        if (pattern == tool) return true
        if (!pattern.contains('*') && !pattern.contains('?')) return false
        val regex = buildString {
            append('^')
            for (ch in pattern) {
                when (ch) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    else -> append(Regex.escape(ch.toString()))
                }
            }
            append('$')
        }
        return Regex(regex).matches(tool)
    }

    private fun decideNudgeNoop(): Nudge = Nudge(
        shouldInject = false,
        reason = "nudge not implemented yet",
    )

    companion object {
        const val SUMMARY_HEADER = "[Compressed conversation section]"
        const val SUMMARY_ID_PREFIX = "acp_summary_"
    }
}
