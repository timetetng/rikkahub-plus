package me.rerere.ai.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class TokenUsageTest {

    @Test
    fun `accumulate adds across tool rounds`() {
        val acc = (null as TokenUsage?)
            .accumulate(TokenUsage(promptTokens = 100, completionTokens = 10, totalTokens = 110))
            .accumulate(TokenUsage(promptTokens = 200, completionTokens = 20, totalTokens = 220))
            .accumulate(TokenUsage(promptTokens = 300, completionTokens = 30, totalTokens = 330))

        assertEquals(600, acc.promptTokens)
        assertEquals(60, acc.completionTokens)
        assertEquals(660, acc.totalTokens)
        assertEquals(300, acc.contextTokens)
        assertEquals(3, acc.calls)
    }

    @Test
    fun `merge keeps latest streaming value`() {
        val merged = (null as TokenUsage?).merge(TokenUsage(promptTokens = 100))
            .merge(TokenUsage(completionTokens = 20))

        assertEquals(100, merged.promptTokens)
        assertEquals(20, merged.completionTokens)
        assertEquals(120, merged.totalTokens)
        assertEquals(1, merged.calls)
    }

    @Test
    fun `old json without new fields deserializes`() {
        val json = Json { ignoreUnknownKeys = true }
        val usage = json.decodeFromString<TokenUsage>(
            """{"promptTokens":10,"completionTokens":2,"totalTokens":12}"""
        )

        assertEquals(0, usage.contextTokens)
        assertEquals(1, usage.calls)
    }
}
