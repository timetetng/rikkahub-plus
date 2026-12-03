package me.rerere.rikkahub.data.compression

import org.junit.Assert.assertEquals
import org.junit.Test

class AcpAdapterTest {

    private fun tag(ref: String) = "<acp tokens=\"3\" type=\"text\">$ref</acp>"

    @Test
    fun `strips leading tag`() {
        assertEquals("hello", AcpAdapter.stripAcpTags("${tag("m00001")}\nhello"))
    }

    @Test
    fun `strips leading tag after blank lines`() {
        assertEquals("hello", AcpAdapter.stripAcpTags("\n\n${tag("m00001")}\nhello"))
    }

    @Test
    fun `strips tag in the middle`() {
        assertEquals("a\nb", AcpAdapter.stripAcpTags("a\n${tag("m00002")}\nb"))
    }

    @Test
    fun `strips multiple tags`() {
        assertEquals("a\nb", AcpAdapter.stripAcpTags("${tag("m00001")}\na\n${tag("m00002")}\nb"))
    }

    @Test
    fun `leaves plain text untouched`() {
        assertEquals("plain text", AcpAdapter.stripAcpTags("plain text"))
    }
}
