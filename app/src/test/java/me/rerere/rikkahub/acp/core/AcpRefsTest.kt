package me.rerere.rikkahub.acp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpRefsTest {

    private fun message(id: String, text: String = "x") = AcpCoreMessage(
        id = id,
        role = AcpRole.USER,
        contentType = AcpContentType.TEXT,
        text = text,
    )

    @Test
    fun `assigns refs in order and keeps existing`() {
        val existing = AcpRefMap(byRaw = mapOf("old" to "m00007"), byRef = mapOf("m00007" to "old"))
        val result = AcpRefs.assign(
            messages = listOf(message("a"), message("b"), message("c")),
            existing = existing,
            nextIndex = 1,
        )

        assertEquals("m00001", result.map.byRaw["a"])
        assertEquals("m00002", result.map.byRaw["b"])
        assertEquals("m00003", result.map.byRaw["c"])
        assertEquals("m00007", result.map.byRaw["old"])
        assertEquals(3, result.newlyAssigned)
        assertEquals(4, result.nextIndex)
    }

    @Test
    fun `protected messages get BLOCKED and no ref slot`() {
        val result = AcpRefs.assign(
            messages = listOf(message("a"), message("secret"), message("b")),
            isProtected = { it.id == "secret" },
        )

        assertEquals(AcpRefs.BLOCKED, result.map.byRaw["secret"])
        assertNull(result.map.byRef["secret"])
        assertEquals("m00001", result.map.byRaw["a"])
        assertEquals("m00002", result.map.byRaw["b"])
    }

    @Test
    fun `skips messages that should not consume a ref`() {
        val result = AcpRefs.assign(
            messages = listOf(message("a"), message("retrieved"), message("b")),
            shouldSkip = { it.id == "retrieved" },
        )

        assertNull(result.map.byRaw["retrieved"])
        assertEquals("m00001", result.map.byRaw["a"])
        assertEquals("m00002", result.map.byRaw["b"])
    }

    @Test
    fun `highest used index ignores BLOCKED`() {
        val map = AcpRefMap(
            byRaw = mapOf("a" to "m00003", "b" to AcpRefs.BLOCKED),
            byRef = mapOf("m00003" to "a"),
        )
        assertEquals(3, AcpRefs.highestUsedIndex(map))
    }

    @Test
    fun `ref parsing is tolerant of leading zeros and case`() {
        assertEquals(1, AcpRefs.refToIndex("m00001"))
        assertEquals(12, AcpRefs.refToIndex("M012"))
        assertNull(AcpRefs.refToIndex("b1"))
        assertNull(AcpRefs.refToIndex("m100000"))
    }
}
