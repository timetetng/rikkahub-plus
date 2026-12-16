package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.tools.TaskTimerBridge
import me.rerere.rikkahub.data.model.TaskTimerState
import me.rerere.rikkahub.data.model.newTaskTimer
import me.rerere.rikkahub.data.model.pausedAt
import me.rerere.rikkahub.data.model.withEstimateMinutes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTimerRuntimeTest {

    private class FakeBridge(var state: TaskTimerState = TaskTimerState()) : TaskTimerBridge {
        override fun current(): TaskTimerState = state
        override suspend fun mutate(transform: (TaskTimerState) -> TaskTimerState): TaskTimerState {
            state = transform(state)
            return state
        }
    }

    @Test
    fun `loop start resumes and loop end pauses`() = runBlocking {
        val bridge = FakeBridge()
        var now = 0L
        val rt = TaskTimerRuntime(bridge, now = { now })

        // 未开始任务：loop start 不动状态
        rt.onLoopStart()
        assertFalse(bridge.state.active)

        // 开工：start 后计时
        bridge.state = newTaskTimer("fix", 10, 0L)
        rt.onLoopEnd() // 先跑完一轮
        assertFalse(bridge.state.running)
        assertEquals(0L, bridge.state.elapsedMs)

        // 空闲 1 小时不计时
        now = 3_600_000L
        rt.onLoopStart()
        assertTrue(bridge.state.running)
        now = 3_660_000L // 又跑了 1 分钟
        rt.onLoopEnd()
        assertEquals(60_000L, bridge.state.elapsedMs)
    }

    @Test
    fun `overdue nudge fires once and update allows next`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 1, 0L))
        var now = 0L
        val rt = TaskTimerRuntime(bridge, now = { now })

        rt.onLoopStart()
        assertNull(rt.stepNudge(5, null))

        now = 61_000L
        val nudge = rt.stepNudge(6, 10_000L)
        assertNotNull(nudge)
        assertTrue(nudge!!.contains("已超过预计用时"))
        // 同一预估不重复提醒
        assertNull(rt.stepNudge(7, 10_000L))

        // 改预估后，再超会再提醒一次
        bridge.mutate { it.withEstimateMinutes(2) }
        now = 121_000L
        val again = rt.stepNudge(8, 10_000L)
        assertNotNull(again)
        assertTrue(again!!.contains("任务「fix」"))
    }

    @Test
    fun `suggests start after several steps without a task`() = runBlocking {
        val bridge = FakeBridge()
        val rt = TaskTimerRuntime(bridge, now = { 0L })

        assertNull(rt.stepNudge(0, null))
        assertNull(rt.stepNudge(3, null))
        val nudge = rt.stepNudge(4, null)
        assertNotNull(nudge)
        assertTrue(nudge!!.contains("task_timer"))
        // 只提醒一次
        assertNull(rt.stepNudge(5, null))
    }

    @Test
    fun `stale suspended task asks once on next loop start`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 30, 0L).pausedAt(60_000L))
        var now = 60_000L
        val rt = TaskTimerRuntime(bridge, now = { now })

        now = 60_000L + 31 * 60_000L
        rt.onLoopStart()
        val nudge = rt.stepNudge(0, null)
        assertNotNull(nudge)
        assertTrue(nudge!!.contains("已挂起"))
        assertTrue(nudge.contains("已用"))
        assertNull(rt.stepNudge(1, null))
    }

    @Test
    fun `decorate reminder appends timing line`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 10, 0L))
        val rt = TaskTimerRuntime(bridge, now = { 60_000L })
        val text = rt.decorateReminder("请汇报进度", 0L)
        assertTrue(text.contains("请汇报进度"))
        assertTrue(text.contains("已用 1分00秒"))
        assertTrue(text.contains("当前时间"))
    }

    @Test
    fun `disabled runtime does nothing`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 1, 0L))
        val rt = TaskTimerRuntime(bridge, enabled = false, now = { 120_000L })
        rt.onLoopStart()
        assertNull(rt.stepNudge(10, null))
        assertEquals("请汇报", rt.decorateReminder("请汇报", null))
    }
}
