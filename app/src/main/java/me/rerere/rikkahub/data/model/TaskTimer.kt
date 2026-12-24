package me.rerere.rikkahub.data.model

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * 会话级任务计时状态（存 Conversation.taskTimer，JSON 落在 conversationentity.task_timer）。
 *
 * 只在 agent loop 进行中累加：loop 开始 resume（segmentStartMs = now），loop 结束 pause
 * （把本段累进 elapsedMs，segmentStartMs 归 0）。segmentStartMs == 0 表示暂停。
 * 同一会话至多一个任务；start 会重置已用时间。
 */
@Serializable
data class TaskTimerState(
    val title: String = "",
    val startedAtMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val estimateMs: Long = 0L,
    /** 当前计时段起点（epoch ms）；0 = 暂停 */
    val segmentStartMs: Long = 0L,
    /** 最近一次活跃的墙钟时间（循环开始/暂停时刷新），用于重启后截断和长时间挂起判断 */
    val lastActiveAtMs: Long = 0L,
    /** 已经就哪个预估时长报过超时（-1 = 还没报）；改预估会重置，改完再超会再提醒一次 */
    val notifiedEstimateMs: Long = -1L,
    /** 正在计时的那个进程 run token；0 = 没在跑。用来区分「本进程活着的运行段」和「进程被杀留下的残留」 */
    val runToken: Long = 0L,
) {
    val active: Boolean get() = title.isNotEmpty()
    val running: Boolean get() = active && segmentStartMs > 0L
}

fun TaskTimerState.elapsedAt(nowMs: Long): Long =
    elapsedMs + if (segmentStartMs > 0L) (nowMs - segmentStartMs).coerceAtLeast(0L) else 0L

/** 本进程的 run token，同一进程内所有计时状态共用；重启后会变。 */
val TASK_TIMER_RUN_TOKEN: Long = java.util.Random().nextLong().let { if (it == 0L) 1L else it }

fun TaskTimerState.resumedAt(nowMs: Long, runToken: Long = TASK_TIMER_RUN_TOKEN): TaskTimerState =
    if (!active || running) this else copy(segmentStartMs = nowMs, lastActiveAtMs = nowMs, runToken = runToken)

fun TaskTimerState.pausedAt(nowMs: Long): TaskTimerState =
    if (!running) this else copy(
        elapsedMs = elapsedAt(nowMs),
        segmentStartMs = 0L,
        lastActiveAtMs = nowMs,
        runToken = 0L,
    )

/**
 * 把运行段结算到 nowMs 并重新开一段（心跳）：落库的 elapsed 和 lastActiveAt 不会停在上一次 resume。
 * 暂停或未激活时原样返回。
 */
fun TaskTimerState.tickedAt(nowMs: Long): TaskTimerState =
    if (!running) this else copy(
        elapsedMs = elapsedAt(nowMs),
        segmentStartMs = nowMs,
        lastActiveAtMs = nowMs,
    )

/**
 * 读回状态时调用：运行段属于本进程（runToken 相同）说明它还活着，不动；
 * 进程被杀时没来得及 pause 的残留（runToken 不同）才按 lastActiveAtMs 截断成暂停。
 */
fun TaskTimerState.normalizedAfterLoad(runToken: Long = TASK_TIMER_RUN_TOKEN): TaskTimerState =
    if (!running || this.runToken == runToken) this else pausedAt(lastActiveAtMs.coerceAtLeast(segmentStartMs))

fun newTaskTimer(
    title: String,
    estimateMinutes: Int,
    nowMs: Long,
    runToken: Long = TASK_TIMER_RUN_TOKEN,
): TaskTimerState =
    TaskTimerState(
        title = title.trim(),
        startedAtMs = nowMs,
        elapsedMs = 0L,
        estimateMs = estimateMinutes.coerceAtLeast(1) * 60_000L,
        segmentStartMs = nowMs,
        lastActiveAtMs = nowMs,
        runToken = runToken,
    )

fun TaskTimerState.withEstimateMinutes(minutes: Int): TaskTimerState =
    copy(
        estimateMs = minutes.coerceAtLeast(1) * 60_000L,
        notifiedEstimateMs = -1L,
    )

fun TaskTimerState.isOverEstimate(nowMs: Long): Boolean =
    active && estimateMs > 0L && elapsedAt(nowMs) >= estimateMs

fun TaskTimerState.needsOverReminder(nowMs: Long): Boolean =
    isOverEstimate(nowMs) && notifiedEstimateMs != estimateMs

fun TaskTimerState.markOverNotified(): TaskTimerState = copy(notifiedEstimateMs = estimateMs)

fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return when {
        h > 0 -> "${h}小时${m.toString().padStart(2, '0')}分"
        m > 0 -> "${m}分${s.toString().padStart(2, '0')}秒"
        else -> "${s}秒"
    }
}

fun formatClockTime(epochMs: Long, tz: TimeZone = TimeZone.currentSystemDefault()): String {
    val dt = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(tz)
    return "${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
}

/** 一段紧凑的任务时间状态（给模型看的一行）。 */
fun TaskTimerState.describeCompact(nowMs: Long, lastUserAtMs: Long? = null): String = buildString {
    val elapsed = elapsedAt(nowMs)
    append("任务「${title}」已用 ${formatDuration(elapsed)}")
    if (estimateMs > 0L) {
        append(" / 预估 ${formatDuration(estimateMs)}")
        append(if (elapsed >= estimateMs) "（已超时）" else "（剩余 ${formatDuration(estimateMs - elapsed)}）")
    }
    if (lastUserAtMs != null && lastUserAtMs > 0L) {
        append("；距用户上次发言 ${formatDuration((nowMs - lastUserAtMs).coerceAtLeast(0L))}")
    }
}

fun formatUserGap(nowMs: Long, lastUserAtMs: Long?): String =
    if (lastUserAtMs != null && lastUserAtMs > 0L) {
        "距用户上次发言 ${formatDuration((nowMs - lastUserAtMs).coerceAtLeast(0L))}"
    } else ""

/** 现有 20 步/5 分钟催汇报里附带的紧凑时间行。 */
fun buildTaskTimingLine(timer: TaskTimerState, nowMs: Long, lastUserAtMs: Long?): String {
    val now = formatClockTime(nowMs)
    val gap = formatUserGap(nowMs, lastUserAtMs)
    return if (timer.active) {
        "[当前时间 $now] ${timer.describeCompact(nowMs, lastUserAtMs)}"
    } else {
        "[当前时间 $now]" + if (gap.isNotEmpty()) " $gap" else ""
    }
}

/** 超预估那一刻单独注入一次：检查卡点、短汇报、可改预估并继续。 */
fun buildOverdueNudge(timer: TaskTimerState, nowMs: Long, lastUserAtMs: Long?): String = buildString {
    val elapsed = timer.elapsedAt(nowMs)
    append("[任务计时] 现在是 ${formatClockTime(nowMs)}，${timer.describeCompact(nowMs, lastUserAtMs)}。")
    append("已超过预计用时：先停下检查有没有卡点/绕圈，")
    append("然后用一两句正文向用户说明目前做到哪、卡在哪或预计还要多久，")
    append("并在同一轮里继续干活（不要停下来等用户回复）。")
    append("如果只是做得慢、方向没问题，可以调用 task_timer(action=\"update\", estimate_minutes=...) 把预估改成新的时长，已用时间会保留并继续累计。")
}
