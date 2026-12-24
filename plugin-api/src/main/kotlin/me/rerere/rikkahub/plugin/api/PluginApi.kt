package me.rerere.rikkahub.plugin.api

/**
 * 插件入口。Kotlin/dex 插件在 plugin.json 里用 `"entry"` 指定实现类，
 * 类必须有无参构造函数，并在 activate 中注册工具/提示词/事件。
 */
interface RikkaPlugin {
    fun activate(context: PluginContext)
}

interface PluginContext {
    val pluginId: String
    val apiVersion: Int

    fun registerTool(tool: PluginTool)

    /**
     * 异步工具：execute 完成后调用 callback(parts, null)，失败调用 callback(null, error)。
     * callback 只取第一次调用；超时或插件关闭由宿主返回工具错误。
     */
    fun registerTool(tool: PluginAsyncTool)

    fun addSystemPromptSection(content: String, id: String = "main", priority: Int = 100)

    /**
     * 事件名：所有 PluginEventNames（generation/step/tool、app/screen、conversation/user.message）。
     * handler 收到事件 payload 的 JSON 字符串；返回 id 可传给 [off]。
     */
    fun on(event: String, handler: (String) -> Unit): String

    fun off(id: String): Boolean

    fun log(message: String)

    /** 需要 plugin.json 声明 permissions 包含 "storage"；字符串值 API。 */
    val storage: PluginStorage

    /** 需要 plugin.json 声明 permissions 包含 "settings"。 */
    val settings: PluginSettings

    fun setTimeout(delayMs: Long, callback: () -> Unit): String

    fun setInterval(delayMs: Long, callback: () -> Unit): String

    fun clearTimer(id: String)

    /**
     * messagesJson/contextJson 是与 JS 插件 transformer 相同的 JSON 字符串；
     * transform 必须返回修改后的 messages JSON 数组字符串。
     */
    fun addInputTransformer(transformer: PluginTransformer): Boolean

    fun addOutputTransformer(transformer: PluginTransformer): Boolean

    /** 需要 plugin.json 声明 permissions 包含 http:<origin>；回调在插件线程执行。 */
    fun fetch(request: PluginHttpRequest, callback: (PluginHttpResult) -> Unit)

    /**
     * 流式 fetch：timeoutMs 只限制等待响应头，响应开始后无总超时，靠 cancel()/关闭插件终止。
     * 回调在插件线程执行；同步参数/权限错误直接抛出，异步错误走 onError。
     * responseType == "text" 时 onChunk 收文本片段；base64 时每块独立 base64 编码。
     */
    fun fetchStream(request: PluginHttpRequest, listener: PluginHttpStreamListener): PluginHttpStreamHandle

    /**
     * 发应用内/系统通知。需要 permissions 包含 "notify"。
     * conversationId 省略时使用当前工具/事件上下文；没有上下文则要求显式传入。
     */
    fun notify(text: String, title: String? = null, conversationId: String? = null)

    /**
     * 向会话注入一条消息（纯文本）。需要 permissions 包含 "message"。
     * persist 控制写入会话/显示，modelVisible 控制是否发给模型，trigger 控制空闲时是否触发回复。
     * conversationId 省略时使用当前工具/事件上下文。
     */
    fun injectMessage(
        text: String,
        conversationId: String? = null,
        role: String = "user",
        persist: Boolean = true,
        modelVisible: Boolean = true,
        trigger: Boolean = true,
    )

    /**
     * 向会话注入一条带多 part（text/image/document/video/audio）的消息。需要 permissions 包含 "message"。
     * 语义同 [injectMessage]。
     */
    fun injectMessage(
        parts: List<PluginPart>,
        conversationId: String? = null,
        role: String = "user",
        persist: Boolean = true,
        modelVisible: Boolean = true,
        trigger: Boolean = true,
    )

    /**
     * 读附件内容（事件 user.message 的 parts 里的 url，或任意 data:/content://file:///绝对路径）。
     * 需要 permissions 包含 "media"；回调在插件线程执行，最大 12MB。
     */
    fun readAttachment(url: String, callback: (PluginAttachmentResult) -> Unit)

    /**
     * 生成文件/附件并落盘到 app 的 plugin-files/<插件 id>/，返回 content:// 地址。
     * 需要 permissions 包含 "files"；只允许写插件自己的目录，不接受路径。
     */
    val files: PluginFiles

    /**
     * 只读会话信息（摘要 / 分页消息摘要 / 单条消息详情）。需要 permissions 包含 "session"；
     * 回调在插件线程执行，返回 JSON 字符串。
     */
    val session: PluginSession

    /**
     * 单独的模型调用（列服务商/模型、非流式 chat）。需要 permissions 包含 "ai"；
     * 不暴露 API key，也不写入任何会话。回调在插件线程执行。
     */
    val ai: PluginAi

    /**
     * 只读助手卡信息（列表 / 当前 / 按 id）。需要 permissions 包含 "assistants"；
     * systemPrompt 原样返回，不做变量替换。回调在插件线程执行。
     */
    val assistants: PluginAssistants
}

interface PluginAi {
    /** 列出所有服务商及模型（只含非密钥信息）。 */
    fun listProviders(callback: (PluginAiResult) -> Unit)

    /** 列出模型；providerId 为空时列出全部服务商。 */
    fun listModels(providerId: String? = null, callback: (PluginAiResult) -> Unit)

    /**
     * 单次非流式 chat。可以不传 modelId 使用当前会话/助手默认模型；
     * assistantId 提供时默认取该助手的原样 systemPrompt 与默认模型。
     */
    fun chat(request: PluginAiChatRequest, callback: (PluginAiResult) -> Unit)
}

interface PluginAssistants {
    fun list(callback: (PluginAssistantsResult) -> Unit)

    /** 当前工具/事件上下文对应的助手；没有上下文时取全局当前助手。 */
    fun current(callback: (PluginAssistantsResult) -> Unit)

    /** 指定助手；assistantId 为空时等同 current。 */
    fun get(assistantId: String? = null, callback: (PluginAssistantsResult) -> Unit)
}

data class PluginAiChatMessage(
    val role: String,
    val content: String,
)

data class PluginAiChatRequest(
    val messages: List<PluginAiChatMessage> = emptyList(),
    val system: String? = null,
    val assistantId: String? = null,
    val providerId: String? = null,
    val modelId: String? = null,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val reasoningLevel: String? = null,
)

sealed class PluginAiResult {
    /** dataJson 是可直接 JSON.parse 的 JSON。 */
    data class Success(val dataJson: String) : PluginAiResult()

    data class Failure(val error: String) : PluginAiResult()
}

sealed class PluginAssistantsResult {
    /** dataJson 是可直接 JSON.parse 的 JSON。 */
    data class Success(val dataJson: String) : PluginAssistantsResult()

    data class Failure(val error: String) : PluginAssistantsResult()
}

interface PluginSession {
    /** 当前工具/事件所在会话的摘要；不传 conversationId 的其他方法也默认用它。 */
    fun current(callback: (PluginSessionResult) -> Unit)

    /** 指定会话或当前上下文会话的摘要；conversationId 为空时等同 current。 */
    fun get(conversationId: String? = null, callback: (PluginSessionResult) -> Unit)

    /** 当前选中分支的消息摘要分页（默认 offset=0, limit=50, 最大 200）。 */
    fun messages(
        request: PluginSessionMessagesRequest = PluginSessionMessagesRequest(),
        callback: (PluginSessionResult) -> Unit,
    )

    /** 单条消息详情；messageId 必填，conversationId 为空时用当前上下文会话。 */
    fun message(
        messageId: String,
        conversationId: String? = null,
        callback: (PluginSessionResult) -> Unit,
    )
}

interface PluginFiles {
    /** 一次性写入字节（最多 32MB）；返回可直接用于 PluginPart.Document 的信息。 */
    fun save(name: String, bytes: ByteArray, mime: String? = null): PluginFileInfo

    /** 一次性写入 UTF-8 文本（最多 32MB）。 */
    fun saveText(name: String, text: String, mime: String? = null): PluginFileInfo

    /** 开始流式写入（单文件最多 512MB）；必须 finish() 或 cancel()。 */
    fun begin(name: String, mime: String? = null): PluginFileWriter
}

interface PluginFileWriter {
    val id: String
    val fileName: String
    val mime: String

    fun append(bytes: ByteArray): Long

    fun appendText(text: String): Long

    fun appendBase64(base64: String): Long

    fun finish(): PluginFileInfo

    fun cancel()
}

/** 插件页面读取自己生成文件时返回的信息（base64 上限 12MB）。 */
data class PluginFileRead(
    val file: PluginFileInfo,
    val base64: String,
)

data class PluginFileInfo(
    val id: String,
    val url: String,
    val fileName: String,
    val mime: String,
    val size: Long,
) {
    fun toDocumentPart(): PluginPart = PluginPart.Document(
        url = url,
        fileName = fileName,
        mime = mime,
    )
}

interface PluginStorage {
    fun get(key: String): String?

    fun set(key: String, value: String)

    fun remove(key: String)
}

interface PluginSettings {
    fun get(key: String): String?

    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean

    fun getInt(key: String, defaultValue: Int = 0): Int

    fun all(): Map<String, String>
}

fun interface PluginTransformer {
    fun transform(messagesJson: String, contextJson: String): String
}

data class PluginHttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val bodyBase64: String? = null,
    val followRedirects: Boolean = false,
    val maxRedirects: Int = 5,
    val responseType: String = "text",
    val timeoutMs: Int = 20_000,
)

data class PluginHttpResponse(
    val status: Int,
    val url: String,
    val redirects: Int,
    val headers: Map<String, String>,
    val bodyText: String? = null,
    val bodyBase64: String? = null,
)

sealed class PluginHttpResult {
    data class Success(val response: PluginHttpResponse) : PluginHttpResult()

    data class Failure(val error: String) : PluginHttpResult()
}

data class PluginHttpStreamInfo(
    val status: Int,
    val url: String,
    val redirects: Int,
    val headers: Map<String, String>,
)

interface PluginHttpStreamListener {
    fun onOpen(info: PluginHttpStreamInfo) {}

    /** responseType=text 为文本片段；responseType=base64 为当前字节块的独立 base64 字符串。 */
    fun onChunk(chunk: String) {}

    fun onEnd() {}

    fun onError(error: String) {}
}

interface PluginHttpStreamHandle {
    fun cancel()
}

data class PluginTool(
    val name: String,
    val description: String = "",
    val parametersJson: String = """{"type":"object","properties":{}}""",
    val execute: (argsJson: String) -> List<PluginPart>?,
)

/**
 * 异步工具：execute 收到参数和完成回调，可在回调式 API 返回后再调用 callback。
 * callback(parts, null) 成功，callback(null, error) 失败；回调只取第一次。
 */
data class PluginAsyncTool(
    val name: String,
    val description: String = "",
    val parametersJson: String = """{"type":"object","properties":{}}""",
    val execute: (argsJson: String, callback: (List<PluginPart>?, String?) -> Unit) -> Unit,
)

sealed class PluginPart {
    data class Text(val text: String) : PluginPart()

    data class Image(
        val url: String? = null,
        val data: String? = null,
        val mimeType: String = "image/png",
    ) : PluginPart()

    data class Document(
        val url: String,
        val fileName: String,
        val mime: String = "text/plain",
    ) : PluginPart()

    data class Video(
        val url: String? = null,
        val data: String? = null,
        val mimeType: String = "video/mp4",
        val headers: Map<String, String> = emptyMap(),
    ) : PluginPart()

    data class Audio(
        val url: String? = null,
        val data: String? = null,
        val mimeType: String = "audio/mpeg",
        val headers: Map<String, String> = emptyMap(),
    ) : PluginPart()
}

data class PluginAttachment(
    val mime: String,
    val size: Long,
    val base64: String,
)

sealed class PluginAttachmentResult {
    data class Success(val attachment: PluginAttachment) : PluginAttachmentResult()

    data class Failure(val error: String) : PluginAttachmentResult()
}

data class PluginSessionMessagesRequest(
    val conversationId: String? = null,
    val offset: Int = 0,
    val limit: Int = 50,
)


sealed class PluginSessionResult {
    /** dataJson 是可直接 JSON.parse 的规范化 JSON。 */
    data class Success(val dataJson: String) : PluginSessionResult()

    data class Failure(val error: String) : PluginSessionResult()
}

object PluginApi {
    const val VERSION = 1
}

object PluginEventNames {
    const val GENERATION_START = "generation.start"
    const val GENERATION_END = "generation.end"
    const val STEP_START = "step.start"
    const val STEP_END = "step.end"
    const val TOOL_BEFORE = "tool.before"
    const val TOOL_AFTER = "tool.after"
    const val APP_START = "app.start"
    const val APP_FOREGROUND = "app.foreground"
    const val APP_BACKGROUND = "app.background"
    const val SCREEN_ON = "screen.on"
    const val SCREEN_OFF = "screen.off"
    const val CONVERSATION_CREATED = "conversation.created"
    const val CONVERSATION_DELETED = "conversation.deleted"
    const val USER_MESSAGE = "user.message"

    val ALL = setOf(
        GENERATION_START,
        GENERATION_END,
        STEP_START,
        STEP_END,
        TOOL_BEFORE,
        TOOL_AFTER,
        APP_START,
        APP_FOREGROUND,
        APP_BACKGROUND,
        SCREEN_ON,
        SCREEN_OFF,
        CONVERSATION_CREATED,
        CONVERSATION_DELETED,
        USER_MESSAGE,
    )
}
