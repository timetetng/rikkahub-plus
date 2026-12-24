package me.rerere.rikkahub.data.memory

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

private const val RESPONSE_PREVIEW_MAX_CHARS = 4_000
private const val RESPONSE_PREVIEW_MAX_LINES = 120

private fun previewBlock(label: String, content: String, mode: PiMemoryContext.Mode): String {
    val preview = PiMemoryContext.preview(
        content = content,
        maxLines = RESPONSE_PREVIEW_MAX_LINES,
        maxChars = RESPONSE_PREVIEW_MAX_CHARS,
        mode = mode,
    ) ?: return "$label: empty."
    val note = if (preview.truncated) {
        "\n[preview truncated: showing ${preview.previewLines}/${preview.totalLines} lines, " +
            "${preview.previewChars}/${preview.totalChars} chars]"
    } else {
        ""
    }
    return "$label (${preview.totalLines} lines, ${preview.totalChars} chars)\n\n${preview.text}$note"
}

/**
 * pi-memory 的工具集：memory_write / scratchpad / memory_read / memory_forget /
 * memory_restore / memory_search / memory_status。
 */
fun buildPiMemoryTools(
    store: PiMemoryStore,
    sessionTag: String,
): List<Tool> = listOf(
    Tool(
        name = "memory_write",
        description = """
            Write to memory files. Two targets:
            - 'long_term': Write to MEMORY.md (curated durable facts, decisions, preferences). Mode: 'append' or 'overwrite'.
            - 'daily': Append to today's daily log (daily/<YYYY-MM-DD>.md). Always appends.
            Use this when the user asks you to remember something, or when you learn important preferences/decisions.
            Use #tags (e.g. #decision, #preference, #lesson, #bug) and [[links]] (e.g. [[auth-strategy]]) in content to improve searchability.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { add("long_term"); add("daily") })
                        put("description", "Where to write: 'long_term' for MEMORY.md, 'daily' for today's daily log")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "Content to write (Markdown)")
                    })
                    put("mode", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { add("append"); add("overwrite") })
                        put("description", "Write mode for long_term target. Default: 'append'. Daily always appends.")
                    })
                },
                required = listOf("target", "content"),
            )
        },
        execute = {
            val params = it.jsonObject
            val target = params["target"]?.jsonPrimitive?.contentOrNull ?: error("target is required")
            val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
            val mode = params["mode"]?.jsonPrimitive?.contentOrNull ?: "append"
            val stamp = "${PiMemoryPaths.timestamp()} [$sessionTag]"
            when (target) {
                "daily" -> {
                    val existing = store.read(store.dailyFile()).orEmpty()
                    store.appendDaily(content, stamp)
                    val path = store.dailyFile().absolutePath
                    val snippet = if (existing.isBlank()) "\n\nDaily log was empty."
                    else "\n\n" + previewBlock("Existing daily log preview", existing, PiMemoryContext.Mode.END)
                    listOf(UIMessagePart.Text("Appended to daily log: $path$snippet"))
                }

                "long_term" -> {
                    val existing = store.read(store.longTermFile).orEmpty()
                    store.writeLongTerm(content, stamp, mode == "overwrite")
                    PiMemorySnapshot.markDirty(store.dir.absolutePath)
                    val snippet = if (existing.isBlank()) "\n\nMEMORY.md was empty."
                    else "\n\n" + previewBlock("Existing MEMORY.md preview", existing, PiMemoryContext.Mode.MIDDLE)
                    val verb = if (mode == "overwrite") "Overwrote" else "Appended to"
                    listOf(UIMessagePart.Text("$verb MEMORY.md$snippet"))
                }

                else -> error("unknown target: $target")
            }
        },
    ),
    Tool(
        name = "scratchpad",
        description = """
            Manage a checklist of things to fix later or keep in mind. Actions:
            - 'add': Add a new unchecked item (- [ ] text)
            - 'done': Mark an item as done (- [x] text). Match by substring.
            - 'undo': Uncheck a done item back to open. Match by substring.
            - 'clear_done': Remove all checked items from the list.
            - 'list': Show all items.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("add"); add("done"); add("undo"); add("clear_done"); add("list")
                            }
                        )
                        put("description", "What to do")
                    })
                    put("text", buildJsonObject {
                        put("type", "string")
                        put("description", "Item text for add, or substring to match for done/undo")
                    })
                },
                required = listOf("action"),
            )
        },
        execute = {
            val params = it.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
            val text = params["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val existing = store.read(store.scratchpadFile).orEmpty()
            when (action) {
                "list" -> {
                    val items = store.parseScratchpad(existing)
                    if (items.isEmpty()) {
                        listOf(UIMessagePart.Text("Scratchpad is empty."))
                    } else {
                        val serialized = buildString {
                            appendLine("# Scratchpad")
                            items.forEach { item ->
                                if (item.meta.isNotBlank()) appendLine(item.meta)
                                appendLine("- [${if (item.done) "x" else " "}] ${item.text}")
                            }
                        }
                        listOf(
                            UIMessagePart.Text(
                                previewBlock("Scratchpad preview", serialized, PiMemoryContext.Mode.START)
                            )
                        )
                    }
                }

                "add" -> {
                    require(text.isNotBlank()) { "'text' is required for add." }
                    store.scratchpadAdd(text, "<!-- ${PiMemoryPaths.timestamp()} [$sessionTag] -->")
                    listOf(UIMessagePart.Text("Added: - [ ] $text"))
                }

                "done", "undo" -> {
                    require(text.isNotBlank()) { "'text' is required for $action." }
                    val found = store.scratchpadToggle(text, action == "done")
                    if (!found) {
                        listOf(UIMessagePart.Text("No matching ${if (action == "done") "open" else "done"} item found for: \"$text\""))
                    } else {
                        listOf(UIMessagePart.Text("Updated scratchpad."))
                    }
                }

                "clear_done" -> {
                    val removed = store.scratchpadClearDone()
                    listOf(UIMessagePart.Text("Cleared $removed done item(s)."))
                }

                else -> error("unknown action: $action")
            }
        },
    ),
    Tool(
        name = "memory_read",
        description = """
            Read a memory file. Targets:
            - 'long_term': Read MEMORY.md
            - 'scratchpad': Read SCRATCHPAD.md
            - 'daily': Read a specific day's log (default: today). Pass date as YYYY-MM-DD.
            - 'list': List all daily log files.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("target", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray { add("long_term"); add("scratchpad"); add("daily"); add("list") }
                        )
                    })
                    put("date", buildJsonObject {
                        put("type", "string")
                        put("description", "Date for daily log (YYYY-MM-DD). Default: today.")
                    })
                },
                required = listOf("target"),
            )
        },
        execute = {
            val params = it.jsonObject
            val target = params["target"]?.jsonPrimitive?.contentOrNull ?: error("target is required")
            when (target) {
                "list" -> {
                    val dates = store.dailyDates()
                    if (dates.isEmpty()) {
                        listOf(UIMessagePart.Text("No daily logs found."))
                    } else {
                        listOf(UIMessagePart.Text("Daily logs:\n" + dates.joinToString("\n") { "- $it.md" }))
                    }
                }

                "daily" -> {
                    val date = params["date"]?.jsonPrimitive?.contentOrNull ?: PiMemoryPaths.today()
                    if (!PiMemoryPaths.isDate(date)) {
                        listOf(UIMessagePart.Text("Invalid date format: $date. Use YYYY-MM-DD."))
                    } else {
                        val content = store.read(store.dailyFile(date))
                        if (content.isNullOrBlank()) {
                            listOf(UIMessagePart.Text("No daily log for $date."))
                        } else {
                            listOf(UIMessagePart.Text(content))
                        }
                    }
                }

                "scratchpad" -> {
                    val content = store.read(store.scratchpadFile)
                    listOf(UIMessagePart.Text(content?.takeIf { it.isNotBlank() }
                        ?: "SCRATCHPAD.md is empty or does not exist."))
                }

                else -> {
                    val content = store.read(store.longTermFile)
                    listOf(UIMessagePart.Text(content?.takeIf { it.isNotBlank() }
                        ?: "MEMORY.md is empty or does not exist."))
                }
            }
        },
    ),
    Tool(
        name = "memory_forget",
        description = """
            Delete outdated or incorrect facts from memory. Removes every entry/paragraph
            containing the match string (case-insensitive substring) from MEMORY.md, or from
            a daily log when target='daily'. Every deletion creates a durable recovery record
            whose visible recovery ID can be passed to memory_restore if the deletion was wrong.
            Use this when the user corrects a stored fact or a memory is no longer true.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("match", buildJsonObject {
                        put("type", "string")
                        put("description", "Case-insensitive substring identifying the fact(s) to remove")
                    })
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { add("long_term"); add("daily") })
                        put("description", "Where to delete from: 'long_term' (MEMORY.md, default) or 'daily'")
                    })
                    put("date", buildJsonObject {
                        put("type", "string")
                        put("description", "Daily log date (YYYY-MM-DD) when target='daily'. Default: today.")
                    })
                },
                required = listOf("match"),
            )
        },
        execute = {
            val params = it.jsonObject
            val match = params["match"]?.jsonPrimitive?.contentOrNull.orEmpty()
            require(match.isNotBlank()) { "'match' must not be empty." }
            val target = params["target"]?.jsonPrimitive?.contentOrNull ?: "long_term"
            val date = params["date"]?.jsonPrimitive?.contentOrNull
            if (target == "daily" && date != null && !PiMemoryPaths.isDate(date)) {
                listOf(UIMessagePart.Text("Invalid date format: $date. Use YYYY-MM-DD."))
            } else {
                val (removed, recoveryId) = store.forget(target, date, match)
                if (removed == 0 || recoveryId == null) {
                    listOf(UIMessagePart.Text("No entries matching \"$match\"."))
                } else {
                    PiMemorySnapshot.markDirty(store.dir.absolutePath)
                    listOf(
                        UIMessagePart.Text(
                            "Removed $removed entr${if (removed == 1) "y" else "ies"}. " +
                                "Recovery ID: $recoveryId. To undo this deletion, call memory_restore with that ID."
                        )
                    )
                }
            }
        },
    ),
    Tool(
        name = "memory_restore",
        description = "Restore entries removed by memory_forget using the recovery ID returned by that tool. " +
            "Restoration is idempotent and appends only missing entries, so later memory writes survive.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("recoveryId", buildJsonObject {
                        put("type", "string")
                        put("description", "Recovery ID returned by memory_forget")
                    })
                },
                required = listOf("recoveryId"),
            )
        },
        execute = {
            val id = it.jsonObject["recoveryId"]?.jsonPrimitive?.contentOrNull ?: error("recoveryId is required")
            val (restored, pathOrMessage) = store.restore(id)
            if (restored > 0) {
                PiMemorySnapshot.markDirty(store.dir.absolutePath)
                listOf(UIMessagePart.Text("Restored $restored entr${if (restored == 1) "y" else "ies"} to $pathOrMessage."))
            } else {
                listOf(UIMessagePart.Text(pathOrMessage))
            }
        },
    ),
    Tool(
        name = "memory_search",
        description = """
            Search across all memory files (MEMORY.md, SCRATCHPAD.md, daily logs).
            Modes: 'keyword' (default). Android 上没有向量检索，semantic/deep 会退回 keyword。
            Best for specific terms, dates, names, #tags, [[links]]. If the first search does not
            find what you need, try rephrasing.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "Search query")
                    })
                    put("mode", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { add("keyword"); add("semantic"); add("deep") })
                        put("description", "Search mode. Default: 'keyword'.")
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max results (default: 5)")
                    })
                },
                required = listOf("query"),
            )
        },
        execute = {
            val params = it.jsonObject
            val query = params["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val mode = params["mode"]?.jsonPrimitive?.contentOrNull ?: "keyword"
            if (query.isBlank()) {
                listOf(UIMessagePart.Text("query must not be empty."))
            } else {
                val limit = (params["limit"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(1, 25)
                val hits = PiMemorySearch.search(store, query, limit)
                listOf(UIMessagePart.Text(PiMemorySearch.render(hits, query, mode)))
            }
        },
    ),
    Tool(
        name = "memory_status",
        description = "Report the health of the memory system: where files live, what's stored, and the active configuration.",
        parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
        execute = {
            val inv = store.inventory()
            val text = buildString {
                appendLine("# Memory status")
                appendLine()
                appendLine("- Memory dir: ${inv.dir}")
                appendLine("- MEMORY.md: ${inv.longTermChars} chars")
                appendLine("- Scratchpad: ${inv.scratchpadOpen} open / ${inv.scratchpadTotal} total")
                appendLine("- Daily logs: ${inv.dailyCount}${inv.latestDaily?.let { " (latest $it)" } ?: ""}")
                appendLine()
                appendLine("## Search")
                appendLine("- Mode: keyword (local BM25); semantic/deep unavailable on Android")
            }
            listOf(UIMessagePart.Text(text))
        },
    ),
)
