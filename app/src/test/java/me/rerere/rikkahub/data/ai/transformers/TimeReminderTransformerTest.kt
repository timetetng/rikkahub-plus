package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class TimeReminderTransformerTest {

    private fun userMessage(text: String) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun getMessageText(msg: UIMessage): String =
        msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `append reminder at end instead of before first user message`() {
        val messages = listOf(userMessage("Hello"), userMessage("World"))
        val nowMs = 1771725600000L
        val result = appendTimeReminder(messages, nowMs)
        assertEquals(3, result.size)
        assertEquals("Hello", getMessageText(result[0]))
        assertEquals("World", getMessageText(result[1]))
        assertTrue(result.last().role == MessageRole.USER)
        assertTrue(getMessageText(result.last()).startsWith("<time_reminder>Current time: "))
    }

    @Test
    fun `reminder text uses minute precision in system zone`() {
        val nowMs = 1771725600000L
        val result = appendTimeReminder(listOf(userMessage("Hi")), nowMs)
        val text = getMessageText(result.last())
        val zoned = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
        val expected = zoned.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        assertTrue(text.contains(expected))
        assertTrue(text.endsWith("</time_reminder>"))
        assertFalse(text.contains("since last message"))
    }

    @Test
    fun `empty messages stay empty`() {
        val result = appendTimeReminder(emptyList(), 1771725600000L)
        assertEquals(0, result.size)
    }

    @Test
    fun `throttle allows first injection then blocks within interval`() {
        assertTrue(shouldInjectTimeReminder(1_000_000L, null))
        assertFalse(shouldInjectTimeReminder(1_000_000L, 1_000_000L - 1))
        assertFalse(shouldInjectTimeReminder(1_000_000L, 1_000_000L - TIME_REMINDER_REFRESH_INTERVAL_MS + 1))
        // 满 10 分钟才再注入
        assertTrue(shouldInjectTimeReminder(1_000_000L, 1_000_000L - TIME_REMINDER_REFRESH_INTERVAL_MS))
        // 时钟回拨不卡死
        assertTrue(shouldInjectTimeReminder(1_000_000L, 2_000_000L))
    }
}
