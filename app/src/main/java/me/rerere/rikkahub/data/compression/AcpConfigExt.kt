package me.rerere.rikkahub.data.compression

import me.rerere.rikkahub.acp.core.AcpConfig
import me.rerere.rikkahub.acp.core.AcpNudgeConfig
import me.rerere.rikkahub.data.datastore.Settings

/**
 * 把用户设置映射进 ACP 内核配置。
 * 阈值/目标线用设置里的百分数；保留最近消息/tokens 直接透传。
 */
fun Settings.toAcpConfig(): AcpConfig = AcpConfig(
    modelContextLimit = contextWindowTokens,
    preserveRecentMessages = compressKeepRecentMessages,
    preserveRecentTokens = compressKeepRecentTokens,
    nudge = AcpNudgeConfig(
        enabled = contextCompressionEnabled,
        maxContextLimitPct = (compressThresholdPercent / 100.0).coerceIn(0.1, 1.5),
        minContextLimitPct = (compressTargetPercent / 100.0).coerceIn(0.05, 1.0),
        frequency = acpNudgeFrequency.coerceIn(0, 100),
    ),
)
