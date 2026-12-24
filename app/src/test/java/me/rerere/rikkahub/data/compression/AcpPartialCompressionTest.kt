package me.rerere.rikkahub.data.compression

import java.nio.file.Files
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.acp.core.AcpConfig
import me.rerere.rikkahub.acp.core.AcpPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpPartialCompressionTest {
    private val store = AcpStore(Files.createTempDirectory("acp-partial-test").toFile())
    private val runtime = AcpRuntime(store)
    private val config = AcpConfig(
        preserveRecentMessages = 0,
        preserveRecentTokens = 0,
    )

    private fun tool(callId: String, output: String) = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = "env_exec",
        input = "{\"command\":\"$callId\"}",
        output = listOf(UIMessagePart.Text(output)),
    )

    @Test
    fun `new parts appended to a compressed live assistant message stay visible`() {
        val conversationId = Uuid.random()
        val user = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("fix the bug")),
        )
        val assistantId = Uuid.random()
        val assistant = UIMessage(
            id = assistantId,
            role = MessageRole.ASSISTANT,
            parts = listOf(tool("call-0", "result-0"), tool("call-1", "result-1")),
        )

        runtime.process(conversationId, listOf(user, assistant), config)
        val state = runtime.loadState(conversationId)
        val startRef = state.messageRefs.byRaw["$assistantId#c0"]
        val endRef = state.messageRefs.byRaw["$assistantId#o1"]
        assertTrue("refs assigned for compressed range", startRef != null && endRef != null)

        val applied = runtime.applyCompression(
            conversationId,
            listOf(user, assistant),
            config,
            listOf(
                AcpPipeline.RangeSpec(
                    startRef = startRef!!,
                    endRef = endRef!!,
                    summary = "compressed two tool steps",
                    topic = "progress",
                )
            ),
        )
        assertEquals(emptyList<String>(), applied.errors)
        assertEquals(1, applied.blocksCreated)

        val extended = assistant.copy(parts = assistant.parts + tool("call-2", "result-2"))
        val view = runtime.process(conversationId, listOf(user, extended), config).messages

        val toolParts = view.flatMap { m -> m.parts.filterIsInstance<UIMessagePart.Tool>() }
        assertEquals(listOf("call-2"), toolParts.map { it.toolCallId })
        val result2 = toolParts.single().output.filterIsInstance<UIMessagePart.Text>()
            .joinToString { it.text }
        assertTrue(result2.contains("result-2"))
        assertTrue(view.any { m -> m.parts.any { it is UIMessagePart.Text && it.text.contains("compressed two tool steps") } })
        assertFalse(view.any { m -> m.parts.any { it is UIMessagePart.Text && it.text.contains("result-0") } })
    }
}
