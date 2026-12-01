package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage

/**
 * 上下文占用（tokens）的唯一口径，UI 上下文仪表和 ACP status/nudge 都用它。
 *
 * 优先取最近一条带 usage 的 assistant 消息的 contextTokens；
 * 没有 contextTokens 时退回单次请求的 promptTokens。
 */
fun List<UIMessage>.contextTokensFromUsage(): Int? =
    asReversed()
        .asSequence()
        .filter { it.role == MessageRole.ASSISTANT }
        .mapNotNull { message ->
            message.usage?.let { usage ->
                usage.contextTokens.takeIf { it > 0 }
                    ?: usage.promptTokens.takeIf { it > 0 && usage.calls <= 1 }
            }
        }
        .firstOrNull()
