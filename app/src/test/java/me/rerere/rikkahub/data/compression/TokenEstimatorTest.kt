package me.rerere.rikkahub.data.compression

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenEstimatorTest {

    @Test
    fun `tool output is counted`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = "env_exec",
                    input = """{"command":"ls"}""",
                    output = listOf(UIMessagePart.Text("x".repeat(4000))),
                )
            ),
        )

        val tokens = TokenEstimator.estimateMessages(listOf(message))
        // 4000 个 ASCII 字符 ≈ 1000 tokens；旧实现只数 Text part，会得到 4
        assertTrue(tokens > 500)
    }

    @Test
    fun `image has fixed cost`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Image("data:image/png;base64,xxx")),
        )
        assertTrue(TokenEstimator.estimateMessages(listOf(message)) >= TokenEstimator.IMAGE_TOKENS)
    }

    @Test
    fun `tool schema is counted`() {
        val tool = Tool(
            name = "read",
            description = "Read a file from disk",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("path", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("path"),
                )
            },
            execute = { emptyList() },
        )

        assertTrue(TokenEstimator.estimateTools(listOf(tool)) > 5)
    }

    @Test
    fun `cjk and ascii estimates are sane`() {
        val zh = TokenEstimator.estimateText("你好世界")
        val en = TokenEstimator.estimateText("hello world")
        assertTrue("zh=$zh", zh in 2..10)
        assertTrue("en=$en", en in 1..5)
    }
}
