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
    fun `text every step never triggers`() {
        val clock = Clock()
        val tracker = ProgressTracker(stepsPerReminder = 20, timePerReminderMs = 5 * 60_000L, now = clock)
        repeat(30) {
            assertEquals(ProgressTracker.Action.NONE, tracker.tick())
            tracker.onStepFinished(producedText = true)
            clock.advance(1_000)
        }
    }

    @Test
    fun `twenty silent steps produce a reminder but never stop`() {
        val clock = Clock()
        val tracker = ProgressTracker(stepsPerReminder = 20, timePerReminderMs = 5 * 60_000L, now = clock)
        repeat(19) {
            assertEquals(ProgressTracker.Action.NONE, tracker.tick())
            tracker.onStepFinished(producedText = false)
            clock.advance(1_000)
        }
        assertEquals(ProgressTracker.Action.NONE, tracker.tick())
        tracker.onStepFinished(producedText = false)
        clock.advance(1_000)
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())
        // 继续安静 20 步：再提醒一次，但没有 STOP
        repeat(20) {
            assertEquals(ProgressTracker.Action.NONE, tracker.tick())
            tracker.onStepFinished(producedText = false)
            clock.advance(1_000)
        }
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())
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

        // 模型终于说了话：计数清零
        tracker.onStepFinished(producedText = true)
        assertEquals(0, tracker.idleSteps())
        assertEquals(ProgressTracker.Action.NONE, tracker.tick())

        // 再过 5 步安静，重新提醒一次
        repeat(5) {
            tracker.onStepFinished(producedText = false)
            clock.advance(10_000)
        }
        assertEquals(ProgressTracker.Action.REMIND, tracker.tick())
    }
}
