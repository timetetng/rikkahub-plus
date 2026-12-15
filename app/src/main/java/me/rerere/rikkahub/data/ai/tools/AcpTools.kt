package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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
import me.rerere.rikkahub.acp.core.AcpConfig
import me.rerere.rikkahub.acp.core.AcpPipeline
import me.rerere.rikkahub.data.compression.AcpRuntime
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.compression.toAcpConfig
import me.rerere.rikkahub.data.ai.contextTokensFromUsage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid

/** ACP 工具层：compress / decompress / search_context / acp_status / acp_rule。 */
fun createAcpTools(
    conversationId: Uuid,
    conversationRepo: ConversationRepository,
    acpRuntime: AcpRuntime,
    settings: Settings,
): List<Tool> {
    suspend fun loadConversation(): Conversation =
        conversationRepo.getConversationById(conversationId)
            ?: error("conversation not found: $conversationId")

    fun config(): AcpConfig = settings.toAcpConfig()

    fun ensureRefs(messages: List<UIMessage>): AcpRuntime.ProcessResult =
        acpRuntime.process(conversationId, messages, config())

    val compress = Tool(
        name = "compress",
        description = """
            Replace consumed conversation ranges with detailed summaries, identified by refs from acp_status or the ACP nudge.
            TWO MODES:
            1) T1 (distill raw messages): pass message refs (startId=m00012, endId=m00048). Call ONCE per compression event with EVERY listed range in content[]; containing fewer than the N listed ranges is a protocol error — do not split into serial calls.
            2) T2/T3 (distill old compressed blocks): when acp_status shows many active T1 blocks whose summaries still exceed the target, or the nudge says tier=2/3 with "tier targets", pass startId = first target block's startRef and endId = last block's endRef. Active blocks covered by the range are absorbed and replaced by one higher-tier block; keep the merged summary shorter than the originals (distill, do not repeat them verbatim).
            Each summary must preserve timeline, decisions, facts, code paths, errors, and open tasks. T1 target 2000-4000 tokens each; T2/T3 aim for ~500-2000 tokens. Do NOT write a few sentences.
        """.trimIndent().replace("\n", " "),
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("content", buildJsonObject {
                        put("type", "array")
                        put("description", "MUST contain every listed range in this ONE call: {startId,endId,summary,topic?}; summary 2000-4000 tokens each")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("startId", buildJsonObject { put("type", "string") })
                                put("endId", buildJsonObject { put("type", "string") })
                                put("startRef", buildJsonObject { put("type", "string") })
                                put("endRef", buildJsonObject { put("type", "string") })
                                put("summary", buildJsonObject { put("type", "string") })
                                put("topic", buildJsonObject { put("type", "string") })
                            })
                            put("required", buildJsonArray { })
                        })
                    })
                },
                required = emptyList(),
            )
        },
        execute = { args ->
            val conversation = loadConversation()
            val messages = conversation.currentMessages
            ensureRefs(messages)
            val obj = args.jsonObject
            val specs = mutableListOf<AcpPipeline.RangeSpec>()
            val content = obj["content"]
            if (content is kotlinx.serialization.json.JsonArray) {
                content.forEach { element ->
                    val item = element.jsonObject
                    val start = item["startId"]?.jsonPrimitive?.contentOrNull
                        ?: item["startRef"]?.jsonPrimitive?.contentOrNull
                    val end = item["endId"]?.jsonPrimitive?.contentOrNull
                        ?: item["endRef"]?.jsonPrimitive?.contentOrNull
                    val summary = item["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (start != null && end != null && summary.isNotBlank()) {
                        specs += AcpPipeline.RangeSpec(
                            startRef = start,
                            endRef = end,
                            summary = summary,
                            topic = item["topic"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        )
                    }
                }
            }
            val flatStart = obj["startId"]?.jsonPrimitive?.contentOrNull
                ?: obj["startRef"]?.jsonPrimitive?.contentOrNull
            val flatEnd = obj["endId"]?.jsonPrimitive?.contentOrNull
                ?: obj["endRef"]?.jsonPrimitive?.contentOrNull
            val flatSummary = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (specs.isEmpty() && flatStart != null && flatEnd != null && flatSummary.isNotBlank()) {
                specs += AcpPipeline.RangeSpec(
                    startRef = flatStart,
                    endRef = flatEnd,
                    summary = flatSummary,
                    topic = obj["topic"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
            }
            if (specs.isEmpty()) {
                return@Tool listOf(UIMessagePart.Text("compress: no valid ranges — provide content[{startId,endId,summary}] or flat startId/endId/summary."))
            }
            val result = acpRuntime.applyCompression(conversationId, messages, config(), specs)
            val text = buildString {
                append("compressed=").append(result.blocksCreated)
                if (result.errors.isNotEmpty()) append(" errors=").append(result.errors.joinToString("; "))
                if (result.warnings.isNotEmpty()) append(" warnings=").append(result.warnings.joinToString("; "))
                // 只用 ACP 自己的估算，不再拿上一轮旧 usage 比例换算（旧 usage 是压前的，会放大 after）。
                // 权威读数由 acp_status 提供；compress 结束后应调用一次 acp_status。
                val estBefore = result.beforeTokens
                val estAfter = result.afterTokens
                fun k(tokens: Int): String =
                    if (tokens >= 1_000) String.format("%.1fk", tokens / 1000.0) else tokens.toString()
                append("\ncontext ≈").append(k(estBefore)).append(" → ").append(k(estAfter))
                    .append(" (ACP estimate; call acp_status for the authoritative reading)")
            }
            listOf(UIMessagePart.Text(text))
        },
    )

    val decompress = Tool(
        name = "decompress",
        description = "Restore compressed blocks by block id (b1, b2...).",
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("blockIds", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                    })
                    put("blockId", buildJsonObject { put("type", "string") })
                },
                required = emptyList(),
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val ids = mutableListOf<String>()
            obj["blockIds"]?.let { element ->
                if (element is kotlinx.serialization.json.JsonArray) {
                    element.forEach { ids += it.jsonPrimitive.contentOrNull.orEmpty() }
                }
            }
            obj["blockId"]?.jsonPrimitive?.contentOrNull?.let { ids += it }
            val restored = acpRuntime.decompress(conversationId, ids.filter { it.isNotBlank() })
            listOf(UIMessagePart.Text(if (restored.isEmpty()) "no matching blocks" else "restored: ${restored.joinToString(", ")}"))
        },
    )

    val status = Tool(
        name = "acp_status",
        description = "Context status: sent-view token breakdown (tool/text/summaries, top tools), active compression blocks (each showing [startRef..endRef] for T2/T3 distillation), estimate vs provider usage, nudge decision, compressible+protected ranges, rules.",
        needsApproval = { false },
        parameters = { InputSchema.Obj(properties = buildJsonObject { }, required = emptyList()) },
        execute = {
            val conversation = loadConversation()
            listOf(UIMessagePart.Text(acpRuntime.status(conversationId, conversation.currentMessages, config())))
        },
    )

    val search = Tool(
        name = "search_context",
        description = "Search the current conversation for a keyword and return refs/snippets.",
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
            val query = args.jsonObject["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val conversation = loadConversation()
            listOf(UIMessagePart.Text(acpRuntime.search(conversationId, conversation.currentMessages, query)))
        },
    )

    val rule = Tool(
        name = "acp_rule",
        description = """Record or list short principle-level rules that must survive context compression.
            Use ONLY for instructions that must still apply after old messages are summarized, e.g. "always answer in Chinese" or "never write to /Download".
            Do NOT store general memories, user preferences, or task notes here — use the memory tools instead.
            action: add (default) | list | delete (needs id) | clear.
            text: one principle, ≤300 chars."""
            .trimIndent(),
        needsApproval = { false },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("text", buildJsonObject {
                        put("type", "string")
                        put("description", "Rule text, one principle, ≤300 chars. Required for add.")
                    })
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("description", "add (default) to record, list to show all, delete to remove one by id, clear to remove all.")
                    })
                    put("id", buildJsonObject {
                        put("type", "string")
                        put("description", "Rule id (e.g. rule1). Required for delete.")
                    })
                },
                required = emptyList(),
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val action = obj["action"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "add" }
            val id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (action == "list" || (action == "add" && text.isBlank())) {
                val rules = acpRuntime.rules(conversationId)
                return@Tool listOf(UIMessagePart.Text(
                    if (rules.isEmpty()) "no rules" else rules.joinToString("\n") { "${it.id}: ${it.text}" }
                ))
            }
            when (action) {
                "delete", "remove" -> {
                    if (id.isBlank()) return@Tool listOf(UIMessagePart.Text("acp_rule: delete needs id, e.g. {\"action\":\"delete\",\"id\":\"rule1\"}"))
                    val removed = acpRuntime.removeRule(conversationId, id)
                    return@Tool listOf(UIMessagePart.Text(if (removed) "deleted $id" else "acp_rule: no rule $id"))
                }
                "clear" -> {
                    val n = acpRuntime.clearRules(conversationId)
                    return@Tool listOf(UIMessagePart.Text("cleared $n rules"))
                }
            }
            acpRuntime.addRule(conversationId, text).fold(
                onSuccess = { listOf(UIMessagePart.Text("recorded ${it.id}: ${it.text}")) },
                onFailure = { listOf(UIMessagePart.Text("acp_rule: ${it.message}")) },
            )
        },
    )

    return listOf(compress, decompress, status, search, rule)
}
