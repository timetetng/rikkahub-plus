package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressTrackerTest {

    /** 可控时钟。 */
    private class Clock(var now: Long = 0L) : () -> Long {
        override fun invoke(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    @Test
    fun `ten steps with text never triggers`() {
        val clock = Clock()
        val tracker = ProgressTracker(stepsPerReminder = 20, timePerReminderMs = 5 * 60_000L, now = clock)
        repeat(30) {
            assertEquals(ProgressTracker.Action.NONE, tracker.tick())
            tracker.onStepFinished(producedText = true)
            clock.advance(1_000)
        }
    }

    @Test
    fun `twenty silent steps produce one reminder then a stop`() {
        val clock = Clock()
        val tracker = ProgressTracker(stepsPerReminder = 20, timePerReminderMs = 5 * 60_000L, now = clock)
        repeat(19) {
            assertEquals(ProgressTracker.Action.NONE, tracker.tick())
            tracker.onStepFinished(producedText = false)
            clock.advance(1_000)
        }
        // 第 20 步结束：达到阈值，下一次 tick 提醒
        assertEquals(ProgressTracker.Action.NONE, tracker.tick())
        tracker.onStepFinished(producedText = false)
        clock.advance(1_000)
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())
        // 提醒过之后仍安静 20 步 → stop
        repeat(20) {
            tracker.onStepFinished(producedText = false)
            clock.advance(1_000)
        }
        assertEquals(ProgressTracker.Action.STOP, tracker.tick())
    }

    @Test
    fun `time threshold triggers even without reaching step limit`() {
        val clock = Clock()
        val tracker = ProgressTracker(stepsPerReminder = 100, timePerReminderMs = 5 * 60_000L, now = clock)
        repeat(3) {
            assertEquals(ProgressTracker.Action.NONE, tracker.tick())
            tracker.onStepFinished(producedText = false)
            clock.advance(60_000)
        }
        assertEquals(ProgressTracker.Action.NONE, tracker.tick())
        clock.advance(2 * 60_000 + 1)
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())
    }

    @Test
    fun `producing text resets everything`() {
        val clock = Clock()
        val tracker = ProgressTracker(stepsPerReminder = 5, timePerReminderMs = 60_000L, now = clock)
        repeat(5) {
            tracker.tick()
            tracker.onStepFinished(producedText = false)
            clock.advance(10_000)
        }
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())

        // 模型终于说了话：计数与提醒状态都清零
        tracker.onStepFinished(producedText = true)
        assertEquals(0, tracker.idleSteps())
        assertEquals(ProgressTracker.Action.NONE, tracker.tick())

        // 再过 5 步安静，重新提醒一次（不是直接 stop）
        repeat(5) {
            tracker.onStepFinished(producedText = false)
            clock.advance(10_000)
        }
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())
    }
}
