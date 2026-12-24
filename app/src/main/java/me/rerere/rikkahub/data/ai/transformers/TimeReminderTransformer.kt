package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.UIMessage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal const val TIME_REMINDER_REFRESH_INTERVAL_MS = 10 * 60 * 1000L // 同一会话两次注入的最小间隔

/**
 * 时间提醒注入转换器
 *
 * 在消息列表末尾追加一条 <time_reminder>，只进发送视图，不落库。
 * 放末尾而不插在 user 消息前：动态时间只改尾部，不破坏前缀缓存
 * （插在第一条 user 前每次请求的时间字符串都不同，整个前缀缓存会失效）。
 */
object TimeReminderTransformer : InputMessageTransformer {
    private val lastInjectedAtMs = ConcurrentHashMap<String, Long>()

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.assistant.enableTimeReminder) return messages
        if (messages.isEmpty()) return messages
        val nowMs = System.currentTimeMillis()
        val key = ctx.conversationId?.toString() ?: ""
        if (!shouldInjectTimeReminder(nowMs, lastInjectedAtMs[key])) return messages
        lastInjectedAtMs[key] = nowMs
        return appendTimeReminder(messages, nowMs)
    }
}

/** 距上次注入满 [TIME_REMINDER_REFRESH_INTERVAL_MS]（或从未注入、时钟回拨）才注入。 */
internal fun shouldInjectTimeReminder(nowMs: Long, lastInjectedAtMs: Long?): Boolean =
    lastInjectedAtMs == null || nowMs < lastInjectedAtMs ||
        nowMs - lastInjectedAtMs >= TIME_REMINDER_REFRESH_INTERVAL_MS

/** 在消息列表末尾追加 <time_reminder>（分钟粒度）。 */
internal fun appendTimeReminder(messages: List<UIMessage>, nowMs: Long): List<UIMessage> {
    if (messages.isEmpty()) return messages
    val zoned = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
    val dayOfWeek = zoned.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
    val timeStr = zoned.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    val content = "<time_reminder>Current time: $dayOfWeek, $timeStr</time_reminder>"
    return messages + UIMessage.user(content)
}
