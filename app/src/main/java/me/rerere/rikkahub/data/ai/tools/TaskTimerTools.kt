package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.TaskTimerState
import me.rerere.rikkahub.data.model.describeCompact
import me.rerere.rikkahub.data.model.elapsedAt
import me.rerere.rikkahub.data.model.formatClockTime
import me.rerere.rikkahub.data.model.formatDuration
import me.rerere.rikkahub.data.model.formatUserGap
import me.rerere.rikkahub.data.model.newTaskTimer
import me.rerere.rikkahub.data.model.pausedAt
import me.rerere.rikkahub.data.model.withEstimateMinutes

/**
 * 会话级任务计时桥：状态存在 Conversation.taskTimer，ChatService 负责 resume/pause。
 * 工具和 GenerationHandler 都通过它读写，避免各自摸会话状态。
 */
interface TaskTimerBridge {
    fun current(): TaskTimerState
    suspend fun mutate(transform: (TaskTimerState) -> TaskTimerState): TaskTimerState
    /** 用户最近一次发言时间（epoch ms），未知返回 null。 */
    suspend fun lastUserAtMs(): Long? = null
}

/**
 * task_timer：开始/更新预估/结束/查询当前任务计时。
 * 同一会话至多一个任务；计时只在 agent loop 进行中累加（loop 结束自动暂停）。
 */
fun createTaskTimerTool(
    bridge: TaskTimerBridge,
    now: () -> Long = { System.currentTimeMillis() },
): Tool = Tool(
    name = "task_timer",
    description = """
        Session-scoped task timer. Time only counts while an agent loop is running (idle time is not counted).
        Use it to know how long you have been working on a task compared with your own estimate, and to tell the user when an estimate is exceeded.
        When to use:
        - action=start when you begin real multi-step work that will take many tool calls (fixing a bug, building something, long research). Give a short title and your own estimate_minutes.
        - action=update with estimate_minutes when the estimate turns out wrong; elapsed time is kept and continues counting.
        - action=stop as soon as the task is finished or abandoned.
        - action=status any time for current clock time, elapsed, estimate, and time since the user's last message.
        When NOT to use:
        - Small talk, pure questions, or a turn needing only a couple of tool calls: do not start a timer.
        At most one active task per conversation; starting a new one resets the previous task's time to zero.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.buildJsonArray {
                        listOf("start", "update", "stop", "status").forEach {
                            add(kotlinx.serialization.json.JsonPrimitive(it))
                        }
                    })
                    put("description", "start | update | stop | status")
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Short task title (required for start)")
                })
                put("estimate_minutes", buildJsonObject {
                    put("type", "integer")
                    put("description", "Your own estimate of how long the task will take, in minutes (start/update)")
                })
            },
            required = listOf("action"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val action = obj["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: error("action required")
        val nowMs = now()
        val text = when (action) {
            "start" -> {
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()
                if (title.isNullOrEmpty()) error("title required for start")
                val estimate = obj["estimate_minutes"]?.jsonPrimitive?.intOrNull ?: 10
                val state = bridge.mutate { newTaskTimer(title, estimate, nowMs) }
                "task timer started: ${state.title}, now ${formatClockTime(nowMs)}, elapsed 0s, estimate ${formatDuration(state.estimateMs)}"
            }
            "update" -> {
                val estimate = obj["estimate_minutes"]?.jsonPrimitive?.intOrNull
                    ?: error("estimate_minutes required for update")
                val cur = bridge.current()
                if (!cur.active) {
                    "no active task timer to update"
                } else {
                    val state = bridge.mutate { it.withEstimateMinutes(estimate) }
                    "task timer updated: ${state.title}, elapsed ${formatDuration(state.elapsedAt(nowMs))}, new estimate ${formatDuration(state.estimateMs)}"
                }
            }
            "stop" -> {
                val cur = bridge.current()
                if (!cur.active) {
                    "no active task timer"
                } else {
                    val paused = cur.pausedAt(nowMs)
                    bridge.mutate { TaskTimerState() }
                    "task timer stopped: ${cur.title}, total ${formatDuration(paused.elapsedMs)}"
                }
            }
            "status" -> {
                val cur = bridge.current()
                val gap = bridge.lastUserAtMs()
                if (!cur.active) {
                    "no active task timer; now ${formatClockTime(nowMs)}" + if (gap != null && gap > 0L) " ${formatUserGap(nowMs, gap)}" else ""
                } else {
                    "now ${formatClockTime(nowMs)}; ${cur.describeCompact(nowMs, gap.takeIf { it != null && it > 0L })}"
                }
            }
            else -> error("unknown action: $action")
        }
        listOf(UIMessagePart.Text(text))
    },
)
