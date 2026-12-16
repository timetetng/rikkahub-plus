package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTimerTest {

    @Test
    fun `new timer starts running at zero elapsed`() {
        val t = newTaskTimer("fix bug", 10, 1_000L)
        assertEquals("fix bug", t.title)
        assertTrue(t.running)
        assertEquals(600_000L, t.estimateMs)
        assertEquals(0L, t.elapsedAt(1_000L))
    }

    @Test
    fun `elapsed counts only while running`() {
        val t = newTaskTimer("x", 10, 0L)
        // 跑了 2 分钟
        val paused = t.pausedAt(120_000L)
        assertFalse(paused.running)
        assertEquals(120_000L, paused.elapsedMs)
        // 空闲 1 小时后继续
        val resumed = paused.resumedAt(3_720_000L)
        assertTrue(resumed.running)
        // 又跑了 30 秒，空闲不计
        assertEquals(150_000L, resumed.elapsedAt(3_750_000L))
    }

    @Test
    fun `pause is idempotent and resume keeps elapsed`() {
        val t = newTaskTimer("x", 10, 0L)
        val p1 = t.pausedAt(60_000L)
        val p2 = p1.pausedAt(90_000L)
        assertEquals(p1.elapsedMs, p2.elapsedMs)
        assertEquals(60_000L, p2.elapsedMs)
    }

    @Test
    fun `overdue reminder fires once per estimate and update resets`() {
        val t = newTaskTimer("x", 1, 0L)
        assertFalse(t.isOverEstimate(59_000L))
        assertTrue(t.isOverEstimate(60_000L))
        assertTrue(t.needsOverReminder(60_000L))

        val notified = t.markOverNotified()
        assertFalse(notified.needsOverReminder(120_000L))

        val updated = notified.withEstimateMinutes(2)
        assertEquals(120_000L, updated.estimateMs)
        assertFalse(updated.needsOverReminder(120_000L))
        assertTrue(updated.needsOverReminder(200_000L))
    }

    @Test
    fun `update estimate keeps elapsed`() {
        val t = newTaskTimer("x", 1, 0L).markOverNotified()
        val updated = t.withEstimateMinutes(5)
        assertEquals(90_000L, updated.elapsedAt(90_000L))
        assertEquals(300_000L, updated.estimateMs)
    }

    @Test
    fun `normalized after load truncates dangling segment`() {
        val t = newTaskTimer("x", 10, 1_000L)
        val loaded = t.normalizedAfterLoad()
        assertFalse(loaded.running)
        // 重启后看到的状态按 lastActiveAtMs 截断，不把进程死掉的时间算进去
        assertEquals(0L, loaded.elapsedAt(9_999_999L))
    }

    @Test
    fun `timing line and overdue nudge mention key facts`() {
        val t = newTaskTimer("build", 1, 0L)
        val line = buildTaskTimingLine(t, 60_000L, 30_000L)
        assertTrue(line.contains("build"))
        assertTrue(line.contains("已用"))
        assertTrue(line.contains("距用户上次发言"))

        val nudge = buildOverdueNudge(t, 60_000L, 30_000L)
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
