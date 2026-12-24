package me.rerere.rikkahub.plugin

import kotlinx.serialization.json.JsonObject

/** 插件事件名。宿主只派发这些事件。 */
val PLUGIN_EVENT_NAMES: Set<String> = setOf(
    // 生成内事件（按当前助手 enabledPlugins 过滤）
    "generation.start",
    "generation.end",
    "step.start",
    "step.end",
    "tool.before",
    "tool.after",
    // app 级事件（发给任意助手启用了该插件的插件；无会话字段为 null）
    "app.start",
    "app.foreground",
    "app.background",
    "screen.on",
    "screen.off",
    // 会话事件（按任意助手启用集合过滤）
    "conversation.created",
    "conversation.deleted",
    "user.message",
)

/**
 * 一次生成使用的插件事件出口：调用方已经按助手的 enabledPlugins 过滤过。
 * 实现方应异步派发，不能阻塞生成流程。
 */
fun interface PluginEventSink {
    fun emit(event: String, payload: JsonObject)
}
