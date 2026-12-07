package me.rerere.rikkahub.data.memory

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * pi-memory 的自动摘要：会话结束/每 N 轮把决定、教训、备注、后续写进当天 daily 日志。
 *
 * 只存真正有内容的摘要；空摘要和「全是 None.」的模板不落盘，避免污染注入。
 */
object PiMemorySummary {
    const val MIN_MESSAGES = 4
    const val MAX_TRANSCRIPT_CHARS = 80_000
    private const val STATE_FILE = ".summary-state.json"

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    @Serializable
    internal data class State(
        val conversations: Map<String, Int> = emptyMap(),
    )

    private fun stateFile(store: PiMemoryStore) = File(store.dir, STATE_FILE)

    @Synchronized
    fun lastCount(store: PiMemoryStore, conversationId: String): Int {
        val raw = store.read(stateFile(store)) ?: return 0
        return runCatching {
            json.decodeFromString(State.serializer(), raw).conversations[conversationId] ?: 0
        }.getOrDefault(0)
    }

    @Synchronized
    fun markDone(store: PiMemoryStore, conversationId: String, count: Int) {
        val raw = store.read(stateFile(store))
        val state = raw?.let {
            runCatching { json.decodeFromString(State.serializer(), it) }.getOrNull()
        } ?: State()
        val updated = state.copy(conversations = state.conversations + (conversationId to count))
        store.write(stateFile(store), json.encodeToString(State.serializer(), updated) + "\n")
    }

    fun shouldSummarize(store: PiMemoryStore, conversationId: String, total: Int, minDelta: Int): Boolean {
        if (total < MIN_MESSAGES) return false
        return total - lastCount(store, conversationId) >= minDelta
    }

    fun transcript(messages: List<UIMessage>): Pair<String, Boolean> {
        val text = messages
            .filterNot { it.role == MessageRole.SYSTEM }
            .joinToString("\n\n") { it.summaryAsText() }
            .trim()
        if (text.length <= MAX_TRANSCRIPT_CHARS) return text to false
        return text.takeLast(MAX_TRANSCRIPT_CHARS) to true
    }

    fun buildPrompt(conversationText: String, truncated: Boolean, totalChars: Int): String {
        val lines = ArrayList<String>()
        lines += "Review the conversation and extract important decisions, lessons learned, notes, and follow-ups for a daily log."
        lines += "Return markdown only with these exact headings:"
        lines += "### Decisions"
        lines += "### Lessons Learned"
        lines += "### Notes"
        lines += "### Follow-ups"
        lines += "Use bullet points under each heading. If there is nothing, write \"None.\"."
        if (truncated) {
            lines += "Note: Conversation transcript was truncated to the most recent ${conversationText.length} of $totalChars characters."
        }
        lines += ""
        lines += "<conversation>"
        lines += conversationText
        lines += "</conversation>"
        return lines.joinToString("\n")
    }

    fun isEmpty(summary: String): Boolean {
        val meaningful = summary.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("###") }
        return meaningful.isEmpty() || meaningful.all {
            it.equals("None.", ignoreCase = true) || it.equals("- None.", ignoreCase = true)
        }
    }

    fun append(store: PiMemoryStore, summary: String, reason: String, sessionTag: String) {
        val stamp = "${PiMemoryPaths.timestamp()} [$sessionTag]"
        store.appendDaily(
            content = "## Session Summary (auto, exit: $reason)\n\n${summary.trim()}",
            stamp = stamp,
        )
        PiMemorySnapshot.markDirty(store.dir.absolutePath)
    }

    fun appendHandoff(store: PiMemoryStore, sessionTag: String) {
        val open = store.parseScratchpad(store.read(store.scratchpadFile).orEmpty())
            .filterNot { it.done }
        val daily = store.read(store.dailyFile()).orEmpty().trim()
        val tail = if (daily.isEmpty()) "" else daily.lines().takeLast(15).joinToString("\n")
        val parts = ArrayList<String>()
        if (open.isNotEmpty()) {
            parts += "**Open scratchpad items:**"
            open.forEach { parts += "- [ ] ${it.text}" }
        }
        if (tail.isNotEmpty()) {
            parts += "**Recent daily log context:**\n$tail"
        }
        if (parts.isEmpty()) return
        store.appendDaily(
            content = "## Session Handoff\n" + parts.joinToString("\n"),
            stamp = "HANDOFF ${PiMemoryPaths.timestamp()} [$sessionTag]",
        )
        PiMemorySnapshot.markDirty(store.dir.absolutePath)
    }

    val systemPrompt: String = """
        You maintain a concise daily log for a personal AI assistant. Extract only durable,
        useful information. Do not invent facts. Do not include secrets, tokens, or passwords.
        Return markdown with the requested headings only.
    """.trimIndent()
}
