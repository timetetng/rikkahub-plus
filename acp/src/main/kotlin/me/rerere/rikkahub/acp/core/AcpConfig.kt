package me.rerere.rikkahub.acp.core

import kotlinx.serialization.Serializable

/**
 * 只放 acp-kernel 的压缩相关配置；默认值对齐 0.0.98 / billion-context-pi 0.1.83。
 * 宿主设置后面通过 copy() 覆盖。
 */
@Serializable
data class AcpConfig(
    val modelContextLimit: Int = DEFAULT_MODEL_CONTEXT_LIMIT,
    val tiers: AcpTierConfig = AcpTierConfig(),
    val nudge: AcpNudgeConfig = AcpNudgeConfig(),
    val promotionThreshold: Int = 5,
    val truncate: AcpTruncateConfig = AcpTruncateConfig(),
    val compress: AcpCompressConfig = AcpCompressConfig(),
    /** 工具名模式；命中的 call+result 全部硬保护。 */
    val protectedTools: List<String> = emptyList(),
    /** 只保护最近一次 call+result 的工具名模式。 */
    val protectedLatestTools: List<String> = emptyList(),
    /** 从“最近保护”里移除的工具名；让 read/bash 结果立即可压。 */
    val neverPreserveRecentTools: List<String> = DEFAULT_NEVER_PRESERVE_RECENT_TOOLS,
    /** 正向配对：从内核默认排除表里移除；一般留空。 */
    val preserveRecentTools: List<String> = emptyList(),
    val preserveRecentMessages: Int = 5,
    val preserveRecentTokens: Int = 5_000,
    val reasoning: AcpReasoningConfig = AcpReasoningConfig(),
    /** 输出预留上限（窗口比例），默认 25%。 */
    val outputHeadroomMaxPct: Double = 0.25,
) {
    companion object {
        const val DEFAULT_MODEL_CONTEXT_LIMIT = 150_000
        val DEFAULT_NEVER_PRESERVE_RECENT_TOOLS =
            listOf("decompress", "search_context", "read", "bash")
    }
}

@Serializable
data class AcpTierConfig(
    val enabled: Boolean = true,
    val tier2Trigger: Int = 1_000,
    val tier3Trigger: Int = 2_000,
)

@Serializable
data class AcpNudgeConfig(
    val enabled: Boolean = true,
    val maxContextLimitPct: Double = 0.75,
    val minContextLimitPct: Double = 0.45,
    val frequency: Int = 5,
    val iterationThreshold: Int = 15,
    val force: String = "soft",
    val growthRatio: Double = 0.05,
    val growthFloor: Int = 50_000,
    val growthCap: Int = 50_000,
    val minGrowthFloor: Int = 20_000,
    val minGrowthRatio: Double = 0.45,
    val emergencyThresholdPct: Double = 0.95,
    val tier2GrowthMultiplier: Double = 1.5,
)

@Serializable
data class AcpTruncateConfig(
    val threshold: Double = 0.95,
    val terminalEscapeAfter: Int = 3,
)

@Serializable
data class AcpCompressConfig(
    /** 单位是 chars（pi 的 mergeRangesToThreshold 用 rangeChars 比较）。 */
    val minCompressRange: Int = 5_000,
    val maxSummaryLength: Int = 20_000,
    val minSummaryLength: Int = 50,
)

@Serializable
data class AcpReasoningConfig(
    val drop: Boolean = true,
    val threshold: Int = 2_048,
)

fun defaultAcpConfig(
    modelContextLimit: Int = AcpConfig.DEFAULT_MODEL_CONTEXT_LIMIT,
    overrides: AcpConfig = AcpConfig(),
): AcpConfig = overrides.copy(modelContextLimit = modelContextLimit)
