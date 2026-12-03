package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.compression.AcpAdapter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.compression.CompressionEngine
import me.rerere.rikkahub.data.compression.TokenEstimator
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid

/**
 * P1 上下文压缩工具：模型可以自己查用量、压区间、解压、搜索历史。
 *
 * ref 方案：不往每条消息里注入标签（省 token），`ctx_status` 返回
 * `m001` 这种「当前快照」编号；压缩时按同一份消息列表解析。
 */
fun createCompressionTools(
    conversationId: Uuid,
    conversationRepo: ConversationRepository,
    compressionEngine: CompressionEngine,
    settings: Settings,
): List<Tool> {
    suspend fun loadConversation(): Conversation =
        conversationRepo.getConversationById(conversationId)
            ?: error("conversation not found: $conversationId")

    fun formatTokens(tokens: Int): String = when {
        tokens >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", tokens / 1000.0)
        else -> tokens.toString()
    }

    fun preview(message: UIMessage, max: Int = 80): String =
        message.toText().replace('\n', ' ').trim().take(max)

    fun refOf(index: Int): String = "m" + (index + 1).toString().padStart(3, '0')

    fun indexOfRef(ref: String, size: Int): Int? {
        val raw = ref.trim().removePrefix("m").toIntOrNull() ?: return null
        val index = raw - 1
        return index.takeIf { it in 0 until size }
    }

    val statusTool = Tool(
        name = "ctx_status",
        description = """
            Show current context usage, compression blocks, and compressible ranges.
            Message refs look like m001 (1-based index in the CURRENT conversation snapshot); they are only valid until messages change.
        """.trimIndent().replace("\n", " "),
        needsApproval = { false },
        parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) },
        execute = {
            val conversation = loadConversation()
            val messages = conversation.currentMessages
            val state = compressionEngine.loadState(conversationId)
            val window = settings.contextWindowTokens.coerceAtLeast(1_000)
            val view = compressionEngine.applyView(
                conversationId = conversationId,
                messages = messages,
                keepRecentMessages = settings.compressKeepRecentMessages,
                keepRecentTokens = settings.compressKeepRecentTokens,
            )
            val used = TokenEstimator.estimateMessages(view)
            val saved = state.activeBlocks().sumOf { it.savingsTokens }
            val ranges = compressionEngine.selectRanges(
                conversationId = conversationId,
                messages = messages,
                desiredTokens = (window / 10).coerceAtLeast(2_000),
                keepRecentMessages = settings.compressKeepRecentMessages,
                keepRecentTokens = settings.compressKeepRecentTokens,
            )

            val text = buildString {
                append("used≈").append(formatTokens(used)).append(" / ").append(formatTokens(window))
                append(" (").append(used * 100 / window).append("%)\n")
                append("blocks=").append(state.activeBlocks().size)
                append(" saved≈").append(formatTokens(saved)).append('\n')
                if (state.rules.isNotEmpty()) {
                    append("rules=").append(state.rules.size).append('\n')
                    state.rules.forEach { rule ->
                        append(rule.id).append(" · ").append(rule.text.take(80)).append('\n')
                    }
                }

                state.activeBlocks().forEach { block ->
                    append(block.id).append(" T").append(block.tier)
                    append(" ").append(block.sourceCount).append(" msgs ")
                    append(formatTokens(block.originalTokens)).append(" → ").append(formatTokens(block.summaryTokens))
                    if (block.topic.isNotBlank()) append(" · ").append(block.topic)
                    append('\n')
                }

                append("\nmessages (mNNN = index + 1, oldest first):\n")
                messages.take(300).forEachIndexed { index, message ->
                    append(refOf(index)).append(" [").append(message.role.name.lowercase()).append("] ")
                    append('"').append(preview(message)).append('"').append('\n')
                }
                if (messages.size > 300) {
                    append("... ").append(messages.size - 300).append(" newer messages omitted (refs still valid)\n")
                }

                append("\ncompressible:\n")
                if (ranges.isEmpty()) {
                    append("(none)\n")
                } else {
                    ranges.forEach { range ->
                        append(refOf(range.startIndex)).append("..").append(refOf(range.endIndex))
                        append(" ").append(range.endIndex - range.startIndex + 1).append(" msgs ")
                        append(formatTokens(range.tokens)).append(" tokens\n")
                    }
                }
            }
            listOf(UIMessagePart.Text(ToolOutputBudget.headTail(text).text))
        },
    )

    val compressTool = Tool(
        name = "ctx_compress",
        description = """
            Replace message ranges with summary blocks. The original messages are never deleted and can be restored with ctx_decompress.
            Each range needs start/end refs from ctx_status, a short topic, and a self-contained summary.
        """.trimIndent().replace("\n", " "),
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("ranges", buildJsonObject {
                        put("type", "array")
                        put("description", "Ranges to compress, oldest first")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("start", buildJsonObject { put("type", "string"); put("description", "e.g. m001") })
                                put("end", buildJsonObject { put("type", "string"); put("description", "e.g. m006") })
                                put("topic", buildJsonObject { put("type", "string") })
                                put("summary", buildJsonObject {
                                    put("type", "string")
                                    put("description", "Keep paths, function names, errors, decisions and user intent")
                                })
                            })
                            put("required", kotlinx.serialization.json.buildJsonArray {
                                add(JsonPrimitive("start"))
                                add(JsonPrimitive("end"))
                                add(JsonPrimitive("summary"))
                            })
                        })
                    })
                },
                required = listOf("ranges"),
            )
        },
        execute = { args ->
            val conversation = loadConversation()
            val messages = conversation.currentMessages
            val items = args.jsonObject["ranges"]?.jsonArray
                ?: error("ctx_compress: 'ranges' is required")

            val report = StringBuilder()
            var done = 0
            items.forEachIndexed { i, element ->
                val obj = element.jsonObject
                val startRef = obj["start"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val endRef = obj["end"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val summary = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val topic = obj["topic"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val start = indexOfRef(startRef, messages.size)
                val end = indexOfRef(endRef, messages.size)
                if (start == null || end == null) {
                    report.append("range#").append(i + 1).append(": bad ref ($startRef..$endRef)\n")
                    return@forEachIndexed
                }
                if (summary.isBlank()) {
                    report.append("range#").append(i + 1).append(": empty summary\n")
                    return@forEachIndexed
                }
                if (!compressionEngine.canCompress(
                        conversationId = conversationId,
                        messages = messages,
                        start = start,
                        end = end,
                        keepRecentMessages = settings.compressKeepRecentMessages,
                        keepRecentTokens = settings.compressKeepRecentTokens,
                    )
                ) {
                    report.append("range#").append(i + 1)
                        .append(": protected/overlapping/out of range\n")
                    return@forEachIndexed
                }
                val block = compressionEngine.addBlock(
                    conversationId = conversationId,
                    messages = messages,
                    range = CompressionEngine.CompressRange(start, end, tokenSum(messages, start, end)),
                    summary = summary,
                    topic = topic,
                )
                if (block == null) {
                    report.append("range#").append(i + 1).append(": failed to add block\n")
                } else {
                    done++
                    report.append(block.id).append(" <- ").append(refOf(start)).append("..").append(refOf(end))
                        .append(" (").append(block.sourceCount).append(" msgs)\n")
                }
            }
            listOf(
                UIMessagePart.Text(
                    buildString {
                        append("compressed ").append(done).append(" range(s); the next request uses the new view.\n")
                        append(report)
                    }
                )
            )
        },
    )

    val decompressTool = Tool(
        name = "ctx_decompress",
        description = """
            Restore a compressed block: mark it inactive and return the original messages (capped at 30K chars).
        """.trimIndent().replace("\n", " "),
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("blockId", buildJsonObject {
                        put("type", "string")
                        put("description", "Block id from ctx_status, e.g. b1")
                    })
                },
                required = listOf("blockId"),
            )
        },
        execute = { args ->
            val blockId = args.jsonObject["blockId"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val block = compressionEngine.deactivateBlock(conversationId, blockId)
                ?: error("ctx_decompress: no active block '$blockId'")
            val conversation = loadConversation()
            val messages = conversation.currentMessages
            val indexById = messages.withIndex().associate { it.value.id to it.index }
            val start = indexById[block.startMessageId]
            val end = indexById[block.endMessageId]
            val original = if (start != null && end != null && start <= end) {
                AcpAdapter.stripAcpTags(
                    messages.subList(start, end + 1).joinToString("\n\n") { it.summaryAsText() }
                )
            } else {
                "(original messages are no longer in the current branch)"
            }
            val body = if (original.length > 30_000) {
                original.take(30_000) + "\n...[truncated at 30K chars; use ctx_search for details]"
            } else {
                original
            }
            listOf(
                UIMessagePart.Text(
                    "block $blockId deactivated; it will be re-expanded on the next request.\n\n$body"
                )
            )
        },
    )

    val searchTool = Tool(
        name = "ctx_search",
        description = """
            Search compressed blocks and message text for a keyword; returns block ids / message refs and short previews.
        """.trimIndent().replace("\n", " "),
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject { put("type", "string") })
                },
                required = listOf("query"),
            )
        },
        execute = { args ->
            val query = args.jsonObject["query"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (query.isBlank()) error("ctx_search: 'query' is required")
            val conversation = loadConversation()
            val messages = conversation.currentMessages
            val state = compressionEngine.loadState(conversationId)
            val hits = StringBuilder()
            var count = 0

            state.activeBlocks().forEach { block ->
                if (block.topic.contains(query, ignoreCase = true) ||
                    block.summary.contains(query, ignoreCase = true)
                ) {
                    count++
                    hits.append(block.id).append(" [block ").append(block.sourceCount).append(" msgs] ")
                        .append(block.summary.replace('\n', ' ').take(160)).append('\n')
                }
            }
            messages.forEachIndexed { index, message ->
                if (count >= 20) return@forEachIndexed
                val text = message.toText()
                if (text.contains(query, ignoreCase = true)) {
                    count++
                    val at = text.indexOf(query, ignoreCase = true).coerceAtLeast(0)
                    val from = (at - 60).coerceAtLeast(0)
                    hits.append(refOf(index)).append(" [").append(message.role.name.lowercase()).append("] ")
                        .append(text.substring(from, (from + 160).coerceAtMost(text.length)).replace('\n', ' '))
                        .append('\n')
                }
            }
            listOf(
                UIMessagePart.Text(
                    if (count == 0) "no matches for '$query'" else "matches: $count\n$hits"
                )
            )
        },
    )

    val ruleTool = Tool(
        name = CompressionEngine.RULE_TOOL_NAME,
        description = """
            Record a short, principle-level reminder that must survive context compression. Use it for behavioral corrections the user has had to repeat more than once, project invariants the user explicitly asked you to remember, and pitfalls you ran into once and must not run into again. Keep each rule short and principle-level. Recorded rules are hard-protected from compression and stay visible in the conversation. Omit the rule argument to list recorded rules.
        """.trimIndent().replace("\n", " "),
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("rule", buildJsonObject {
                        put("type", "string")
                        put("description", "The reminder to record — short and principle-level. Omit this argument to list all recorded rules instead.")
                    })
                },
                required = emptyList(),
            )
        },
        execute = { args ->
            val text = args.jsonObject["rule"]?.jsonPrimitive?.contentOrNull
            val output = if (text == null) {
                val rules = compressionEngine.listRules(conversationId)
                if (rules.isEmpty()) {
                    "No rules recorded."
                } else {
                    rules.mapIndexed { index, rule -> "${index + 1}. [${rule.id}] ${rule.text}" }
                        .joinToString("\n")
                }
            } else {
                val result = compressionEngine.addRule(conversationId, text)
                if (result.error != null) {
                    result.error
                } else {
                    "Recorded ${result.rule!!.id}: ${result.rule.text}"
                }
            }
            listOf(UIMessagePart.Text(output))
        },
    )

    return listOf(statusTool, compressTool, decompressTool, searchTool, ruleTool)
}

private fun tokenSum(messages: List<UIMessage>, start: Int, end: Int): Int =
    if (start in messages.indices && end in messages.indices && start <= end) {
        TokenEstimator.estimateMessages(messages.subList(start, end + 1))
    } else 0
