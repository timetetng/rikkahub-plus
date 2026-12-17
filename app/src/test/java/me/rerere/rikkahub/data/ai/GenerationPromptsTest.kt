package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationPromptsTest {

    @Test
    fun `guidelines request progress updates and drop act immediately`() {
        val text = buildAgentGuidelines()
        assertFalse(text.contains("Act immediately"))
        assertTrue(text.contains("1–2 sentence update"))
        assertTrue(text.contains("reply right away"))
        assertTrue(text.contains("share a step with a tool call"))
        assertTrue(text.contains("<system-update>"))
        assertTrue(text.contains("<time_reminder>"))
    }

    @Test
    fun `wrap system update escapes markup and keeps text`() {
        val wrapped = wrapSystemUpdate("a < b & c > d")
        assertEquals("<system-update>\na &lt; b &amp; c &gt; d\n</system-update>", wrapped)
        assertEquals("<system-update>\nplain\n</system-update>", wrapSystemUpdate("plain"))
    }
}
