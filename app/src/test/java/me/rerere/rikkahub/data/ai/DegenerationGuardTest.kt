package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DegenerationGuardTest {

    private fun assistant(vararg parts: UIMessagePart) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList(),
    )

    @Test
    fun `phrase repeated many times is truncated`() {
        val text = "输出。a\n\n" + "输出。a\n\n".repeat(99)
        val result = DegenerationGuard.findDegeneration(text)
        assertNotNull("应命中短语重复", result)
        val (index, reason) = result!!
        assertTrue("退化起点应在开头附近，实际 $index", index <= 8)
        assertTrue(reason, reason.startsWith("phrase-repeat"))
    }

    @Test
    fun `codepoint run is truncated`() {
        val text = "开始" + "【".repeat(4655)
        val result = DegenerationGuard.findDegeneration(text)
        assertNotNull(result)
        val (index, reason) = result!!
        assertEquals(2, index)
        assertTrue(reason, reason.startsWith("codepoint-run"))
    }

    @Test
    fun `normal chinese text with ellipsis is untouched`() {
        val text = "主人等等，我重算一遍……嗯，结果是 3.14。\n" +
            "然后我又检查了第二个文件，也没问题。\n" +
            "--------------------------------\n" +
            "……你说什么？\n" +
            "好的，那我再试一次。"
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `markdown separator is not degeneration`() {
        val text = "第一部分\n" + "-".repeat(60) + "\n" + "第二部分\n" + "=".repeat(60)
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `indented code block is not degeneration`() {
        val code = (1..20).joinToString("\n") { "    val x$it = compute($it)" }
        assertNull(DegenerationGuard.findDegeneration(code))
    }

    @Test
    fun `repetition at the tail of a huge message is detected`() {
        // 只扫尾部窗口：前面几万字正常内容不影响判定
        val noise = "前文内容。".repeat(3_000)
        val text = noise + "输出。a\n\n".repeat(50)
        assertNotNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `repetition far before the tail window is not rescanned`() {
        // 退化只发生在生成末尾；20K 窗口之外的旧内容每次重扫会拖慢流式输出
        val text = "【".repeat(300) + "\n" + (1..3_000).joinToString("\n") { "第 $it 行内容" }
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `rotating short lines are degeneration`() {
        // 几种短句轮换：短语匹配抓不到，只能靠行级复读
        val text = (1..240).joinToString("\n") { i ->
            when (i % 4) {
                0 -> "好。a"
                1 -> "输出。a"
                2 -> "执行。a"
                else -> "——a"
            }
        }
        val result = DegenerationGuard.findDegeneration(text)
        assertNotNull(result)
        assertTrue(result!!.second, result.second.startsWith("line-repeat"))
    }

    @Test
    fun `repeated closing braces are not degeneration`() {
        // 收尾括号：只有一种行，交给短语复读；纯标点不算退化
        val text = (1..300).joinToString("\n") { "    }" }
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `numbered bullet list is not degeneration`() {
        val text = (1..80).joinToString("\n") { "- 第 $it 条要点内容" }
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `log lines are not degeneration`() {
        val text = (1..200).joinToString("\n") { i ->
            "2026-12-09 12:%02d:%02d INFO step %d done".format(i % 60, i % 60, i)
        }
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `table separators are not degeneration`() {
        val text = "| 列A | 列B |\n" + "|---|---|\n".repeat(20) + "| 1 | 2 |"
        assertNull(DegenerationGuard.findDegeneration(text))
    }

    @Test
    fun `scan keeps parts before the degenerate part`() {
        val msg = assistant(
            UIMessagePart.Text("先说明结论：能跑。"),
            UIMessagePart.Tool(toolCallId = "c1", toolName = "env_exec", input = "{}"),
            UIMessagePart.Text("输出。a\n\n".repeat(100)),
        )
        val result = DegenerationGuard.scan(msg)
        assertTrue(result.hit)
        // 退化 part 之前的两段保留，退化 part 被整段丢掉
        assertEquals(2, result.message.parts.size)
        assertTrue(result.message.parts[1] is UIMessagePart.Tool)
    }

    @Test
    fun `scan truncates inside the part and drops later parts`() {
        val msg = assistant(
            UIMessagePart.Text("开头正常。" + "【".repeat(300)),
            UIMessagePart.Tool(toolCallId = "c1", toolName = "env_exec", input = "{}"),
        )
        val result = DegenerationGuard.scan(msg)
        assertTrue(result.hit)
        assertEquals(1, result.message.parts.size)
        val kept = result.message.parts[0] as UIMessagePart.Text
        assertEquals("开头正常。", kept.text)
    }

    @Test
    fun `clean message is not modified`() {
        val msg = assistant(UIMessagePart.Text("这是一段很正常的中文回复，没有复读。"))
        val result = DegenerationGuard.scan(msg)
        assertFalse(result.hit)
        assertEquals(msg, result.message)
    }
}
