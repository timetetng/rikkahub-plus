package me.rerere.rikkahub.data.memory

import java.io.File

/**
 * pi-memory 的上下文注入规则（上限、截断优先级、快照）。
 *
 * 优先级：scratchpad > 今天日志 > 搜索结果 > MEMORY.md > 昨天日志，总上限 16K 字符。
 */
object PiMemoryContext {
    const val LONG_TERM_MAX_CHARS = 4_000
    const val LONG_TERM_MAX_LINES = 150
    const val SCRATCHPAD_MAX_CHARS = 2_000
    const val SCRATCHPAD_MAX_LINES = 120
    const val DAILY_MAX_CHARS = 3_000
    const val DAILY_MAX_LINES = 120
    const val SEARCH_MAX_CHARS = 2_500
    const val SEARCH_MAX_LINES = 80
    const val TOTAL_MAX_CHARS = 16_000

    fun build(store: PiMemoryStore, searchResults: String = ""): String {
        val sections = ArrayList<String>()

        val scratchpad = store.read(store.scratchpadFile)
        if (!scratchpad.isNullOrBlank()) {
            val open = store.parseScratchpad(scratchpad).filterNot { it.done }
            if (open.isNotEmpty()) {
                val text = buildString {
                    appendLine("# Scratchpad")
                    open.forEach { item ->
                        if (item.meta.isNotBlank()) appendLine(item.meta)
                        appendLine("- [ ] ${item.text}")
                    }
                }
                section("## SCRATCHPAD.md (working context)", text, Mode.START, SCRATCHPAD_MAX_LINES, SCRATCHPAD_MAX_CHARS)
                    ?.let(sections::add)
            }
        }

        val today = PiMemoryPaths.today()
        store.read(store.dailyFile(today))?.takeIf { it.isNotBlank() }?.let { content ->
            section("## Daily log: $today (today)", content, Mode.END, DAILY_MAX_LINES, DAILY_MAX_CHARS)
                ?.let(sections::add)
        }

        if (searchResults.isNotBlank()) {
            section("## Relevant memories (auto-retrieved)", searchResults, Mode.START, SEARCH_MAX_LINES, SEARCH_MAX_CHARS)
                ?.let(sections::add)
        }

        store.read(store.longTermFile)?.takeIf { it.isNotBlank() }?.let { content ->
            section("## MEMORY.md (long-term)", content, Mode.MIDDLE, LONG_TERM_MAX_LINES, LONG_TERM_MAX_CHARS)
                ?.let(sections::add)
        }

        val yesterday = PiMemoryPaths.yesterday()
        store.read(store.dailyFile(yesterday))?.takeIf { it.isNotBlank() }?.let { content ->
            section("## Daily log: $yesterday (yesterday)", content, Mode.END, DAILY_MAX_LINES, DAILY_MAX_CHARS)
                ?.let(sections::add)
        }

        if (sections.isEmpty()) return ""
        val context = "# Memory\n\n" + sections.joinToString("\n\n---\n\n")
        if (context.length <= TOTAL_MAX_CHARS) return context
        val trimmed = truncateText(context, TOTAL_MAX_CHARS, Mode.START)
        return trimmed.first + "\n\n[truncated overall context: showing ${trimmed.first.length}/${context.length} chars]"
    }

    fun injectedBlock(store: PiMemoryStore, snapshot: PiMemorySnapshot.Snapshot): String {
        if (snapshot.text.isBlank()) return ""
        return buildString {
            appendLine("<pi_memory>")
            appendLine("## Memory")
            appendLine(
                "Snapshot ${snapshot.reason} at ${snapshot.at}. " +
                    "Use memory_read / memory_search for the authoritative latest state; " +
                    "recent writes may also be visible in tool-call history."
            )
            appendLine("The following memory files have been loaded. Use the memory_write tool to persist important information.")
            appendLine("- Decisions, preferences, and durable facts → MEMORY.md")
            appendLine("- Day-to-day notes and running context → daily/<YYYY-MM-DD>.md")
            appendLine("- Things to fix later or keep in mind → scratchpad tool")
            appendLine("- Use memory_search to find past context across all memory files (keyword).")
            appendLine("- Use #tags (e.g. #decision, #preference) and [[links]] (e.g. [[auth-strategy]]) in memory content to improve future search recall.")
            appendLine("- If someone says \"remember this,\" write it immediately.")
            appendLine()
            append(snapshot.text)
            appendLine()
            append("</pi_memory>")
        }
    }

    fun section(label: String, content: String, mode: Mode, maxLines: Int, maxChars: Int): String? {
        val preview = preview(content, maxLines, maxChars, mode) ?: return null
        val note = if (preview.truncated) {
            "\n\n[truncated: showing ${preview.previewLines}/${preview.totalLines} lines, " +
                "${preview.previewChars}/${preview.totalChars} chars]"
        } else {
            ""
        }
        return "$label\n\n${preview.text}$note"
    }

    fun preview(
        content: String,
        maxLines: Int,
        maxChars: Int,
        mode: Mode,
    ): Preview? {
        val normalized = content.trim()
        if (normalized.isEmpty()) return null
        val lines = normalized.split("\n")
        val totalLines = lines.size
        val totalChars = normalized.length
        val lineResult = truncateLines(lines, maxLines, mode)
        val text = lineResult.first.joinToString("\n")
        val charResult = truncateText(text, maxChars, mode)
        val preview = charResult.first
        return Preview(
            text = preview,
            truncated = lineResult.second || charResult.second,
            totalLines = totalLines,
            totalChars = totalChars,
            previewLines = if (preview.isEmpty()) 0 else preview.split("\n").size,
            previewChars = preview.length,
        )
    }

    private fun truncateLines(lines: List<String>, maxLines: Int, mode: Mode): Pair<List<String>, Boolean> {
        if (maxLines <= 0 || lines.size <= maxLines) return lines to false
        return when (mode) {
            Mode.END -> lines.takeLast(maxLines) to true
            Mode.START -> lines.take(maxLines) to true
            Mode.MIDDLE -> {
                if (maxLines <= 1) return lines.take(maxLines) to true
                val keep = maxLines - 1
                val head = (keep + 1) / 2
                val tail = keep / 2
                (lines.take(head) + "... (truncated) ..." + lines.takeLast(tail)) to true
            }
        }
    }

    private fun truncateText(text: String, maxChars: Int, mode: Mode): Pair<String, Boolean> {
        if (maxChars <= 0 || text.length <= maxChars) return text to false
        return when (mode) {
            Mode.END -> text.takeLast(maxChars) to true
            Mode.START -> text.take(maxChars) to true
            Mode.MIDDLE -> {
                val marker = "... (truncated) ..."
                val keep = maxChars - marker.length
                if (keep <= 0) return text.take(maxChars) to true
                val head = (keep + 1) / 2
                val tail = keep / 2
                (text.take(head) + marker + text.takeLast(tail)) to true
            }
        }
    }

    enum class Mode { START, END, MIDDLE }

    data class Preview(
        val text: String,
        val truncated: Boolean,
        val totalLines: Int,
        val totalChars: Int,
        val previewLines: Int,
        val previewChars: Int,
    )
}

/**
 * KV 缓存稳定的记忆快照：只在明确检查点刷新，其余轮次输出完全相同的字节。
 */
object PiMemorySnapshot {
    data class Snapshot(
        val dir: String,
        val day: String,
        val text: String,
        val reason: String,
        val at: String,
    )

    private val snapshots = HashMap<String, Snapshot>()
    private val dirtyDirs = HashSet<String>()

    @Synchronized
    fun markDirty(dir: String) {
        dirtyDirs.add(dir)
    }

    @Synchronized
    fun get(store: PiMemoryStore): Snapshot {
        val today = PiMemoryPaths.today()
        val key = store.dir.absolutePath
        val current = snapshots[key]
        val changed = dirtyDirs.remove(key)
        if (current != null && !changed && current.day == today) return current
        val reason = when {
            current == null -> "session_start"
            changed -> "memory_write"
            else -> "day_rollover"
        }
        val snapshot = Snapshot(
            dir = key,
            day = today,
            text = PiMemoryContext.build(store),
            reason = reason,
            at = PiMemoryPaths.timestamp(),
        )
        snapshots[key] = snapshot
        return snapshot
    }

    @Synchronized
    fun reset() {
        snapshots.clear()
        dirtyDirs.clear()
    }
}

