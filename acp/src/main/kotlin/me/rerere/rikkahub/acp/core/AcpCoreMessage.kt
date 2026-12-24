package me.rerere.rikkahub.acp.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * acp-kernel CoreMessage 的 Kotlin 等价物。
 *
 * 一条 UIMessage 可能拆成多条 core：文本/推理/工具调用/工具结果各自独立，
 * 这样 ref、prune、tool-pair 边界才能和 pi 的 8 段管线逐条对齐。
 */
@Serializable
enum class AcpRole {
    @SerialName("user")
    USER,

    @SerialName("assistant")
    ASSISTANT,

    @SerialName("system")
    SYSTEM,

    @SerialName("tool")
    TOOL,
}

@Serializable
enum class AcpContentType {
    @SerialName("text")
    TEXT,

    @SerialName("tool-call")
    TOOL_CALL,

    @SerialName("tool-result")
    TOOL_RESULT,

    @SerialName("reasoning")
    REASONING,
}

@Serializable
data class AcpCoreMessage(
    val id: String,
    val role: AcpRole,
    val contentType: AcpContentType,
    val text: String = "",
    val toolName: String? = null,
    val toolCallId: String? = null,
    /** Host-projected reasoning tokens that ride along each request. */
    val thinkingTokens: Int = 0,
    /** Host checkpoint marker: this message renders a still-active block. */
    val summaryOfBlockId: String? = null,
    /** Host extension: carries image/video/audio/document payload; kernel treats it as protected. */
    val hasMedia: Boolean = false,
    /** Host extension: media URL of a whole-message media part (image/video/audio/document). */
    val mediaUrl: String? = null,
    /** Host extension: "image" | "video" | "audio" | "document". */
    val mediaKind: String? = null,
    val mediaFileName: String? = null,
    val mediaMime: String? = null,
    /** Host extension: image parts attached to a tool result's output. */
    val mediaUrls: List<String> = emptyList(),
) {
    val isToolMessage: Boolean
        get() = contentType == AcpContentType.TOOL_CALL || contentType == AcpContentType.TOOL_RESULT
}

/** acp-kernel 的 baseIdOf：`id#part` 取 `#` 前部分。 */
fun baseIdOf(id: String): String {
    val hash = id.indexOf('#')
    return if (hash > 0) id.substring(0, hash) else id
}
