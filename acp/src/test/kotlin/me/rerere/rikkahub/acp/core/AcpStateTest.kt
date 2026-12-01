package me.rerere.rikkahub.acp.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AcpStateTest {

    private fun block(id: String, active: Boolean = true) = AcpBlock(
        blockId = id,
        summary = "summary",
        directMessageIds = listOf("m-$id"),
        effectiveMessageIds = listOf("m-$id"),
        active = active,
    )

    @Test
    fun `active blocks and coverage exclude inactive blocks`() {
        val state = AcpState(
            blocks = listOf(block("b1"), block("b2", active = false)),
        )
        assertEquals(listOf("b1"), state.activeBlocks().map { it.blockId })
        assertEquals(setOf("m-b1"), state.coveredMessageIds())
    }

    @Test
    fun `survival promotes young blocks after threshold`() {
        val state = AcpState(blocks = listOf(block("b1")))
            .advanceSurvival(promotionThreshold = 2)
            .advanceSurvival(promotionThreshold = 2)

        assertEquals(2, state.blocks[0].survivedCount)
        assertEquals("old", state.blocks[0].generation)
    }

    @Test
    fun `block and run ids are monotonic`() {
        val (blockId, s1) = AcpState().allocateBlockId()
        assertEquals("b1", blockId)
        val (runId, s2) = s1.allocateRunId()
        assertEquals("r1", runId)
        assertEquals(2, s2.nextBlockId)
        assertEquals(2, s2.nextRunId)
    }
}
