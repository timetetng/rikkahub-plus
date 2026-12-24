package me.rerere.rikkahub.data.memory

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiMemoryTest {
    private fun newStore(): PiMemoryStore {
        val dir = Files.createTempDirectory("pi-memory-test").toFile()
        dir.resolve(PiMemoryPaths.DAILY).mkdirs()
        dir.resolve(PiMemoryPaths.RECOVERY).mkdirs()
        return PiMemoryStore(dir)
    }

    @Test
    fun scratchpadMutationsPreserveHandWrittenContent() {
        val store = newStore()
        store.write(
            store.scratchpadFile,
            "# Scratchpad\n\n手写备注\n\n- [ ] 修登录\n- [x] 写文档\n"
        )
        store.scratchpadAdd("看 PR", "<!-- 2026-12-07 10:00:00 [test] -->")
        assertTrue(store.read(store.scratchpadFile)!!.contains("手写备注"))
        assertTrue(store.scratchpadToggle("登录", true))
        assertTrue(store.read(store.scratchpadFile)!!.contains("- [x] 修登录"))
        assertEquals(2, store.scratchpadClearDone())
        val after = store.read(store.scratchpadFile)!!
        assertFalse(after.contains("修登录"))
        assertFalse(after.contains("写文档"))
        assertTrue(after.contains("看 PR"))
        assertTrue(after.contains("手写备注"))
    }

    @Test
    fun forgetCreatesRecoverableRecord() {
        val store = newStore()
        store.write(
            store.longTermFile,
            "<!-- 2026-12-07 10:00:00 [test] -->\n#preference [[editor]] 用 nvim\n\n" +
                "<!-- 2026-12-07 10:01:00 [test] -->\n#lesson 别的教训\n"
        )
        val (removed, id) = store.forget("long_term", null, "nvim")
        assertEquals(1, removed)
        assertTrue(id != null)
        assertFalse(store.read(store.longTermFile)!!.contains("nvim"))
        val (restored, _) = store.restore(id!!)
        assertEquals(1, restored)
        assertTrue(store.read(store.longTermFile)!!.contains("nvim"))
    }

    @Test
    fun contextRespectsBudgetAndPriority() {
        val store = newStore()
        store.write(store.longTermFile, "x".repeat(20_000))
        store.write(
            store.scratchpadFile,
            "# Scratchpad\n- [ ] 一\n- [ ] 二\n- [x] 三\n"
        )
        store.write(store.dailyFile(), "今天做了点事")
        val context = PiMemoryContext.build(store)
        assertTrue(context.length <= PiMemoryContext.TOTAL_MAX_CHARS + 200)
        assertTrue(context.contains("SCRATCHPAD.md"))
        assertTrue(context.contains("MEMORY.md"))
        assertTrue(context.contains("Daily log"))
        assertFalse(context.contains("- [x] 三"))
    }

    @Test
    fun searchFindsChineseAndEnglish() {
        val store = newStore()
        store.write(
            store.longTermFile,
            "<!-- 2026-12-07 10:00:00 [test] -->\n#decision 代理节点只用日本和美国\n"
        )
        store.write(store.dailyFile(), "今天调了 mihomo 的节点延迟")
        val zh = PiMemorySearch.search(store, "代理节点")
        assertTrue(zh.isNotEmpty())
        assertEquals("MEMORY.md", zh.first().file)
        val en = PiMemorySearch.search(store, "mihomo")
        assertTrue(en.isNotEmpty())
    }

    @Test
    fun summaryGatesOnUnsummarizedMessages() {
        val store = newStore()
        val id = "abcd1234"
        assertFalse(PiMemorySummary.shouldSummarize(store, id, 3, 4))
        assertTrue(PiMemorySummary.shouldSummarize(store, id, 5, 4))
        PiMemorySummary.markDone(store, id, 5)
        assertFalse(PiMemorySummary.shouldSummarize(store, id, 6, 4))
        assertTrue(PiMemorySummary.shouldSummarize(store, id, 9, 4))
    }

    @Test
    fun emptySummaryIsRejected() {
        assertTrue(PiMemorySummary.isEmpty("### Decisions\nNone.\n### Notes\n- None.\n"))
        assertFalse(PiMemorySummary.isEmpty("### Decisions\n- 换成 pnpm\n"))
    }
}
