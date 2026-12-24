package me.rerere.rikkahub.plugin

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val MAX_TIMER_DELAY_MS = 24 * 60 * 60 * 1000
private const val MIN_REPEAT_DELAY_MS = 10

internal val PLUGIN_TIMER_SCHEDULER: ScheduledExecutorService =
    Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "plugin-timers").apply { isDaemon = true }
    }

internal fun schedulePluginTimer(delayMs: Int, repeat: Boolean, onFire: () -> Unit): ScheduledFuture<*> {
    var delay = delayMs.coerceIn(0, MAX_TIMER_DELAY_MS)
    if (repeat) delay = delay.coerceAtLeast(MIN_REPEAT_DELAY_MS)
    val runnable = Runnable { onFire() }
    return if (repeat) {
        PLUGIN_TIMER_SCHEDULER.scheduleAtFixedRate(runnable, delay.toLong(), delay.toLong(), TimeUnit.MILLISECONDS)
    } else {
        PLUGIN_TIMER_SCHEDULER.schedule(runnable, delay.toLong(), TimeUnit.MILLISECONDS)
    }
}
