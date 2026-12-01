package me.rerere.rikkahub.acp.host

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.acp.core.AcpContentType
import me.rerere.rikkahub.acp.core.AcpCoreMessage
import me.rerere.rikkahub.acp.core.AcpRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UIMessageAcpAdapterTest {

    private val messageId = Uuid.random()

    @Test
    fun `projects text and reasoning per part`() {
        val message = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "think"),
                UIMessagePart.Text("answer"),
            ),
        )

        val projection = UIMessageAcpAdapter.toCore(listOf(message))
        assertEquals(2, projection.coreMessages.size)
        assertEquals(AcpContentType.REASONING, projection.coreMessages[0].contentType)
        assertEquals(AcpContentType.TEXT, projection.coreMessages[1].contentType)
        assertTrue(projection.coreMessages[0].id.startsWith(messageId.toString()))
    }

    @Test
    fun `tool part round trips as one tool part`() {
        val message = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "read",
                    input = "{\"path\":\"a.txt\"}",
                    output = listOf(UIMessagePart.Text("file body")),
                )
            ),
        )

        val projection = UIMessageAcpAdapter.toCore(listOf(message))
        assertEquals(2, projection.coreMessages.size)
        assertEquals(AcpContentType.TOOL_CALL, projection.coreMessages[0].contentType)
        assertEquals(AcpContentType.TOOL_RESULT, projection.coreMessages[1].contentType)

        val restored = UIMessageAcpAdapter.fromCore(projection, projection.coreMessages)
        assertEquals(1, restored.size)
        val tool = restored[0].parts.single() as UIMessagePart.Tool
        assertEquals("read", tool.toolName)
        assertEquals("{\"path\":\"a.txt\"}", tool.input)
        assertEquals("file body", (tool.output.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `media is preserved when text gets ref tag`() {
        val image = UIMessagePart.Image("https://example.com/a.png")
        val message = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("look"), image),
        )

        val projection = UIMessageAcpAdapter.toCore(listOf(message))
        val tagged = projection.coreMessages.map { core ->
            if (core.contentType == AcpContentType.TEXT && !core.hasMedia) {
                core.copy(text = "<acp tokens=\"1\" type=\"text\">m00001</acp>\n" + core.text)
            } else {
                core
            }
        }

        val restored = UIMessageAcpAdapter.fromCore(projection, tagged)
        val parts = restored.single().parts
        assertEquals(2, parts.size)
        assertTrue((parts[0] as UIMessagePart.Text).text.contains("m00001"))
        assertEquals(image, parts[1])
    }

    @Test
    fun `summary core becomes system message`() {
        val summary = AcpCoreMessage(
            id = "acp_summary_b1",
            role = AcpRole.SYSTEM,
            contentType = AcpContentType.TEXT,
            text = "[Compressed conversation section]\nsummary",
        )

        val restored = UIMessageAcpAdapter.fromCore(
            UIMessageAcpAdapter.Projection(emptyList(), emptyMap()),
            listOf(summary),
        )
        assertEquals(1, restored.size)
        assertEquals(MessageRole.SYSTEM, restored[0].role)
        assertTrue((restored[0].parts.single() as UIMessagePart.Text).text.contains("Compressed"))
    }
}
