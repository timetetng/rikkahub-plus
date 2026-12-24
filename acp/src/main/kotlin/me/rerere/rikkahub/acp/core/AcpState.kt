package me.rerere.rikkahub.acp.core

import kotlinx.serialization.Serializable

@Serializable
data class AcpRuleRecord(
    val id: String,
    val text: String,
)

@Serializable
data class AcpNudgeState(
    val lastPerMessageNudgeTokens: Int = 0,
    val lastNudgeShownTokens: Int = 0,
    val baselineTokens: Int = 0,
    val anchors: Map<String, String> = emptyMap(),
    /** key 是 tier 数字字符串，value 是上次展示时的 tokenCount。 */
    val lastShownByTier: Map<String, Int> = emptyMap(),
    /** 上次真正注入 nudge 的 turn。 */
    val lastInjectTurn: Int = 0,
)

@Serializable
data class AcpStats(
    val tokensCompressed: Int = 0,
    val compressionCount: Int = 0,
)

@Serializable
data class AcpBlock(
    val blockId: String,
    val runId: String = "",
    val tier: Int = 1,
    val topic: String = "",
    val summary: String,
    val directMessageIds: List<String> = emptyList(),
    val effectiveMessageIds: List<String> = emptyList(),
    val directBlockIds: List<String> = emptyList(),
    val compressedTokens: Int = 0,
    val createdAt: Long = 0L,
    val survivedCount: Int = 0,
    /** young / old */
    val generation: String = "young",
    val active: Boolean = true,
    val expanded: Boolean = false,
    val restoredInline: Boolean = false,
    val compressCallId: String? = null,
    val startRef: String? = null,
    val endRef: String? = null,
)

@Serializable
data class AcpState(
    val schemaVersion: Int = 1,
    val blocks: List<AcpBlock> = emptyList(),
    val messageRefs: AcpRefMap = AcpRefMap(),
    val tokenSnapshot: Map<String, Int> = emptyMap(),
    val nudge: AcpNudgeState = AcpNudgeState(),
    val stats: AcpStats = AcpStats(),
    val rules: List<AcpRuleRecord> = emptyList(),
    val nextRuleId: Int = 1,
    val nextBlockId: Int = 1,
    val nextRunId: Int = 1,
    val terminalStreak: Int = 0,
    val lastPassIds: List<String> = emptyList(),
    val hiddenOrphanRefs: List<String> = emptyList(),
    /** 每次 processTurn +1，用于 nudge 冷却。 */
    val turn: Int = 0,
) {
    fun activeBlocks(): List<AcpBlock> = blocks.filter { it.active }

    fun coveredMessageIds(): Set<String> {
        val ids = mutableSetOf<String>()
        for (block in blocks) {
            if (!block.active) continue
            ids.addAll(block.effectiveMessageIds)
        }
        return ids
    }

    fun blockById(blockId: String): AcpBlock? = blocks.firstOrNull { it.blockId == blockId }

    fun allocateBlockId(): Pair<String, AcpState> {
        val id = "b$nextBlockId"
        return id to copy(nextBlockId = nextBlockId + 1)
    }

    fun allocateRunId(): Pair<String, AcpState> {
        val id = "r$nextRunId"
        return id to copy(nextRunId = nextRunId + 1)
    }

    /** 每次 sync 后调用：存活一轮 +1，达到阈值从 young 变 old。 */
    fun advanceSurvival(promotionThreshold: Int): AcpState {
        val threshold = promotionThreshold.coerceAtLeast(1)
        return copy(
            blocks = blocks.map { block ->
                if (!block.active) return@map block
                val survived = block.survivedCount + 1
                block.copy(
                    survivedCount = survived,
                    generation = if (survived >= threshold) "old" else block.generation,
                )
            }
        )
    }
}

fun createInitialAcpState(): AcpState = AcpState()
