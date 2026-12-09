package me.rerere.rikkahub.data.ai

/**
 * 长任务「催汇报」跟踪器。
 *
 * 连续多步只调工具、不给用户正文时，先提醒一次，再犯就结束本轮。
 *
 * - 距上次产出正文满 [stepsPerReminder] 步或满 [timePerReminderMs] 毫秒
 *   → 返回 REMIND，提醒文案由 [takeReminderText] 取走（只进发送视图，不落库）
 * - 提醒后重新计时；同样条件再满足一次 → 返回 STOP
 * - 产出正文即清零步数、时间与提醒状态
 *
 * 时间由外部注入，便于单测。
 */
class ProgressTracker(
    private val stepsPerReminder: Int = 20,
    private val timePerReminderMs: Long = 5 * 60 * 1000L,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    enum class Action { NONE, REMIND, STOP }

    private var stepsSinceText = 0
    private var lastTextAt = now()
    private var reminded = false

    /** tick() 判定要提醒时，把文案存在这里，由 takeReminderText() 取走。 */
    private var pendingReminder: String? = null

    /** 每步开始前调用一次，返回该做什么。 */
    fun tick(): Action {
        val idleMs = now() - lastTextAt
        val stepExceeded = stepsSinceText >= stepsPerReminder
        val timeExceeded = idleMs >= timePerReminderMs
        if (!stepExceeded && !timeExceeded) return Action.NONE
        if (reminded) return Action.STOP

        pendingReminder = buildReminderText(stepsSinceText, idleMs)
        reminded = true
        // 提醒后重新计时：再给满一轮机会，而不是提醒完下一步就掐断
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
            reminded = false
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
            "停止继续试探，用一段正文汇报：现在做到哪、结论是什么、卡在哪里。"
    }
}
