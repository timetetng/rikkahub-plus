package me.rerere.rikkahub.data.compression

import java.nio.file.Files
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressionEngineTest {

    private val conversationId = Uuid.random()

    private fun newEngine(): CompressionEngine =
        CompressionEngine(CompressionStore(Files.createTempDirectory("compression-test").toFile()))

    private fun messages(count: Int = 10): List<UIMessage> = (0 until count).map { index ->
        UIMessage(
            role = if (index % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("message-$index")),
        )
    }

    @Test
    fun `applyView replaces a block and keeps original messages`() {
        val engine = newEngine()
        val messages = messages()
        val block = engine.addBlock(
            conversationId,
            messages,
            CompressionEngine.CompressRange(0, 3, 120),
            summary = "summary of the first four messages",
            topic = "setup",
        )
        assertNotNull(block)

        val view = engine.applyView(
            conversationId = conversationId,
            messages = messages,
            keepRecentMessages = 2,
            keepRecentTokens = 1,
        )

        assertEquals(7, view.size)
        val first = view.first().parts.first() as UIMessagePart.Text
        assertTrue(first.text.contains("summary of the first four messages"))
        assertEquals("message-0", (messages.first().parts.first() as UIMessagePart.Text).text)
    }

    @Test
    fun `deactivated block restores originals`() {
        val engine = newEngine()
        val messages = messages()
        val block = engine.addBlock(
            conversationId,
            messages,
            CompressionEngine.CompressRange(0, 3, 120),
            summary = "summary",
            topic = "setup",
        )!!

        engine.deactivateBlock(conversationId, block.id)
        val view = engine.applyView(
            conversationId = conversationId,
            messages = messages,
            keepRecentMessages = 2,
            keepRecentTokens = 1,
        )

        assertEquals(messages.size, view.size)
        assertEquals(messages.map { it.id }, view.map { it.id })
    }

    @Test
    fun `overlapping block is rejected`() {
        val engine = newEngine()
        val messages = messages()
        engine.addBlock(
            conversationId,
            messages,
            CompressionEngine.CompressRange(0, 3, 120),
            summary = "first",
            topic = "a",
        )
        val second = engine.addBlock(
            conversationId,
            messages,
            CompressionEngine.CompressRange(2, 5, 120),
            summary = "second",
            topic = "b",
        )

        assertEquals(null, second)
    }

    @Test
    fun `canCompress protects last user and recent window`() {
        val engine = newEngine()
        val messages = messages()

        assertFalse(
            engine.canCompress(
                conversationId, messages, 8, 9,
                keepRecentMessages = 2, keepRecentTokens = 1,
            )
        )
        assertFalse(
            engine.canCompress(
                conversationId, messages, 0, 9,
                keepRecentMessages = 2, keepRecentTokens = 1,
            )
        )
        assertTrue(
            engine.canCompress(
                conversationId, messages, 0, 3,
                keepRecentMessages = 2, keepRecentTokens = 1,
            )
        )
    }

    @Test
    fun `selectRanges skips protected tail`() {
        val engine = newEngine()
        val messages = messages()
        val ranges = engine.selectRanges(
            conversationId = conversationId,
            messages = messages,
            desiredTokens = 10_000,
            keepRecentMessages = 2,
            keepRecentTokens = 1,
        )

        assertEquals(1, ranges.size)
        assertEquals(0, ranges.first().startIndex)
        assertEquals(7, ranges.first().endIndex)
    }

    @Test
    fun `emergencyTrim keeps the tail`() {
        val engine = newEngine()
        val messages = messages()
        val trimmed = engine.emergencyTrim(messages, maxTokens = 5, keepTail = 2)

        assertTrue(trimmed.size < messages.size)
        assertEquals(messages.last().id, trimmed.last().id)
    }

    @Test
    fun `acp_rule records trims and rejects duplicates`() {
        val engine = newEngine()

        val first = engine.addRule(conversationId, "  always run tests  ")
        assertEquals("rule1", first.rule?.id)
        assertEquals("always run tests", first.rule?.text)
        assertEquals(1, engine.listRules(conversationId).size)

        val duplicate = engine.addRule(conversationId, "always run tests")
        assertNotNull(duplicate.error)
        assertEquals(1, engine.listRules(conversationId).size)

        assertNotNull(engine.addRule(conversationId, "   ").error)
        assertNotNull(engine.addRule(conversationId, "x".repeat(301)).error)
    }

    @Test
    fun `acp_rule messages are hard protected from compression`() {
        val engine = newEngine()
        val base = messages()
        val ruleMessage = base[0].copy(
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "rule-call",
                    toolName = CompressionEngine.RULE_TOOL_NAME,
                    input = "{\"rule\":\"keep me\"}",
                )
            )
        )
        val messages = listOf(ruleMessage) + base.drop(1)

        assertFalse(
            engine.canCompress(
                conversationId, messages, 0, 3,
                keepRecentMessages = 2, keepRecentTokens = 1,
            )
        )

        // 即使先写入了块，applyView 也要跳过包含 rule 调用的区间
        engine.addBlock(
            conversationId,
            messages,
            CompressionEngine.CompressRange(0, 3, 120),
            summary = "should not be used",
            topic = "protected",
        )
        val view = engine.applyView(
            conversationId = conversationId,
            messages = messages,
            keepRecentMessages = 2,
            keepRecentTokens = 1,
        )
        assertEquals(messages.map { it.id }, view.map { it.id })

        // 紧急裁剪也不能丢 rule 消息
        val trimmed = engine.emergencyTrim(messages, maxTokens = 1, keepTail = 2)
        assertTrue(trimmed.any { it.id == ruleMessage.id })
    }
}
