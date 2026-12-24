package me.rerere.rikkahub.plugin

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import kotlin.uuid.Uuid

/** 插件发起的应用内/系统通知请求。 */
data class PluginNotifyRequest(
    val pluginId: String,
    val title: String?,
    val text: String,
    val conversationId: Uuid?,
)

/** 插件发起的消息注入请求。 */
data class PluginInjectMessageRequest(
    val pluginId: String,
    val conversationId: Uuid,
    val parts: List<UIMessagePart>,
    val role: String,
    val persist: Boolean,
    val modelVisible: Boolean,
    val trigger: Boolean,
)

interface PluginHostBridge {
    /** 返回错误消息，null 表示成功。 */
    fun notify(request: PluginNotifyRequest): String?

    /** 返回错误消息，null 表示已入队。 */
    fun injectMessage(request: PluginInjectMessageRequest): String?
}

/** 插件 injectMessage -> ChatService 的进程内队列。ChatService 未创建时由 Channel 暂存。 */
class PluginMessageBus {
    private val channel = Channel<PluginInjectMessageRequest>(capacity = 64)

    val requests: ReceiveChannel<PluginInjectMessageRequest> get() = channel

    fun tryEnqueue(request: PluginInjectMessageRequest): Boolean = channel.trySend(request).isSuccess
}

class PluginHostBridgeImpl(
    private val appEventBus: AppEventBus,
    private val messageBus: PluginMessageBus,
) : PluginHostBridge {
    override fun notify(request: PluginNotifyRequest): String? {
        if (request.text.isBlank()) return "text is required"
        val ok = appEventBus.tryEmit(
            AppEvent.PluginNotification(
                pluginId = request.pluginId,
                title = request.title,
                text = request.text,
                conversationId = request.conversationId,
            )
        )
        return if (ok) null else "notification queue full"
    }

    override fun injectMessage(request: PluginInjectMessageRequest): String? {
        if (request.parts.isEmpty()) return "parts is required"
        if (request.role != "user" && request.role != "system" && request.role != "assistant") {
            return "role must be user, system or assistant"
        }
        return if (messageBus.tryEnqueue(request)) null else "message queue full"
    }
}
