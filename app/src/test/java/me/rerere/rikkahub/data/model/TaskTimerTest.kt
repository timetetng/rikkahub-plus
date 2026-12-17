package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTimerTest {

    private val t0 = 1_000_000L

    @Test
    fun `new timer starts running at zero elapsed`() {
        val t = newTaskTimer("fix bug", 10, t0)
        assertEquals("fix bug", t.title)
        assertTrue(t.running)
        assertEquals(600_000L, t.estimateMs)
        assertEquals(0L, t.elapsedAt(t0))
    }

    @Test
    fun `elapsed counts only while running`() {
        val t = newTaskTimer("x", 10, t0)
        // 跑了 2 分钟
        val paused = t.pausedAt(t0 + 120_000L)
        assertFalse(paused.running)
        assertEquals(120_000L, paused.elapsedMs)
        // 空闲 1 小时后继续
        val resumed = paused.resumedAt(t0 + 3_720_000L)
        assertTrue(resumed.running)
        // 又跑了 30 秒，空闲不计
        assertEquals(150_000L, resumed.elapsedAt(t0 + 3_750_000L))
    }

    @Test
    fun `pause is idempotent and resume keeps elapsed`() {
        val t = newTaskTimer("x", 10, t0)
        val p1 = t.pausedAt(t0 + 60_000L)
        val p2 = p1.pausedAt(t0 + 90_000L)
        assertEquals(p1.elapsedMs, p2.elapsedMs)
        assertEquals(60_000L, p2.elapsedMs)
    }

    @Test
    fun `overdue reminder fires once per estimate and update resets`() {
        val t = newTaskTimer("x", 1, t0)
        assertFalse(t.isOverEstimate(t0 + 59_000L))
        assertTrue(t.isOverEstimate(t0 + 60_000L))
        assertTrue(t.needsOverReminder(t0 + 60_000L))

        val notified = t.markOverNotified()
        assertFalse(notified.needsOverReminder(t0 + 120_000L))

        val updated = notified.withEstimateMinutes(2)
        assertEquals(120_000L, updated.estimateMs)
        assertFalse(updated.needsOverReminder(t0 + 119_000L))
        assertTrue(updated.needsOverReminder(t0 + 120_000L))
        assertTrue(updated.needsOverReminder(t0 + 200_000L))
    }

    @Test
    fun `update estimate keeps elapsed`() {
        val t = newTaskTimer("x", 1, t0).markOverNotified()
        val updated = t.withEstimateMinutes(5)
        assertEquals(90_000L, updated.elapsedAt(t0 + 90_000L))
        assertEquals(300_000L, updated.estimateMs)
    }

    @Test
    fun `normalized after load keeps same-process running segment`() {
        val t = newTaskTimer("x", 10, t0)
        // 同一进程读回：运行段还活着，不动 elapsed
        val loaded = t.normalizedAfterLoad(t.runToken)
        assertTrue(loaded.running)
        assertEquals(60_000L, loaded.elapsedAt(t0 + 60_000L))
    }

    @Test
    fun `normalized after load truncates dangling segment from a dead process`() {
        val t = newTaskTimer("x", 10, t0)
        // 进程被杀留下的运行段：run token 不是本进程的，按 lastActiveAtMs 截断成暂停
        val loaded = t.normalizedAfterLoad(t.runToken + 1)
        assertFalse(loaded.running)
        assertEquals(0L, loaded.elapsedAt(t0 + 9_999_999L))
    }

    @Test
    fun `ticked heartbeat advances persisted elapsed and segment start`() {
        val t = newTaskTimer("x", 10, t0)
        val ticked = t.tickedAt(t0 + 30_000L)
        assertTrue(ticked.running)
        assertEquals(30_000L, ticked.elapsedMs)
        assertEquals(t0 + 30_000L, ticked.segmentStartMs)
        // 结算后继续计时仍从 30s 接着走
        assertEquals(45_000L, ticked.elapsedAt(t0 + 45_000L))
        // 暂停态不动
        val paused = ticked.pausedAt(t0 + 40_000L)
        assertEquals(paused, paused.tickedAt(t0 + 99_000L))
    }

    @Test
    fun `timing line and overdue nudge mention key facts`() {
        val t = newTaskTimer("build", 1, t0)
        val line = buildTaskTimingLine(t, t0 + 60_000L, t0 + 30_000L)
        assertTrue(line.contains("build"))
        assertTrue(line.contains("已用"))
        assertTrue(line.contains("距用户上次发言"))

        val nudge = buildOverdueNudge(t, t0 + 60_000L, t0 + 30_000L)
        assertTrue(nudge.contains("已超过预计用时"))
        assertTrue(nudge.contains("update"))
        assertTrue(nudge.contains("estimate_minutes"))
    }

    @Test
    fun `formatDuration`() {
        assertEquals("45秒", formatDuration(45_000L))
        assertEquals("2分05秒", formatDuration(125_000L))
        assertEquals("1小时01分", formatDuration(3_660_000L))
    }
}
