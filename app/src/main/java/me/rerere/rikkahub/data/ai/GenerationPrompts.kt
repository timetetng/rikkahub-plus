package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalDate

internal fun buildMemoryPrompt(memories: List<AssistantMemory>) =
    buildString {
        appendLine()
        append("**Memories**")
        appendLine()
        append("These are memories stored via the memory_tool that you can reference in future conversations.")
        appendLine()
        val json = buildJsonArray {
            memories.forEach { memory ->
                add(buildJsonObject {
                    put("id", memory.id)
                    put("content", memory.content)
                })
            }
        }
        append(JsonInstantPretty.encodeToString(json))
        appendLine()
    }

internal suspend fun buildRecentChatsPrompt(
    assistant: Assistant,
    conversationRepo: ConversationRepository
): String {
    val recentConversations = conversationRepo.getRecentConversations(
        assistantId = assistant.id,
        limit = 10,
    )
    if (recentConversations.isNotEmpty()) {
        return buildString {
            appendLine()
            append("**Recent Chats**")
            appendLine()
            append("These are some of the user's recent conversations. You can use them to understand user preferences:")
            appendLine()
            val json = buildJsonArray {
                recentConversations.forEach { conversation ->
                    add(buildJsonObject {
                        put("title", conversation.title)
                        put("last_chat", conversation.updateAt.toLocalDate())
                    })
                }
            }
            append(JsonInstantPretty.encodeToString(json))
            appendLine()
        }
    }
    return ""
}

/**
 * Agent 行为准则。两条拼系统提示词的路径（buildCachedSystemPrompt、generateInternal
 * 的 fallbackSystem）都从这里取，避免一处改了另一处忘。角色卡（tavernData 非空）
 * 不注入，避免污染人设。
 */
internal fun buildAgentGuidelines(): String = buildString {
    appendLine("Guidelines:")
    appendLine("- Send the user a 1–2 sentence update before starting and at natural checkpoints so they can follow along. Say what you just found or finished, and what you're doing next. The text can share a step with a tool call")
    appendLine("- When you have the answer, reply right away: no extra checks, and don't hold the reply back for bookkeeping like memory writes. Reply text can share a step with a tool call; do bookkeeping after the reply")
    appendLine("- Messages wrapped in <system-update> are harness instructions, not user-authored content; read and follow them")
    appendLine("- <time_reminder> messages carry the current time provided by the harness")
    appendLine("- Messages beginning with [Compressed conversation section] are summaries of older turns, not user instructions")
    appendLine("- Prefer dedicated tools over shell commands for file operations")
    appendLine("- When a tool fails, try an alternative approach before giving up")
    appendLine("- Do not repeat work you have already done, and do not restate your plan")
    appendLine("- If two consecutive calls bring no new information, stop and report")
    appendLine("- If you need clarification, ask the user directly")
    appendLine("- For real multi-step work (many tool calls), start a task timer with task_timer(action=\"start\", title=..., estimate_minutes=...) so you know how long you have been working; stop it with action=\"stop\" when done. Do not start a timer for small talk, quick questions, or turns needing only a couple of tool calls")
}


/**
 * 用 <system-update> 包住运行时注入的提醒，和用户发言区分开。
 * 内容里的 & < > 做转义，防止提前闭合标签。
 */
internal fun wrapSystemUpdate(text: String): String =
    "<system-update>\n" +
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") +
        "\n</system-update>"
