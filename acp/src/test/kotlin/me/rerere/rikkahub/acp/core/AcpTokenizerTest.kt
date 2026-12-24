package me.rerere.rikkahub.acp.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AcpTokenizerTest {

    @Test
    fun `counts cjk as one token and latin as four chars per token`() {
        assertEquals(0, AcpTokenizer.countTokens(""))
        assertEquals(2, AcpTokenizer.countTokens("hello"))
        assertEquals(3, AcpTokenizer.countTokens("中文abc"))
        assertEquals(4, AcpTokenizer.countTokens("中文中文"))
    }

    @Test
    fun `message tokens include thinking`() {
        val message = AcpCoreMessage(
            id = "m1",
            role = AcpRole.ASSISTANT,
            contentType = AcpContentType.TEXT,
            text = "hello",
            thinkingTokens = 7,
        )
        assertEquals(9, AcpTokenizer.countMessageTokens(message))
    }

    @Test
    fun `estimate skips compress calls and covered ids`() {
        val messages = listOf(
            AcpCoreMessage("a", AcpRole.USER, AcpContentType.TEXT, "hello"),
            AcpCoreMessage("b", AcpRole.ASSISTANT, AcpContentType.TOOL_CALL, "x", toolName = "compress"),
            AcpCoreMessage("c", AcpRole.USER, AcpContentType.TEXT, "中文"),
        )
        assertEquals(4, AcpTokenizer.estimateTokens(messages))
        assertEquals(0, AcpTokenizer.estimateTokens(messages, coveredIds = setOf("a", "c")))
    }
}
