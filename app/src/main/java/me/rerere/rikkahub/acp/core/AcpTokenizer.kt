package me.rerere.rikkahub.acp.core

import kotlin.math.ceil

/**
 * 精确移植 acp-kernel 的 defaultCountTokens：
 * CJK 字符按 1 token，其余按 4 字符 1 token。
 *
 * 不用 jtokkit/o200k，否则 nudge 触发时机和 pi 不一致。
 */
object AcpTokenizer {
    private val CJK = Regex("[\\u4e00-\\u9fff\\u3040-\\u30ff\\uac00-\\ud7af]")

    fun countTokens(text: String): Int {
        if (text.isEmpty()) return 0
        val cjkCount = CJK.findAll(text).count()
        return cjkCount + ceil((text.length - cjkCount) / 4.0).toInt()
    }

    fun countMessageTokens(message: AcpCoreMessage): Int =
        countTokens(message.text) + message.thinkingTokens.coerceAtLeast(0)

    /** 对齐 pi 的 estimateTokens：跳过 compress 调用与已覆盖消息，额外加图片/思考。 */
    fun estimateTokens(
        messages: List<AcpCoreMessage>,
        coveredIds: Set<String> = emptySet(),
        imageTokensById: Map<String, Int> = emptyMap(),
    ): Int {
        var total = 0
        for (message in messages) {
            if (message.toolName == "compress") continue
            if (message.id in coveredIds) continue
            total += countTokens(message.text)
            total += message.thinkingTokens.coerceAtLeast(0)
            total += imageTokensById[message.id] ?: 0
        }
        return total
    }
}
