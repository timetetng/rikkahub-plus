package me.rerere.rikkahub.plugin

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext

/** 插件输入 transformer：把消息链交给 JS，失败时原样返回。 */
internal class PluginInputTransformer(
    private val runtime: PluginRuntime,
) : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        return runtime.transformMessages("input", messages, ctx)
    }
}

/**
 * 插件输出 transformer。
 * 输出侧只在一步生成结束时调用一次（流式中间更新不做 JS 往返），避免高频调用拖慢生成。
 */
internal class PluginOutputTransformer(
    private val runtime: PluginRuntime,
) : OutputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> = messages

    override suspend fun onGenerationFinish(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        return runtime.transformMessages("output", messages, ctx)
    }
}
