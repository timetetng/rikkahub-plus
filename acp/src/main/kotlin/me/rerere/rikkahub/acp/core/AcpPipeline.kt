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
        val nudge: Nudge? = null,
        val terminalEscape: String? = null,
    )

    data class Nudge(
        val shouldInject: Boolean = false,
        val reason: String = "",
        val compressibleRanges: List<Range> = emptyList(),
        val protectedRanges: List<Range> = emptyList(),
        val activeBlockSpans: List<BlockSpan> = emptyList(),
        val tierTargetBlocks: List<AcpBlock> = emptyList(),
        val contextUsage: Double = 0.0,
        val tier: Int? = null,
        val breakdown: NudgeBreakdown = NudgeBreakdown(),
        val contextBreakdown: ContextBreakdown = ContextBreakdown(),
    )

    data class Range(
        val startRef: String,
        val endRef: String,
        val startIndex: Int = 0,
        val endIndex: Int = 0,
        val count: Int = 0,
        val tokens: Int = 0,
        val chars: Int = 0,
        val toolPct: Int = 0,
        val textPct: Int = 100,
        val userMsgs: Int = 0,
    )

    data class BlockSpan(val blockId: String, val tier: Int, val startRef: String, val endRef: String)

    data class NudgeBreakdown(
        val usage: Double = 0.0,
        val growth: Int = 0,
        val growthReference: Int = 0,
        val effectiveThreshold: Int = 0,
        val nudgeGrowthTokens: Int = 0,
        val growthFloor: Int = 0,
        val hasPendingNudge: Int = 0,
        val overLimit: Int = 0,
        val emergencyOverride: Int = 0,
        val minPressureBenefit: Int = 0,
        val pendingT1: Int = 0,
        val pendingT2: Int = 0,
        val pendingT3: Int = 0,
        val maxPending: Int = 0,
    )

    data class ContextBreakdown(
        val system: Int = 0,
        val tool: Int = 0,
        val summaries: Int = 0,
        val code: Int = 0,
        val text: Int = 0,
        val total: Int = 0,
        val growth: Int = 0,
    )

    data class Recommendation(
        val compressible: List<Range> = emptyList(),
        val protected: List<Range> = emptyList(),
        val recommended: List<Range> = emptyList(),
        val nothingToCompress: Boolean = true,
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
        /** 压缩前/后的 ACP 估算 token（用于给模型"压了多少"的实感） */
        val beforeTokens: Int = 0,
        val afterTokens: Int = 0,
    )

    fun processTurn(input: ProcessTurnInput): ProcessTurnResult {
        // 对齐 pi 的 reconcile-live-ids：会话被 native compaction/重建后消息 id 会变，
        // 旧 block 引用的 id 不再存在；不过滤就会永远 active、越积越多。
        var state = reconcileLiveIds(input.state, input.messages.map { it.id }.toSet())
        state = state.copy(turn = state.turn + 1)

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

        // 4. hide consumed compress calls
        view = hideConsumedCompressCalls(view, state)

        // 5-9. recommend / nudge / emergency truncate
        val recommendation = recommend(view, state, input.config, input.tokenCount)
        val nudge = decideNudge(
            messages = view,
            state = state,
            config = input.config,
            recommendation = recommendation,
            tokenCount = input.tokenCount,
        )

        val trunc = truncateLargeToolOutputs(
            messages = view,
            tokenCount = input.tokenCount,
            config = input.config,
        )
        view = trunc.messages

        val stuck = input.tokenCount >= input.config.truncate.threshold * input.config.modelContextLimit &&
            nudge.breakdown.maxPending < nudge.breakdown.minPressureBenefit &&
            trunc.savedTokens <= 0
        val streak = if (stuck) state.terminalStreak + 1 else 0
        val terminalEscape = if (streak >= input.config.truncate.terminalEscapeAfter) {
            "no viable compression or truncation after $streak turns"
        } else null

        val nudgeState = state.nudge.let { nudged ->
            var stamped = nudged
            if (stamped.lastPerMessageNudgeTokens == 0) {
                stamped = stamped.copy(lastPerMessageNudgeTokens = input.tokenCount)
            }
            if (nudge.shouldInject) {
                stamped = stamped.copy(
                    lastNudgeShownTokens = input.tokenCount,
                    lastInjectTurn = state.turn,
                    lastShownByTier = if (nudge.tier != null) {
                        stamped.lastShownByTier + (nudge.tier.toString() to input.tokenCount)
                    } else stamped.lastShownByTier,
                )
            }
            stamped
        }
        state = state.copy(nudge = nudgeState)

        // 10. render refs
        if (input.renderTags != RenderStrategy.NONE) {
            val rendered = renderRefs(view, state, input.config, input.renderTags)
            view = rendered.messages
            state = state.copy(tokenSnapshot = rendered.tokenSnapshot)
        }

        return ProcessTurnResult(
            messages = view,
            state = state.copy(
                lastPassIds = input.messages.map { it.id },
                terminalStreak = streak,
            ),
            nudge = nudge,
            terminalEscape = terminalEscape,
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
        val beforeTokens = AcpTokenizer.estimateTokens(prune(messages, stateInput))
        val acceptedRanges = mutableListOf<IntRange>()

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
            if (acceptedRanges.any { startIndex <= it.last && endIndex >= it.first }) {
                warnings += "skipped range ${spec.startRef}..${spec.endRef} — overlaps an earlier range in the batch"
                continue
            }
            acceptedRanges += startIndex..endIndex
            val rangeMessages = messages.subList(startIndex, endIndex + 1)
            // 对齐 pi：越过保护区的部分不是整段拒绝，而是把保护区/媒体消息排除后继续压剩余部分；
            // 只有整个区间都不可压时才报错。
            val protected = protectedRefs(messages, state, config)
            val excludedIds = rangeMessages.filter { m ->
                val ref = state.messageRefs.byRaw[m.id]
                (ref != null && ref in protected) || isHardProtected(m, config) || m.hasMedia
            }.map { it.id }.toSet()
            if (excludedIds.isNotEmpty()) {
                warnings += "excluded ${excludedIds.size} protected/media message(s) from ${spec.startRef}..${spec.endRef}"
            }
            val compressible = rangeMessages.filter { it.id !in excludedIds }
            if (compressible.isEmpty()) {
                errors += "range ${spec.startRef}..${spec.endRef} is entirely within the protected zone"
                continue
            }
            // 对齐 pi：区间边界不能把 tool-call 和 tool-result 拆开，拆开的那条回撤。
            val compressibleIdSet = compressible.map { it.id }.toSet()
            val withdrawnIds = compressible.filter { m ->
                val cid = m.toolCallId ?: return@filter false
                if (!m.isToolMessage) return@filter false
                val partner = messages.firstOrNull { it.id != m.id && it.isToolMessage && it.toolCallId == cid }
                partner == null || partner.id !in compressibleIdSet
            }.map { it.id }.toSet()
            if (withdrawnIds.isNotEmpty()) {
                warnings += "withdrew ${withdrawnIds.size} message(s) to keep tool pairs intact"
            }
            val kept = compressible.filter { it.id !in withdrawnIds }
            if (kept.isEmpty()) {
                errors += "range ${spec.startRef}..${spec.endRef} has no compressible messages after pair-integrity check"
                continue
            }
            val rangeIdList = kept.map { it.id }
            val rangeIds = rangeIdList.toSet()
            // 对齐 pi：区间覆盖已有 block 时不报错，而是把旧 block 吸收成更高一层的块。
            // 这样"一次 compress 覆盖全部旧上下文"是可行的。
            // 同一个区间可能因为会话重建/ref 重排换了 message id；除了 id 相交，也按 startRef/endRef 认。
            val overlapped = state.activeBlocks().filter { block ->
                block.effectiveMessageIds.any { it in rangeIds } ||
                    (block.startRef == spec.startRef && block.endRef == spec.endRef)
            }
            val coveredOutside = state.activeBlocks()
                .filterNot { it in overlapped }
                .flatMap { it.effectiveMessageIds }
                .toSet()
            val absorbed = overlapped.flatMap { it.effectiveMessageIds }.toSet()
            val effectiveIds = (rangeIds + absorbed).filter { it !in coveredOutside }.toSet()
            val directIds = rangeIdList.filter { it !in coveredOutside }
            val tier = if (overlapped.isEmpty()) 1 else minOf(3, (overlapped.maxOfOrNull { it.tier } ?: 0) + 1)

            val (runId, withRun) = state.allocateRunId()
            state = withRun
            val (blockId, withBlock) = state.allocateBlockId()
            state = withBlock
            if (overlapped.isNotEmpty()) {
                val ids = overlapped.map { it.blockId }.toSet()
                state = state.copy(blocks = state.blocks.map { b ->
                    if (b.blockId in ids) b.copy(active = false) else b
                })
            }

            val block = AcpBlock(
                blockId = blockId,
                runId = runId,
                tier = tier,
                topic = spec.topic,
                summary = spec.summary,
                directMessageIds = directIds,
                effectiveMessageIds = effectiveIds.toList(),
                directBlockIds = overlapped.map { it.blockId },
                compressedTokens = AcpTokenizer.estimateTokens(messages.filter { it.id in effectiveIds }),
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

        val afterTokens = AcpTokenizer.estimateTokens(prune(messages, state))
        // pi 的 §5.7：压缩成功后重置 nudge 增长基线，否则下一轮还会立刻催同一批区间。
        val finalState = if (created > 0) {
            state.copy(
                nudge = state.nudge.copy(
                    lastPerMessageNudgeTokens = 0,
                    lastNudgeShownTokens = 0,
                    lastShownByTier = emptyMap(),
                ),
                terminalStreak = 0,
            )
        } else {
            state
        }
        return ApplyResult(
            state = finalState,
            blocksCreated = created,
            errors = errors,
            warnings = warnings,
            beforeTokens = beforeTokens,
            afterTokens = afterTokens,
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

    /** 只保留仍然对应当前消息的 block；引用全部失效的 block 直接丢弃。 */
    fun reconcileLiveIds(state: AcpState, liveIds: Set<String>): AcpState {
        var changed = false
        val live = state.blocks.mapNotNull { block ->
            val effective = block.effectiveMessageIds.filter { it in liveIds }
            if (effective.isEmpty()) {
                changed = true
                return@mapNotNull null
            }
            if (effective.size != block.effectiveMessageIds.size) changed = true
            val direct = block.directMessageIds.filter { it in liveIds }
            block.copy(effectiveMessageIds = effective, directMessageIds = direct)
        }
        // 同一 (startRef,endRef) 重复压过多次（ref 重排后 id 对不上会生成平行块）：
        // 只保留 tier/时间最高的一个，其余置为 inactive。
        val keep = mutableMapOf<String, AcpBlock>()
        val result = mutableListOf<AcpBlock>()
        for (block in live) {
            if (!block.active) {
                result += block
                continue
            }
            val key = if (block.startRef != null && block.endRef != null) {
                "${block.startRef}..${block.endRef}"
            } else {
                "id:${block.blockId}"
            }
            val prev = keep[key]
            if (prev == null) {
                keep[key] = block
                result += block
            } else if (block.tier > prev.tier || (block.tier == prev.tier && block.createdAt >= prev.createdAt)) {
                result.remove(prev)
                result += prev.copy(active = false)
                keep[key] = block
                result += block
                changed = true
            } else {
                result += block.copy(active = false)
                changed = true
            }
        }
        return if (changed) state.copy(blocks = result) else state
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
            // 工具调用/结果的 text 是原始 JSON，绝不能加 ref 前缀；
            // 否则 provider 的 inputAsJson() 解析失败会退化成 {}，模型看到的工具参数全丢。
            if (message.contentType == AcpContentType.TOOL_CALL ||
                message.contentType == AcpContentType.TOOL_RESULT ||
                message.contentType == AcpContentType.REASONING ||
                message.hasMedia
            ) {
                return@map message
            }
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

    private fun hideConsumedCompressCalls(
        messages: List<AcpCoreMessage>,
        state: AcpState,
    ): List<AcpCoreMessage> {
        // 对齐 pi 0.0.98：保留 active block 对应的 compress 调用 + 最近 KEEP_LAST_ORPHANED 个
        // 未产生 block 的调用；隐藏已失活 block 的调用及其结果。
        val allBlockCallIds = state.blocks.mapNotNull { it.compressCallId }.toSet()
        val activeCallIds = state.activeBlocks().mapNotNull { it.compressCallId }.toSet()
        val orphanedRecent = messages.asReversed()
            .filter {
                it.toolName == "compress" &&
                    it.contentType == AcpContentType.TOOL_CALL &&
                    it.toolCallId != null &&
                    it.toolCallId !in allBlockCallIds
            }
            .take(KEEP_LAST_ORPHANED)
            .mapNotNull { it.toolCallId }
            .toSet()
        val keep = activeCallIds + orphanedRecent
        val hiddenCallIds = mutableSetOf<String>()

        val result = mutableListOf<AcpCoreMessage>()
        for (message in messages) {
            if (message.toolName == "compress" && message.contentType == AcpContentType.TOOL_CALL) {
                val id = message.toolCallId
                if (id == null || id !in keep) {
                    if (id != null) hiddenCallIds += id
                    continue
                }
            }
            if (message.contentType == AcpContentType.TOOL_RESULT &&
                message.toolCallId != null &&
                message.toolCallId in hiddenCallIds
            ) {
                continue
            }
            result += message
        }
        return result
    }

    /** 估算"下一次请求实际会看到"的 token：prune 之后还要隐藏 compress 调用。 */
    fun estimateVisibleTokens(messages: List<AcpCoreMessage>, state: AcpState): Int =
        AcpTokenizer.estimateTokens(hideConsumedCompressCalls(prune(messages, state), state))

    data class TruncateResult(
        val messages: List<AcpCoreMessage>,
        val truncatedCount: Int,
        val savedTokens: Int,
    )

    private fun truncateLargeToolOutputs(
        messages: List<AcpCoreMessage>,
        tokenCount: Int,
        config: AcpConfig,
    ): TruncateResult {
        val limit = config.modelContextLimit
        if (limit <= 0 || tokenCount < config.truncate.threshold * limit) {
            return TruncateResult(messages, 0, 0)
        }
        val protectedIndex = messages.size - config.preserveRecentMessages
        val candidateIndices = messages.indices.filter { index ->
            if (index >= protectedIndex) return@filter false
            val message = messages[index]
            val text = message.text
            if (text.isEmpty() || text.contains(TRUNCATION_MARKER)) return@filter false
            val isTool = message.contentType == AcpContentType.TOOL_RESULT
            val isText = message.contentType == AcpContentType.TEXT &&
                (message.role == AcpRole.USER || message.role == AcpRole.ASSISTANT) &&
                !text.startsWith(SUMMARY_HEADER)
            if (!isTool && !isText) return@filter false
            AcpTokenizer.countTokens(text) >= MIN_TRUNCATE_TOKENS
        }.sortedByDescending { AcpTokenizer.countTokens(messages[it].text) }

        if (candidateIndices.isEmpty()) return TruncateResult(messages, 0, 0)
        val target = config.truncate.threshold * limit * 0.9
        var remaining = tokenCount.toDouble()
        var truncated = 0
        var saved = 0
        val replacements = HashMap<Int, String>()
        for (index in candidateIndices) {
            if (remaining <= target) break
            val original = messages[index].text
            if (original.length <= KEEP_PREFIX_CHARS + KEEP_SUFFIX_CHARS) continue
            val tokens = AcpTokenizer.countTokens(original)
            val prefix = original.take(KEEP_PREFIX_CHARS)
            val suffix = original.takeLast(KEEP_SUFFIX_CHARS)
            val replacement = "$prefix\n\n...$TRUNCATION_MARKER — original ~$tokens tokens]...\n\n$suffix"
            replacements[index] = replacement
            val savedTokens = tokens - AcpTokenizer.countTokens(replacement)
            remaining -= savedTokens
            saved += savedTokens
            truncated++
        }
        if (replacements.isEmpty()) return TruncateResult(messages, 0, 0)
        return TruncateResult(
            messages = messages.mapIndexed { index, message ->
                replacements[index]?.let { message.copy(text = it) } ?: message
            },
            truncatedCount = truncated,
            savedTokens = saved,
        )
    }

    private fun decideNudgeNoop(): Nudge = Nudge(
        shouldInject = false,
        reason = "nudge not implemented yet",
    )

    fun recommend(
        messages: List<AcpCoreMessage>,
        state: AcpState,
        config: AcpConfig,
        tokenCount: Int = 0,
    ): Recommendation {
        val protected = protectedRefs(messages, state, config)
        val compressible = mutableListOf<Range>()
        val protectedRanges = mutableListOf<Range>()
        var gapBefore = false
        var protectedGap = false
        val groups = mutableListOf<MutableList<Range>>()
        var current = mutableListOf<Range>()

        messages.forEachIndexed { index, message ->
            val ref = state.messageRefs.byRaw[message.id]
            if (ref == null || ref == AcpRefs.BLOCKED || isSyntheticOrCovered(message, state)) {
                gapBefore = true
                protectedGap = true
                return@forEachIndexed
            }
            if (message.hasMedia) {
                gapBefore = true
                protectedGap = true
                return@forEachIndexed
            }
            val isTool = message.contentType == AcpContentType.TOOL_CALL || message.contentType == AcpContentType.TOOL_RESULT
            if (ref in protected || isHardProtected(message, config)) {
                protectedRanges += Range(
                    startRef = ref,
                    endRef = ref,
                    startIndex = index,
                    endIndex = index,
                    count = 1,
                    tokens = AcpTokenizer.countMessageTokens(message),
                    chars = message.text.length,
                    toolPct = if (isTool) 100 else 0,
                    textPct = if (isTool) 0 else 100,
                    userMsgs = if (message.role == AcpRole.USER) 1 else 0,
                )
                protectedGap = false
                gapBefore = true
                return@forEachIndexed
            }
            val range = Range(
                startRef = ref,
                endRef = ref,
                startIndex = index,
                endIndex = index,
                count = 1,
                tokens = AcpTokenizer.countMessageTokens(message),
                chars = message.text.length,
                toolPct = if (isTool) 100 else 0,
                textPct = if (isTool) 0 else 100,
                userMsgs = if (message.role == AcpRole.USER) 1 else 0,
            )
            if (gapBefore || (message.role == AcpRole.USER && current.size >= 3)) {
                if (current.isNotEmpty()) groups += current
                current = mutableListOf()
            }
            current += range
            gapBefore = false
            protectedGap = true
        }
        if (current.isNotEmpty()) groups += current

        for (group in groups) {
            val first = group.first()
            var tokens = 0
            var chars = 0
            var toolWeighted = 0
            var userMsgs = 0
            for (r in group) {
                tokens += r.tokens
                chars += r.chars
                toolWeighted += r.toolPct * r.count
                userMsgs += r.userMsgs
            }
            val count = group.sumOf { it.count }
            val toolPct = if (count > 0) Math.round(toolWeighted.toDouble() / count).toInt() else 0
            compressible += Range(
                startRef = first.startRef,
                endRef = group.last().endRef,
                startIndex = first.startIndex,
                endIndex = group.last().endIndex,
                count = count,
                tokens = tokens,
                chars = chars,
                toolPct = toolPct,
                textPct = 100 - toolPct,
                userMsgs = userMsgs,
            )
        }

        val merged = mergeRangesToThreshold(compressible, config.compress.minCompressRange)
        // 目标线：只推荐足够的旧区间，让剩余上下文落到 minContextLimitPct 附近；
        // 旧区间从最老的开始取，取够就停，避免一次压得比目标还狠。
        val targetTokens = (config.modelContextLimit * config.nudge.minContextLimitPct).toInt()
        val recommended = if (tokenCount > 0 && targetTokens > 0 && tokenCount > targetTokens && merged.isNotEmpty()) {
            val need = tokenCount - targetTokens
            var acc = 0
            val picked = mutableListOf<Range>()
            for (r in merged) {
                if (acc >= need) break
                picked += r
                acc += r.tokens
            }
            picked.ifEmpty { merged }
        } else {
            merged
        }
        return Recommendation(
            compressible = compressible.filter { it.tokens > 0 },
            protected = protectedRanges,
            recommended = recommended,
            nothingToCompress = recommended.isEmpty(),
        )
    }

    private fun mergeRangesToThreshold(ranges: List<Range>, minChars: Int): List<Range> {
        if (minChars <= 0 || ranges.isEmpty()) return ranges
        val result = mutableListOf<Range>()
        var batch = mutableListOf<Range>()
        var batchChars = 0

        fun close() {
            if (batch.isEmpty()) return
            if (batchChars >= minChars) result += mergeBatch(batch)
            batch = mutableListOf()
            batchChars = 0
        }

        for (range in ranges) {
            val prev = batch.lastOrNull()
            if (prev != null && range.startIndex > prev.endIndex + 1) close()
            batch += range
            batchChars += range.chars
            if (batchChars >= minChars) close()
        }
        close()
        return result
    }

    private fun mergeBatch(batch: List<Range>): Range {
        val count = batch.sumOf { it.count }
        val toolWeighted = batch.sumOf { it.toolPct * it.count }
        val toolPct = if (count > 0) Math.round(toolWeighted.toDouble() / count).toInt() else 0
        return Range(
            startRef = batch.first().startRef,
            endRef = batch.last().endRef,
            startIndex = batch.first().startIndex,
            endIndex = batch.last().endIndex,
            count = count,
            tokens = batch.sumOf { it.tokens },
            chars = batch.sumOf { it.chars },
            toolPct = toolPct,
            textPct = 100 - toolPct,
            userMsgs = batch.sumOf { it.userMsgs },
        )
    }

    fun decideNudge(
        messages: List<AcpCoreMessage>,
        state: AcpState,
        config: AcpConfig,
        recommendation: Recommendation,
        tokenCount: Int,
    ): Nudge {
        if (!config.nudge.enabled) {
            return Nudge(contextUsage = tokenCount.toDouble() / config.modelContextLimit.coerceAtLeast(1))
        }
        val limit = config.modelContextLimit.coerceAtLeast(1)
        val usage = tokenCount.toDouble() / limit
        val nudgeGrowthTokens = minOf(
            config.nudge.growthCap,
            maxOf(config.nudge.growthFloor, Math.round(limit * config.nudge.growthRatio).toInt()),
        )
        val minPressureBenefit = maxOf(5_000, Math.round(limit * 0.01).toInt())
        val overLimit = usage >= config.nudge.maxContextLimitPct
        val emergencyOverride = usage >= config.nudge.emergencyThresholdPct
        val pressure = overLimit || emergencyOverride
        val baseline = state.nudge.lastPerMessageNudgeTokens
        val hasPendingNudge = state.nudge.lastNudgeShownTokens > 0
        val effectiveThreshold = if (hasPendingNudge) nudgeGrowthTokens / 2 else nudgeGrowthTokens
        val growthReference = when {
            state.nudge.lastNudgeShownTokens > 0 -> state.nudge.lastNudgeShownTokens
            baseline > 0 -> baseline
            else -> tokenCount
        }
        val growthFloor = maxOf(
            config.nudge.minGrowthFloor,
            Math.round(config.nudge.minGrowthRatio * nudgeGrowthTokens).toInt(),
        )
        val growthSinceReference = tokenCount - growthReference

        val effectiveRanges = recommendation.recommended.filter {
            config.compress.minCompressRange <= 0 || it.chars >= config.compress.minCompressRange
        }
        val pendingT1 = effectiveRanges.sumOf { it.tokens }
        val t1Blocks = state.activeBlocks().filter { it.tier == 1 }
        val t2Blocks = state.activeBlocks().filter { it.tier == 2 }
        val pendingT2 = t1Blocks.sumOf { AcpTokenizer.countTokens(it.summary) }
        val pendingT3 = t2Blocks.sumOf { AcpTokenizer.countTokens(it.summary) }
        val maxPending = maxOf(0, pendingT1, pendingT2, pendingT3)

        var tier: Int? = null
        var reason = ""
        if (pressure) {
            val candidates = mutableListOf(1)
            if (config.tiers.enabled) candidates += listOf(2, 3)
            var best = 0
            for (candidate in candidates) {
                val pending = when (candidate) {
                    2 -> pendingT2
                    3 -> pendingT3
                    else -> pendingT1
                }
                if (pending > best) {
                    best = pending
                    tier = candidate
                }
            }
            if (tier != null && best < minPressureBenefit) tier = null
            val label = if (emergencyOverride) "EMERGENCY" else "OVER-LIMIT"
            reason = when {
                tier != null -> {
                    if (tier == 1) {
                        "$label T1: max effective pending $best, usage ${Math.round(usage * 100)}%"
                    } else {
                        "$label T$tier distill: max pending $best (T1 effective $pendingT1, T2 $pendingT2, T3 $pendingT3), usage ${Math.round(usage * 100)}%"
                    }
                }
                maxPending == 0 -> "$label: usage ${Math.round(usage * 100)}% but no tier has effective compressible content (T1 effective $pendingT1, T2 $pendingT2, T3 $pendingT3) — nudge suppressed to avoid offering ranges below minCompressRange"
                else -> "$label: usage ${Math.round(usage * 100)}% but max pending $maxPending < min benefit $minPressureBenefit tokens (T1 effective $pendingT1, T2 $pendingT2, T3 $pendingT3) — suppressed: rewriting below the benefit floor reclaims almost nothing while usage stays high; truncate.threshold remains the safety valve"
            }
        } else {
            val readyT1 = pendingT1 >= nudgeGrowthTokens
            val t2Ready = config.tiers.enabled && (
                t1Blocks.size >= config.tiers.tier2Trigger ||
                    (pendingT2 >= Math.round(nudgeGrowthTokens * config.nudge.tier2GrowthMultiplier).toInt() && pendingT2 > pendingT1)
                )
            val t3Ready = config.tiers.enabled && (
                t2Blocks.size >= config.tiers.tier3Trigger ||
                    (pendingT3 >= Math.round(nudgeGrowthTokens * config.nudge.tier2GrowthMultiplier).toInt() && pendingT3 > pendingT2 && pendingT3 > pendingT1)
                )
            val growthReady = growthSinceReference >= growthFloor
            if (growthReady && readyT1) {
                tier = 1
                reason = "T1 effective $pendingT1 >= $nudgeGrowthTokens, growth $growthSinceReference, usage ${Math.round(usage * 100)}%"
            } else if (growthReady && t2Ready) {
                tier = 2
                reason = "T2 distill ready: ${t1Blocks.size} tier-1 blocks ($pendingT2 tokens), usage ${Math.round(usage * 100)}%"
            } else if (growthReady && t3Ready) {
                tier = 3
                reason = "T3 condense ready: ${t2Blocks.size} tier-2 blocks ($pendingT3 tokens), usage ${Math.round(usage * 100)}%"
            } else {
                val pendingShort = maxPending < nudgeGrowthTokens
                val growthShort = growthSinceReference < growthFloor
                val parts = mutableListOf<String>()
                if (pendingShort) parts += "max compressible $maxPending < threshold $nudgeGrowthTokens"
                if (growthShort) parts += "growth $growthSinceReference < floor $growthFloor"
                if (parts.isEmpty()) parts += "max compressible $maxPending, growth $growthSinceReference"
                reason = parts.joinToString("; ")
            }
        }

        val cooldown = config.nudge.frequency > 0 && !emergencyOverride &&
            state.turn - state.nudge.lastInjectTurn < config.nudge.frequency
        val active = state.activeBlocks()
        return Nudge(
            shouldInject = tier != null && !cooldown,
            reason = if (cooldown && tier != null) "$reason (cooldown ${state.turn - state.nudge.lastInjectTurn}/${config.nudge.frequency} turns)" else reason,
            compressibleRanges = effectiveRanges,
            protectedRanges = emptyList(),
            activeBlockSpans = active.mapNotNull { block ->
                val start = block.startRef
                val end = block.endRef
                if (start != null && end != null) BlockSpan(block.blockId, block.tier, start, end) else null
            },
            tierTargetBlocks = when (tier) {
                1 -> emptyList()
                2 -> t1Blocks
                3 -> t2Blocks
                else -> emptyList()
            },
            contextUsage = usage,
            tier = tier,
            breakdown = NudgeBreakdown(
                usage = usage,
                growth = growthSinceReference,
                growthReference = growthReference,
                effectiveThreshold = effectiveThreshold,
                nudgeGrowthTokens = nudgeGrowthTokens,
                growthFloor = growthFloor,
                hasPendingNudge = if (hasPendingNudge) 1 else 0,
                overLimit = if (overLimit) 1 else 0,
                emergencyOverride = if (emergencyOverride) 1 else 0,
                minPressureBenefit = minPressureBenefit,
                pendingT1 = pendingT1,
                pendingT2 = pendingT2,
                pendingT3 = pendingT3,
                maxPending = maxPending,
            ),
            contextBreakdown = contextBreakdown(messages, tokenCount, growthSinceReference),
        )
    }

    private fun contextBreakdown(
        messages: List<AcpCoreMessage>,
        total: Int,
        growth: Int,
    ): ContextBreakdown {
        var system = 0
        var tool = 0
        var summaries = 0
        var code = 0
        var text = 0
        for (message in messages) {
            val tokens = AcpTokenizer.countMessageTokens(message)
            when {
                message.text.startsWith(SUMMARY_HEADER) -> summaries += tokens
                message.isToolMessage -> tool += tokens
                message.role == AcpRole.SYSTEM -> system += tokens
                message.text.contains("```") -> code += tokens
                else -> text += tokens
            }
        }
        return ContextBreakdown(
            system = system,
            tool = tool,
            summaries = summaries,
            code = code,
            text = text,
            total = total,
            growth = growth,
        )
    }

    companion object {
        const val SUMMARY_HEADER = "[Compressed conversation section]"
        const val SUMMARY_ID_PREFIX = "acp_summary_"
        const val TRUNCATION_MARKER = "[truncated for context space]"
        const val KEEP_LAST_ORPHANED = 2
        const val MIN_TRUNCATE_TOKENS = 1000
        const val KEEP_PREFIX_CHARS = 2000
        const val KEEP_SUFFIX_CHARS = 2000
    }
}
