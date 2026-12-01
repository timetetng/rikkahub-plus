package me.rerere.ai.core

import kotlinx.serialization.Serializable

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val totalTokens: Int = 0,
    /** 最近一次请求的 prompt 大小（当前上下文占用），用于上下文条。 */
    val contextTokens: Int = 0,
    /** 本回合实际调用模型次数（跨工具轮次累计）。 */
    val calls: Int = 1,
)

/**
 * 流式合并：同一个请求里多个 usage chunk 是「替换」语义，不是相加。
 * 例：provider 先回 promptTokens，再回 completionTokens，最后回 total。
 */
fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val promptTokens = if (other.promptTokens > 0) {
        other.promptTokens
    } else {
        this?.promptTokens ?: 0
    }
    val completionTokens = if (other.completionTokens > 0) {
        other.completionTokens
    } else {
        this?.completionTokens ?: 0
    }
    val totalTokens = promptTokens + completionTokens
    val cachedTokens = if (other.cachedTokens > 0) {
        other.cachedTokens
    } else {
        this?.cachedTokens ?: 0
    }
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = totalTokens,
        cachedTokens = cachedTokens,
        contextTokens = if (other.promptTokens > 0) other.promptTokens else this?.contextTokens ?: 0,
        calls = this?.calls ?: other.calls,
    )
}

/**
 * 跨工具轮次累计：一个用户回合里 agent 可能调 5–20 次模型，
 * prompt/completion 要相加（整回合口径），contextTokens 取最新一次（当前上下文占用）。
 */
fun TokenUsage?.accumulate(other: TokenUsage): TokenUsage {
    val base = this
    val otherTotal = if (other.totalTokens > 0) {
        other.totalTokens
    } else {
        other.promptTokens + other.completionTokens
    }
    return TokenUsage(
        promptTokens = (base?.promptTokens ?: 0) + other.promptTokens,
        completionTokens = (base?.completionTokens ?: 0) + other.completionTokens,
        cachedTokens = (base?.cachedTokens ?: 0) + other.cachedTokens,
        totalTokens = (base?.totalTokens ?: 0) + otherTotal,
        contextTokens = if (other.promptTokens > 0) other.promptTokens else base?.contextTokens ?: 0,
        calls = (base?.calls ?: 0) + (if (other.calls > 0) other.calls else 1),
    )
}
