package me.rerere.rikkahub.data.ai

/**
 * 长任务「催汇报」跟踪器。
 *
 * 连续多步只调工具、不给用户正文时，提醒一次（只注入提醒，不结束本轮）：
 * 让模型先给一句可见进度，然后继续干活。提醒后重新计时，永不主动中断。
 *
 * - 距上次产出正文满 [stepsPerReminder] 步或满 [timePerReminderMs] 毫秒
 *   → 返回 REMIND，提醒文案由 [takeReminderText] 取走（只进发送视图，不落库）
 * - 产出正文即清零步数与时间
 *
 * 时间由外部注入，便于单测。
 */
class ProgressTracker(
    private val stepsPerReminder: Int = 20,
    private val timePerReminderMs: Long = 5 * 60 * 1000L,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    enum class Action { NONE, REMIND }

    private var stepsSinceText = 0
    private var lastTextAt = now()

    /** tick() 判定要提醒时，把文案存在这里，由 takeReminderText() 取走。 */
    private var pendingReminder: String? = null

    /** 每步开始前调用一次，返回该做什么。 */
    fun tick(): Action {
        val idleMs = now() - lastTextAt
        val stepExceeded = stepsSinceText >= stepsPerReminder
        val timeExceeded = idleMs >= timePerReminderMs
        if (!stepExceeded && !timeExceeded) return Action.NONE

        pendingReminder = buildReminderText(stepsSinceText, idleMs)
        // 提醒后重新计时
        stepsSinceText = 0
        lastTextAt = now()
        return Action.REMIND
    }

    /** 取走本次提醒文案（取完即清空）。 */
    fun takeReminderText(): String? {
        val text = pendingReminder
        pendingReminder = null
        return text
    }

    /** 一步结束后调用。producedText = 本步是否新增了正文。 */
    fun onStepFinished(producedText: Boolean) {
        if (producedText) {
            stepsSinceText = 0
            lastTextAt = now()
            pendingReminder = null
        } else {
            stepsSinceText++
        }
    }

    /** 距上次产出正文已经过了多少步（日志用）。 */
    fun idleSteps(): Int = stepsSinceText

    private fun buildReminderText(steps: Int, idleMs: Long): String {
        val minutes = (idleMs / 60_000).coerceAtLeast(0)
        return "你已经连续 $steps 步、约 $minutes 分钟没有给用户任何可见回复。" +
            "先用一两句正文同步一下当前进度（正在做什么、下一步做什么），然后在同一轮里继续干活，" +
            "不要停下来等用户回复。"
    }
}
