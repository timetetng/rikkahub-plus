package me.rerere.rikkahub.plugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import kotlin.uuid.Uuid

/** 工具/事件回调的会话上下文，供 rikka.notify / rikka.injectMessage 省略 conversationId 时使用。 */
internal data class PluginCallContext(
    val conversationId: Uuid? = null,
    val assistantId: Uuid? = null,
)

/**
 * JS / Kotlin-dex 插件运行时的共同接口；PluginManager 只通过它管理插件贡献。
 */
internal interface PluginRuntime {
    val manifest: PluginManifest
    val dirName: String
    val lastError: String?
    val toolCount: Int
    val promptCount: Int
    val handlesInputTransformer: Boolean
    val handlesOutputTransformer: Boolean
    val handlesUserMessageInterceptor: Boolean get() = false

    suspend fun start()
    fun buildTools(context: PluginCallContext? = null): List<Tool>
    fun promptSections(): List<PluginPromptEntry>
    suspend fun transformMessages(kind: String, messages: List<UIMessage>, tctx: TransformerContext): List<UIMessage>
    fun handlesEvent(event: String): Boolean
    fun postEvent(event: String, payloadJson: String)

    /** 用户消息已落库后、触发生成前调用；返回 true 表示已接管，不触发模型回复。 */
    suspend fun interceptUserMessage(payloadJson: String): Boolean = false
    fun updateSettings(values: JsonObject)
    fun readStorageValue(key: String): JsonElement?
    fun writeStorageValue(key: String, value: JsonElement)
    fun removeStorageValue(key: String)
    suspend fun close()
}
