package me.rerere.rikkahub.data.compression

import java.nio.file.Files
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.acp.core.AcpBlock
import me.rerere.rikkahub.acp.core.AcpRefMap
import me.rerere.rikkahub.acp.core.AcpRuleRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpRuntimeForkTest {

    private val sourceId = Uuid.random()
    private val forkId = Uuid.random()

    private val store = AcpStore(Files.createTempDirectory("acp-fork-test").toFile())
    private val runtime = AcpRuntime(store)

    private fun messages(count: Int): List<UIMessage> = (0 until count).map { index ->
        UIMessage(
            role = if (index % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("message-$index")),
        )
    }

    private fun coreIds(message: UIMessage) = "${message.id}#t0"

    @Test
    fun `copy keeps only blocks fully inside the forked history`() {
        val all = messages(6)
        store.save(
            sourceId,
            store.load(sourceId).copy(
                blocks = listOf(
                    AcpBlock(
                        blockId = "b1",
                        summary = "summary-1",
                        effectiveMessageIds = listOf(coreIds(all[0]), coreIds(all[1])),
                        directMessageIds = listOf(coreIds(all[0]), coreIds(all[1])),
                    ),
                    AcpBlock(
                        blockId = "b2",
                        summary = "summary-2",
                        effectiveMessageIds = listOf(coreIds(all[3]), coreIds(all[4])),
                        directMessageIds = listOf(coreIds(all[3]), coreIds(all[4])),
                    ),
                ),
                messageRefs = AcpRefMap(
                    byRaw = all.mapIndexed { index, message -> coreIds(message) to "m0000${index + 1}" }.toMap(),
                    byRef = all.mapIndexed { index, message -> "m0000${index + 1}" to coreIds(message) }.toMap(),
                ),
                rules = listOf(AcpRuleRecord(id = "rule1", text = "keep it short")),
                nextBlockId = 3,
            ),
        )

        // fork 在第 3 条消息之后，b2 落在分叉点之外
        runtime.copyStateForFork(sourceId, forkId, all.subList(0, 3))

        val forked = runtime.loadState(forkId)
        assertEquals(listOf("b1"), forked.blocks.map { it.blockId })
        assertEquals(listOf(AcpRuleRecord(id = "rule1", text = "keep it short")), forked.rules)
        assertEquals(3, forked.nextBlockId)
        assertEquals(3, forked.messageRefs.byRaw.size)
        assertTrue(forked.tokenSnapshot.isEmpty())
    }

    @Test
    fun `copy drops blocks whose lower tier block was dropped`() {
        val all = messages(4)
        store.save(
            sourceId,
            store.load(sourceId).copy(
                blocks = listOf(
                    // b1 跨过分叉点：它的摘要包含分叉点之后的内容
                    AcpBlock(
                        blockId = "b1",
                        summary = "summary-1",
                        effectiveMessageIds = listOf(coreIds(all[0]), coreIds(all[2])),
                        directMessageIds = listOf(coreIds(all[0]), coreIds(all[2])),
                    ),
                    // b2 自身只覆盖分叉点内的消息，但依赖已被丢弃的 b1，也要一起丢
                    AcpBlock(
                        blockId = "b2",
                        summary = "summary-2",
                        tier = 2,
                        effectiveMessageIds = listOf(coreIds(all[0])),
                        directMessageIds = listOf(coreIds(all[0])),
                        directBlockIds = listOf("b1"),
                    ),
                ),
            ),
        )

        runtime.copyStateForFork(sourceId, forkId, all.subList(0, 2))

        assertTrue(runtime.loadState(forkId).blocks.isEmpty())
    }

    @Test
    fun `copy writes nothing when source has no blocks or rules`() {
        val all = messages(2)

        runtime.copyStateForFork(sourceId, forkId, all)

        assertTrue(runtime.loadState(forkId).blocks.isEmpty())
        assertTrue(runtime.loadState(forkId).rules.isEmpty())
    }
}
