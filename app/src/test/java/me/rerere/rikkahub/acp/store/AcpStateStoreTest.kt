package me.rerere.rikkahub.acp.store

import java.nio.file.Files
import kotlin.uuid.Uuid
import me.rerere.rikkahub.acp.core.AcpBlock
import me.rerere.rikkahub.acp.core.AcpState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpStateStoreTest {

    private fun newStore(): Pair<AcpStateStore, java.io.File> {
        val dir = Files.createTempDirectory("acp-store-test").toFile()
        return AcpStateStore(dir) to dir
    }

    @Test
    fun `saves and reloads state`() {
        val (store, dir) = newStore()
        val id = Uuid.random()
        val state = AcpState(
            blocks = listOf(AcpBlock(blockId = "b1", summary = "hello")),
            nextBlockId = 2,
        )
        store.save(id, state)

        val loaded = AcpStateStore(dir).load(id)
        assertEquals(1, loaded.blocks.size)
        assertEquals("b1", loaded.blocks[0].blockId)
        assertEquals(2, loaded.nextBlockId)
    }

    @Test
    fun `migrates legacy compression sidecar`() {
        val (store, dir) = newStore()
        val id = Uuid.random()
        val legacy = """
            {
              "version": 1,
              "blocks": [
                {
                  "id": "b1",
                  "tier": 1,
                  "startMessageId": "11111111-1111-1111-1111-111111111111",
                  "endMessageId": "22222222-2222-2222-2222-222222222222",
                  "startIndex": 0,
                  "endIndex": 3,
                  "topic": "old",
                  "summary": "legacy summary",
                  "originalTokens": 120,
                  "summaryTokens": 20,
                  "sourceCount": 4,
                  "createdAt": 1,
                  "active": true
                }
              ]
            }
        """.trimIndent()
        dir.resolve("$id.json").writeText(legacy)

        val loaded = store.load(id)
        assertEquals(1, loaded.blocks.size)
        assertEquals("b1", loaded.blocks[0].blockId)
        assertEquals("legacy summary", loaded.blocks[0].summary)
        assertEquals(2, loaded.blocks[0].directMessageIds.size)
        assertTrue(loaded.blocks[0].active)
    }

    @Test
    fun `missing file starts empty`() {
        val (store, _) = newStore()
        val loaded = store.load(Uuid.random())
        assertTrue(loaded.blocks.isEmpty())
    }
}
