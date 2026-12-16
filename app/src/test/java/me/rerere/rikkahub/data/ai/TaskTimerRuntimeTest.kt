package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.TaskTimerBridge
import me.rerere.rikkahub.data.model.TaskTimerState
import me.rerere.rikkahub.data.model.newTaskTimer
import me.rerere.rikkahub.data.model.pausedAt
import me.rerere.rikkahub.data.model.withEstimateMinutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTimerRuntimeTest {

    private val t0 = 1_000_000L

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
        var now = t0
        val rt = TaskTimerRuntime(bridge, now = { now })

        // 未开始任务：loop start 不动状态
        rt.onLoopStart()
        assertFalse(bridge.state.active)

        // 开工：start 后计时
        bridge.state = newTaskTimer("fix", 10, now)
        rt.onLoopEnd() // 先跑完一轮
        assertFalse(bridge.state.running)
        assertEquals(0L, bridge.state.elapsedMs)

        // 空闲 1 小时不计时
        now = t0 + 3_600_000L
        rt.onLoopStart()
        assertTrue(bridge.state.running)
        now = t0 + 3_660_000L // 又跑了 1 分钟
        rt.onLoopEnd()
        assertEquals(60_000L, bridge.state.elapsedMs)
    }

    @Test
    fun `overdue nudge fires once and update allows next`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 1, t0))
        var now = t0
        val rt = TaskTimerRuntime(bridge, now = { now })

        rt.onLoopStart()
        assertNull(rt.stepNudge(5, null))

        now = t0 + 61_000L
        val nudge = rt.stepNudge(6, t0 + 10_000L)
        assertNotNull(nudge)
        assertTrue(nudge!!.contains("已超过预计用时"))
        // 同一预估不重复提醒
        assertNull(rt.stepNudge(7, t0 + 10_000L))

        // 改预估后，再超会再提醒一次
        bridge.mutate { it.withEstimateMinutes(2) }
        now = t0 + 121_000L
        val again = rt.stepNudge(8, t0 + 10_000L)
        assertNotNull(again)
        assertTrue(again!!.contains("任务「fix」"))
    }

    @Test
    fun `suggests start after several steps without a task`() = runBlocking {
        val bridge = FakeBridge()
        val rt = TaskTimerRuntime(bridge, now = { t0 })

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
        val bridge = FakeBridge(newTaskTimer("fix", 30, t0).pausedAt(t0 + 60_000L))
        var now = t0 + 60_000L
        val rt = TaskTimerRuntime(bridge, now = { now })

        now = t0 + 60_000L + 31 * 60_000L
        rt.onLoopStart()
        val nudge = rt.stepNudge(0, null)
        assertNotNull(nudge)
        assertTrue(nudge!!.contains("已挂起"))
        assertTrue(nudge.contains("已用"))
        assertNull(rt.stepNudge(1, null))
    }

    @Test
    fun `decorate reminder appends timing line`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 10, t0))
        val rt = TaskTimerRuntime(bridge, now = { t0 + 60_000L })
        val text = rt.decorateReminder("请汇报进度", t0)
        assertTrue(text.contains("请汇报进度"))
        assertTrue(text.contains("已用 1分00秒"))
        assertTrue(text.contains("当前时间"))
    }

    @Test
    fun `disabled runtime does nothing`() = runBlocking {
        val bridge = FakeBridge(newTaskTimer("fix", 1, t0))
        val rt = TaskTimerRuntime(bridge, enabled = false, now = { t0 + 120_000L })
        rt.onLoopStart()
        assertNull(rt.stepNudge(10, null))
        assertEquals("请汇报", rt.decorateReminder("请汇报", null))
    }
}
