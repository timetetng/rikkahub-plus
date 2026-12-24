package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOutputBudgetTest {

    @Test
    fun `headTail keeps head and tail`() {
        val text = (1..2000).joinToString("\n") { "line-$it" }
        val capped = ToolOutputBudget.headTail(text, maxBytes = 4096, maxLines = 200)

        assertTrue(capped.truncated)
        assertTrue(capped.text.length < text.length)
        assertTrue(capped.text.contains("line-1\n"))
        assertTrue(capped.text.contains("line-2000"))
        assertTrue(capped.text.contains("omitted"))
        assertTrue(capped.omittedLines > 0)
    }

    @Test
    fun `headTail leaves small text untouched`() {
        val text = "hello\nworld"
        val capped = ToolOutputBudget.headTail(text)
        assertEquals(text, capped.text)
        assertFalse(capped.truncated)
    }

    @Test
    fun `tail keeps the end of output`() {
        val text = (1..2000).joinToString("\n") { "line-$it" }
        val capped = ToolOutputBudget.tail(text, maxBytes = 4096, maxLines = 100)

        assertTrue(capped.truncated)
        assertTrue(capped.text.startsWith("[... omitted"))
        assertTrue(capped.text.contains("line-2000"))
        assertFalse(capped.text.contains("line-1\n"))
    }

    @Test
    fun `capLongLines folds a single huge line`() {
        val text = "a".repeat(10_000)
        val out = ToolOutputBudget.capLongLines(text, maxLineChars = 2000)

        assertTrue(out.length < 2500)
        assertTrue(out.contains("line truncated"))
        assertTrue(out.startsWith("a"))
        assertTrue(out.endsWith("a"))
    }

    @Test
    fun `enforceTurnBudget caps combined tool output`() {
        val big = "x".repeat(100_000) // ≈ 25K tokens each
        val tools = listOf(
            UIMessagePart.Tool("1", "env_exec", "{}", listOf(UIMessagePart.Text(big))),
            UIMessagePart.Tool("2", "env_exec", "{}", listOf(UIMessagePart.Text(big))),
        )

        val capped = ToolOutputBudget.enforceTurnBudget(tools)
        val totalTokens = capped
            .flatMap { it.output }
            .filterIsInstance<UIMessagePart.Text>()
            .sumOf { ToolOutputBudget.estimateTokens(it.text) }

        assertTrue("total=$totalTokens", totalTokens <= ToolOutputBudget.TURN_MAX_TOKENS + 50)
        val first = capped[0].output.first() as UIMessagePart.Text
        assertTrue(first.text.contains("turn budget"))
    }

    @Test
    fun `enforceTurnBudget keeps small batches intact`() {
        val tools = listOf(
            UIMessagePart.Tool("1", "env_exec", "{}", listOf(UIMessagePart.Text("small"))),
        )
        assertEquals(tools, ToolOutputBudget.enforceTurnBudget(tools))
    }

    @Test
    fun `estimateTokens counts cjk and ascii`() {
        assertEquals(250, ToolOutputBudget.estimateTokens("a".repeat(1000)))
        assertEquals(4, ToolOutputBudget.estimateTokens("你好世界"))
    }
}
