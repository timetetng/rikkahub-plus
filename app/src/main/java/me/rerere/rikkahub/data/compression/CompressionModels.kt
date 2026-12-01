package me.rerere.rikkahub.data.compression

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * 每个会话一份的压缩状态（侧车 JSON，不进数据库）。
 *
 * 原始消息永远不改；这里只记录「哪一段消息被摘要成了哪个 block」。
 */
@Serializable
data class CompressionState(
    val version: Int = 1,
    val blocks: List<CompressionBlock> = emptyList(),
    /** 最近一次 provider 回报的上下文占用，用于上下文条校准。 */
    val lastProviderUsage: UsageAnchor? = null,
    /** acp_rule 记录的持久规则；硬保护，不参与压缩。 */
    val rules: List<RuleRecord> = emptyList(),
    /** 规则 id 单调递增，删除后也不复用。 */
    val nextRuleId: Int = 1,
    val updatedAt: Long = 0L,
) {
    fun activeBlocks(): List<CompressionBlock> = blocks.filter { it.active }
}

@Serializable
data class RuleRecord(
    val id: String,
    val text: String,
)

@Serializable
data class CompressionBlock(
    /** b1、b2……只用于展示/工具引用。 */
    val id: String,
    /** T1 摘要；字段先留好，P2 再做 T2/T3 蒸馏。 */
    val tier: Int = 1,
    val startMessageId: Uuid,
    val endMessageId: Uuid,
    /** 创建时的消息顺序，用于校验与排序。 */
    val startIndex: Int,
    val endIndex: Int,
    val topic: String,
    val summary: String,
    val originalTokens: Int,
    val summaryTokens: Int,
    val sourceCount: Int,
    val createdAt: Long,
    /** 解压 = false；块保留，方便审计/再压缩。 */
    val active: Boolean = true,
) {
    val savingsTokens: Int get() = (originalTokens - summaryTokens).coerceAtLeast(0)
}

@Serializable
data class UsageAnchor(
    val afterMessageId: Uuid? = null,
    val contextTokens: Int = 0,
    val at: Long = 0L,
)
