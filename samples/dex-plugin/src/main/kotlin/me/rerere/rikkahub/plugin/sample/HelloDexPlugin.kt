package me.rerere.rikkahub.plugin.sample

import me.rerere.rikkahub.plugin.api.PluginAiChatMessage
import me.rerere.rikkahub.plugin.api.PluginAiChatRequest
import me.rerere.rikkahub.plugin.api.PluginAiResult
import me.rerere.rikkahub.plugin.api.PluginAsyncTool
import me.rerere.rikkahub.plugin.api.PluginContext
import me.rerere.rikkahub.plugin.api.PluginEventNames
import me.rerere.rikkahub.plugin.api.PluginHttpRequest
import me.rerere.rikkahub.plugin.api.PluginHttpResult
import me.rerere.rikkahub.plugin.api.PluginPart
import me.rerere.rikkahub.plugin.api.PluginTool
import me.rerere.rikkahub.plugin.api.RikkaPlugin

/**
 * Kotlin/dex 插件示例：
 * - 注册 ping / dex_ops / dex_stats / dex_file / dex_ai_chat 工具
 * - 注入系统提示词并监听 tool.after 事件
 * - 验证 storage/settings/timer/fetch/transformer/files 落盘
 */
class HelloDexPlugin : RikkaPlugin {
    @Volatile
    private var timerFired: Int = 0

    @Volatile
    private var lastFetch: String = "none"

    @Volatile
    private var inputTransformerHits: Int = 0

    @Volatile
    private var outputTransformerHits: Int = 0

    override fun activate(context: PluginContext) {
        context.log("hello_dex activated (api=${context.apiVersion})")
        context.log(
            "hello_dex settings greeting=${context.settings.get("greeting")} " +
                "limit=${context.settings.getInt("limit", 0)}"
        )

        context.addSystemPromptSection(
            content = "hello_dex 插件已启用；需要问候时调用 hello_dex_ping，调试能力用 hello_dex_dex_ops / hello_dex_dex_stats。",
            id = "hello-dex",
            priority = 90,
        )

        context.addInputTransformer { messagesJson, _ ->
            inputTransformerHits++
            context.log("dex input transformer hit messages=${messagesJson.length} chars")
            messagesJson
        }
        context.addOutputTransformer { messagesJson, _ ->
            outputTransformerHits++
            context.log("dex output transformer hit messages=${messagesJson.length} chars")
            messagesJson
        }

        context.registerTool(
            PluginTool(
                name = "ping",
                description = "Return a greeting from the hello_dex Kotlin/dex sample plugin.",
                parametersJson = """{"type":"object","properties":{"who":{"type":"string","description":"Who to greet"}},"required":[]}""",
                execute = { args ->
                    val who = Regex("\"who\"\\s*:\\s*\"([^\"]*)\"")
                        .find(args)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.takeIf { it.isNotBlank() }
                        ?: "world"
                    listOf(PluginPart.Text("hello dex, $who"))
                },
            )
        )

        context.registerTool(
            PluginTool(
                name = "dex_ops",
                description = "Exercise dex plugin storage/settings/timer/fetch/transformers.",
                parametersJson = """{"type":"object","properties":{},"required":[]}""",
                execute = {
                    context.storage.set("note", "hello from dex")
                    val note = context.storage.get("note")
                    val greeting = context.settings.get("greeting")
                    val limit = context.settings.getInt("limit", -1)
                    lastFetch = "pending"
                    context.setTimeout(120L) {
                        timerFired++
                        context.log("dex timer fired count=$timerFired")
                    }
                    context.fetch(
                        PluginHttpRequest(url = "http://127.0.0.1:8766/hello", timeoutMs = 5000)
                    ) { result ->
                        lastFetch = when (result) {
                            is PluginHttpResult.Success ->
                                "${result.response.status} ${result.response.bodyText?.trim()?.take(40)}"
                            is PluginHttpResult.Failure -> "error: ${result.error}"
                        }
                        context.log("dex fetch -> $lastFetch")
                    }
                    listOf(
                        PluginPart.Text(
                            "note=$note greeting=$greeting limit=$limit timerFired=$timerFired " +
                                "lastFetch=$lastFetch txIn=$inputTransformerHits txOut=$outputTransformerHits"
                        )
                    )
                },
            )
        )

        context.registerTool(
            PluginTool(
                name = "dex_stats",
                description = "Read hello_dex plugin storage/settings/timer/fetch/transformer stats.",
                parametersJson = """{"type":"object","properties":{},"required":[]}""",
                execute = {
                    val note = context.storage.get("note")
                    val greeting = context.settings.get("greeting")
                    listOf(
                        PluginPart.Text(
                            "note=$note greeting=$greeting timerFired=$timerFired lastFetch=$lastFetch " +
                                "txIn=$inputTransformerHits txOut=$outputTransformerHits"
                        )
                    )
                },
            )
        )

        context.registerTool(
            PluginTool(
                name = "dex_file",
                description = "Write generated files via context.files and return document parts.",
                parametersJson = """{"type":"object","properties":{"name":{"type":"string"}},"required":[]}""",
                execute = { args ->
                    val name = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
                        .find(args)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.takeIf { it.isNotBlank() }
                        ?: "hello_dex-note.txt"
                    val saved = context.files.saveText(name, "hello from dex files\n", "text/plain")
                    val writer = context.files.begin("hello_dex-stream.txt", "text/plain")
                    writer.appendText("streamed from dex\n")
                    writer.appendBase64("aGVsbG8gZGV4Cg==")
                    val streamed = writer.finish()
                    listOf(
                        saved.toDocumentPart(),
                        streamed.toDocumentPart(),
                        PluginPart.Text("dex files saved: saved=${saved.size} streamed=${streamed.size}"),
                    )
                },
            )
        )

        context.registerTool(
            PluginAsyncTool(
                name = "dex_ai_chat",
                description = "Async dex tool: call context.ai.chat and return the model reply after the callback completes.",
                parametersJson = """{"type":"object","properties":{"prompt":{"type":"string","description":"User prompt"}},"required":[]}""",
                execute = { args, callback ->
                    val prompt = args.substringAfter("prompt", "")
                        .substringAfter(":", "")
                        .trim()
                        .trim('"', ',', '}', ' ')
                        .takeIf { it.isNotBlank() }
                        ?: "用一句不超过八个字的话打个招呼"
                    val request = PluginAiChatRequest(
                        messages = listOf(PluginAiChatMessage(role = "user", content = prompt))
                    )
                    context.ai.chat(request) { result ->
                        when (result) {
                            is PluginAiResult.Success -> callback(
                                listOf(PluginPart.Text("dex ai chat: ${result.dataJson}")),
                                null,
                            )
                            is PluginAiResult.Failure -> callback(null, result.error)
                        }
                    }
                },
            )
        )

        val id = context.on(PluginEventNames.TOOL_AFTER) { payload ->
            val tool = Regex("\"toolName\"\\s*:\\s*\"([^\"]*)\"")
                .find(payload)
                ?.groupValues
                ?.getOrNull(1)
            if (tool?.contains("hello_dex") == true) {
                context.log("hello_dex saw tool.after: $tool")
            }
        }
        context.log("hello_dex event handler id=$id")
    }
}
