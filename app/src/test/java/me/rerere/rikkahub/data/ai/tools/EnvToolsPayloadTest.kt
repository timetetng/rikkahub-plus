package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EnvToolsPayloadTest {

    /** 回归：24KB 以上的 base64 载荷不能再被追加上 spill 提示（bad base-64 的根因）。 */
    @Test
    fun `binary payload over 24KB is not polluted by spill hint`() {
        val payload = ("A".repeat(76) + "\n").repeat(400)   // ≈ 30KB
        val f = File.createTempFile("rh-exec-test-", ".out").apply { writeText(payload) }
        try {
            val out = readCapWithSpill(f, "stdout", 16 * 1024 * 1024, noteHint = false)
            assertEquals(payload, out)
            assertFalse(out.contains("[output truncated"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun `text path keeps the whole body`() {
        // 文本路径允许在预算内原样返回；spill 落在 app 私有目录，JVM 单测里不可用，
        // 所以只断言载荷完整、不被截断或改写。
        val payload = ("A".repeat(76) + "\n").repeat(400)
        val f = File.createTempFile("rh-exec-test-", ".out").apply { writeText(payload) }
        try {
            val out = readCapWithSpill(f, "stdout", 16 * 1024 * 1024, noteHint = true)
            assertTrue(out.startsWith(payload))
            assertTrue(out.length >= payload.length)
        } finally {
            f.delete()
        }
    }

    @Test
    fun `base64 problem reports polluted payload`() {
        val polluted = "QUJD\n[output truncated; full log: /x/stdout-1.log]"
        val problem = base64Problem(polluted.filterNot { it.isWhitespace() })
        assertTrue(problem != null && problem.contains("invalid base64 char"))
    }

    @Test
    fun `base64 problem reports truncated payload`() {
        val problem = base64Problem("QUJDRA")
        assertTrue(problem != null && problem.contains("multiple of 4"))
    }

    @Test
    fun `base64 problem accepts clean payload`() {
        assertNull(base64Problem("QUJDRA=="))
    }

    @Test
    fun `size header is parsed before body`() {
        val (size, body) = parseSizeHeader("__meta__ size=3\nQUJD\n")
        assertEquals(3L, size)
        assertEquals("QUJD\n", body)
    }

    @Test
    fun `missing size header returns minus one`() {
        val (size, body) = parseSizeHeader("[output truncated; full log: /x.log]")
        assertEquals(-1L, size)
        assertEquals("[output truncated; full log: /x.log]", body)
    }
}
