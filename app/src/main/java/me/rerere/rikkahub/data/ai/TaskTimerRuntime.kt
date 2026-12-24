package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.tools.TaskTimerBridge
import me.rerere.rikkahub.data.model.TaskTimerState
import me.rerere.rikkahub.data.model.buildOverdueNudge
import me.rerere.rikkahub.data.model.buildTaskTimingLine
import me.rerere.rikkahub.data.model.formatDuration
import me.rerere.rikkahub.data.model.markOverNotified
import me.rerere.rikkahub.data.model.needsOverReminder
import me.rerere.rikkahub.data.model.pausedAt
import me.rerere.rikkahub.data.model.resumedAt
import me.rerere.rikkahub.data.model.tickedAt

/**
 * agent loop 与 task_timer 状态之间的驱动：
 * - loop 开始 resume、结束 pause（空闲不计时）
 * - 超预估的那一刻注入一次提醒（同一预估只提醒一次）
 * - loop 到第 5 步还没开计时，提醒一次 start
 * - 上次 loop 结束距今超过 30 分钟的挂起任务，下轮开头问一次还在不在做
 * 时间由外部注入，便于单测。
 */
class TaskTimerRuntime(
    private val bridge: TaskTimerBridge,
    private val enabled: Boolean = true,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private var startSuggested = false
    private var staleNotice: String? = null

    suspend fun onLoopStart() {
        if (!enabled) return
        val cur = bridge.current()
        if (!cur.active) return
        val nowMs = now()
        if (cur.running) return
        if (cur.lastActiveAtMs > 0L && nowMs - cur.lastActiveAtMs >= STALE_IDLE_MS) {
            val idle = formatDuration(nowMs - cur.lastActiveAtMs)
            staleNotice = "[任务计时] 任务「${cur.title}」已挂起 $idle（上次已用 ${formatDuration(cur.elapsedMs)}）。" +
                "如果继续做请调用 task_timer(action=\"status\") 查看进度并接着干，做完了就 task_timer(action=\"stop\")。"
        }
        bridge.mutate { it.resumedAt(nowMs) }
    }

    suspend fun onLoopEnd() {
        if (!enabled) return
        if (bridge.current().running) bridge.mutate { it.pausedAt(now()) }
    }

    /** 现有 20 步/5 分钟催汇报里附带的紧凑时间行。 */
    suspend fun decorateReminder(text: String, lastUserAtMs: Long?): String {
        if (!enabled) return text
        return text + "\n" + buildTaskTimingLine(bridge.current(), now(), lastUserAtMs)
    }

    /** step 开始前调用：返回本步要注入的计时相关提醒（可多段合并），没有则 null。 */
    suspend fun stepNudge(stepIndex: Int, lastUserAtMs: Long?): String? {
        if (!enabled) return null
        val nowMs = now()
        // 心跳：每步结算一次运行段，落库的 elapsed / lastActiveAt 不落后（崩溃后截断也更准）
        bridge.mutate { it.tickedAt(nowMs) }
        val cur = bridge.current()
        val parts = mutableListOf<String>()

        staleNotice?.let {
            parts += it
            staleNotice = null
        }

        if (cur.needsOverReminder(nowMs)) {
            parts += buildOverdueNudge(cur, nowMs, lastUserAtMs)
            bridge.mutate { it.markOverNotified() }
        } else if (!cur.active && !startSuggested && stepIndex >= SUGGEST_AT_STEP) {
            startSuggested = true
            parts += "[任务计时] 这已经是第 ${stepIndex + 1} 步，看起来是多步工作。" +
                "如果还没开始计时，请先调用 task_timer(action=\"start\", title=..., estimate_minutes=...) 估个时长再继续。"
        }

        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    companion object {
        const val SUGGEST_AT_STEP = 4
        const val STALE_IDLE_MS = 30 * 60_000L
    }
}
