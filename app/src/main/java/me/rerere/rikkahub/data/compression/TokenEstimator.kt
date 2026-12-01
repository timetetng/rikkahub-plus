package me.rerere.rikkahub.data.compression

import com.knuddels.jtokkit.Encodings
import com.knuddels.jtokkit.api.Encoding
import com.knuddels.jtokkit.api.EncodingType
import java.util.concurrent.ConcurrentHashMap
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolOutputBudget

/**
 * Token 估算器：o200k_base（jtokkit）离线估算，失败回退 CJK/4 字符启发式。
 *
 * 关键点：必须把 Tool 的 name/input/output 也算进去。旧的
 * `estimateTokens(messages.joinToString { it.toText() })` 只取 Text part，
 * agent 会话里工具输出占 50%–80%，所以统计会明显偏少。
 *
 * o200k 不是 Claude/Gemini 的真实分词器，只用于近似；有 provider usage 时
 * 以真实值为准（见 TokenUsage.contextTokens）。
 */
object TokenEstimator {
    /** 图片/附件没有可靠的文本估算，按固定值保守算。 */
    const val IMAGE_TOKENS = 1_000
    private const val MESSAGE_OVERHEAD = 4
    private const val REQUEST_OVERHEAD = 3
    private const val CACHE_LIMIT = 512
    private const val CACHE_MAX_TEXT = 4_000

    /**
     * 懒加载：jtokkit 首次 getEncoding 会从 classpath 读 o200k 词表（几百 KB），
     * 只在真正需要估算时才付这个成本；加载失败就永久回退启发式。
     */
    private val encoding: Encoding? by lazy {
        runCatching {
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE)
        }.getOrNull()
    }

    private val cache = ConcurrentHashMap<String, Int>()

    /** 是否用上了 jtokkit（诊断/UI 可用）。 */
    val isPrecise: Boolean get() = encoding != null

    fun estimateText(text: String): Int {
        if (text.isEmpty()) return 0
        if (text.length <= CACHE_MAX_TEXT) {
            cache[text]?.let { return it }
        }
        val tokens = encoding?.let { enc ->
            runCatching { enc.countTokens(text) }.getOrNull()
        } ?: ToolOutputBudget.estimateTokens(text)
        if (text.length <= CACHE_MAX_TEXT && cache.size < CACHE_LIMIT) {
            cache[text] = tokens
        }
        return tokens
    }

    fun estimateParts(parts: List<UIMessagePart>): Int = parts.sumOf { part ->
        when (part) {
            is UIMessagePart.Text -> estimateText(part.text)
            is UIMessagePart.Image,
            is UIMessagePart.Video,
            is UIMessagePart.Audio -> IMAGE_TOKENS
            is UIMessagePart.Document ->
                IMAGE_TOKENS + estimateText(part.fileName) + estimateText(part.mime)
            // provider 通常不回传 reasoning，默认不计入上下文
            is UIMessagePart.Reasoning -> 0
            is UIMessagePart.Search -> 0
            is UIMessagePart.ToolCall ->
                estimateText(part.toolName) + estimateText(part.arguments)
            is UIMessagePart.ToolResult ->
                estimateText(part.toolName) +
                    estimateText(part.arguments.toString()) +
                    estimateText(part.content.toString())
            is UIMessagePart.ServerTool ->
                estimateText(part.toolName) +
                    (part.input?.let { estimateText(it.toString()) } ?: 0) +
                    (part.output?.let { estimateText(it.toString()) } ?: 0)
            is UIMessagePart.Tool ->
                estimateText(part.toolName) +
                    estimateText(part.input) +
                    estimateParts(part.output)
        }
    }

    fun estimateMessages(messages: List<UIMessage>): Int = messages.sumOf { message ->
        MESSAGE_OVERHEAD + estimateText(message.role.name) + estimateParts(message.parts)
    }

    fun estimateTools(tools: List<Tool>): Int = tools.sumOf { tool ->
        MESSAGE_OVERHEAD +
            estimateText(tool.name) +
            estimateText(tool.description) +
            estimateText(schemaText(tool))
    }

    /** 一次请求的总预算：消息 + 系统提示 + 工具 schema + 请求前缀。 */
    fun estimatePrompt(
        messages: List<UIMessage>,
        tools: List<Tool> = emptyList(),
        systemPrompt: String? = null,
    ): Int = REQUEST_OVERHEAD +
        estimateMessages(messages) +
        estimateTools(tools) +
        (systemPrompt?.let(::estimateText) ?: 0)

    private fun schemaText(tool: Tool): String {
        val schema = runCatching { tool.parameters() }.getOrNull() ?: return ""
        return when (schema) {
            is InputSchema.Obj -> buildString {
                append(schema.properties)
                schema.required?.let { append(' ').append(it.joinToString(",")) }
            }
        }
    }
}
