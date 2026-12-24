package me.rerere.rikkahub.plugin

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid

private const val PLUGIN_AI_TAG = "PluginAiService"
private const val MAX_CHAT_MESSAGES = 128
private const val MAX_SYSTEM_CHARS = 200_000
private const val MAX_SINGLE_MESSAGE_CHARS = 200_000
private const val MAX_TOTAL_CHAT_CHARS = 1_000_000
private const val CHAT_TIMEOUT_MS = 300_000L

private val pluginAiJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/**
 * 插件模型 / 助手卡 API 的宿主实现。
 * 只返回非密钥信息；chat 复用当前设置里的 Provider 与模型，不暴露 apiKey。
 * 生成不写入会话、不触发工具，只是单独一次非流式模型调用。
 */
class PluginAiService(
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val conversationRepository: ConversationRepository,
) {
    fun listProvidersJson(): String {
        val settings = settingsStore.settingsFlow.value
        return buildJsonObject {
            put("providers", buildJsonArray {
                settings.providers.forEach { provider ->
                    add(providerJson(provider))
                }
            })
        }.toString()
    }

    fun listModelsJson(providerId: String?): String {
        val settings = settingsStore.settingsFlow.value
        val providers = if (providerId.isNullOrBlank()) {
            settings.providers
        } else {
            val id = parseUuid(providerId, "providerId")
            listOf(settings.providers.firstOrNull { it.id == id } ?: error("provider not found: $providerId"))
        }
        return buildJsonObject {
            put("models", buildJsonArray {
                providers.forEach { provider ->
                    provider.models.forEach { model ->
                        add(modelJson(model, provider))
                    }
                }
            })
        }.toString()
    }

    fun listAssistantsJson(): String {
        val settings = settingsStore.settingsFlow.value
        return buildJsonObject {
            put("assistants", buildJsonArray {
                settings.assistants.forEach { assistant ->
                    add(assistantJson(assistant, settings))
                }
            })
        }.toString()
    }

    internal suspend fun currentAssistantJson(context: PluginCallContext?): String {
        val settings = settingsStore.settingsFlow.value
        val assistant = resolveCurrentAssistant(settings, context)
        return assistantJson(assistant, settings).toString()
    }

    internal suspend fun getAssistantJson(rawId: String?, context: PluginCallContext?): String {
        if (rawId.isNullOrBlank()) return currentAssistantJson(context)
        val settings = settingsStore.settingsFlow.value
        val id = parseUuid(rawId, "assistantId")
        val assistant = settings.getAssistantById(id) ?: error("assistant not found: $rawId")
        return assistantJson(assistant, settings).toString()
    }

    internal suspend fun chatJson(requestJson: String, context: PluginCallContext?): String {
        val root = runCatching { pluginAiJson.parseToJsonElement(requestJson) }
            .getOrElse { error("bad ai.chat request: ${it.message}") }
        val obj = when (root) {
            is JsonObject -> root
            is JsonPrimitive -> JsonObject(
                mapOf(
                    "messages" to JsonArray(
                        listOf(
                            buildJsonObject {
                                put("role", "user")
                                put("content", root.content)
                            }
                        )
                    )
                )
            )

            else -> error("bad ai.chat request")
        }
        val settings = settingsStore.settingsFlow.value
        val assistant = obj.optionalString("assistantId")?.takeIf { it.isNotBlank() }?.let { raw ->
            val id = parseUuid(raw, "assistantId")
            settings.getAssistantById(id) ?: error("assistant not found: $raw")
        }
        val messages = parseChatMessages(obj, assistant)
        val providerId = obj.optionalString("providerId")?.takeIf { it.isNotBlank() }
        val modelId = obj.optionalString("modelId")?.takeIf { it.isNotBlank() }
        val resolved = resolveChatModel(settings, providerId, modelId, assistant, context)
        val (model, providerSetting) = resolved
        if (model.type != ModelType.CHAT) {
            error("selected model is not a chat model: ${model.displayName.ifBlank { model.modelId }}")
        }
        val temperature = obj.optionalFloat("temperature") ?: assistant?.temperature
        val topP = obj.optionalFloat("topP") ?: assistant?.topP
        val maxTokens = obj.optionalInt("maxTokens") ?: assistant?.maxTokens
        if (temperature != null && !temperature.isFinite()) error("invalid temperature")
        if (temperature != null && (temperature < 0f || temperature > 2f)) error("temperature must be between 0 and 2")
        if (topP != null && !topP.isFinite()) error("invalid topP")
        if (topP != null && (topP < 0f || topP > 1f)) error("topP must be between 0 and 1")
        if (maxTokens != null && (maxTokens < 1 || maxTokens > 1_000_000)) error("maxTokens out of range")
        val reasoningLevel = obj.optionalString("reasoningLevel")?.takeIf { it.isNotBlank() }?.let { raw ->
            ReasoningLevel.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: error("invalid reasoningLevel: $raw")
        } ?: assistant?.reasoningLevel ?: ReasoningLevel.OFF
        val provider = providerManager.getProviderByType(providerSetting)
        val result = try {
            withTimeout(CHAT_TIMEOUT_MS) {
                provider.generateText(
                    providerSetting = providerSetting,
                    messages = messages,
                    params = TextGenerationParams(
                        model = model,
                        temperature = temperature,
                        topP = topP,
                        maxTokens = maxTokens,
                        reasoningLevel = reasoningLevel,
                        customHeaders = model.customHeaders,
                        customBody = model.customBodies,
                    ),
                )
            }
        } catch (e: TimeoutCancellationException) {
            error("model request timed out after ${CHAT_TIMEOUT_MS}ms")
        }
        val message = result.message
        val reasoning = message.parts.filterIsInstance<UIMessagePart.Reasoning>()
            .joinToString("\n") { it.reasoning }
        return buildJsonObject {
            put("id", result.id)
            put("model", modelJson(model, providerSetting))
            put("text", message.toText())
            put("reasoning", reasoning)
            put("parts", buildJsonArray {
                message.parts.forEach { part ->
                    when (part) {
                        is UIMessagePart.Text -> add(buildJsonObject {
                            put("type", "text")
                            put("text", part.text)
                        })
                        is UIMessagePart.Reasoning -> add(buildJsonObject {
                            put("type", "reasoning")
                            put("reasoning", part.reasoning)
                        })
                        else -> Unit
                    }
                }
            })
            put("finishReason", result.finishReason?.let(::JsonPrimitive) ?: JsonNull)
            put("usage", result.usage?.let(::usageJson) ?: JsonNull)
        }.toString()
    }

    private suspend fun resolveCurrentAssistant(settings: Settings, context: PluginCallContext?): Assistant {
        val direct = context?.assistantId?.let { settings.getAssistantById(it) }
        if (direct != null) return direct
        val cid = context?.conversationId
        if (cid != null) {
            val conversation = conversationRepository.getConversationById(cid)
            val byConversation = conversation?.let { settings.getAssistantById(it.assistantId) }
            if (byConversation != null) return byConversation
        }
        return settings.getAssistantById(settings.assistantId) ?: settings.getCurrentAssistant()
    }

    private fun parseChatMessages(obj: JsonObject, assistant: Assistant?): List<UIMessage> {
        val rawMessages = obj["messages"]
        val arr = when (rawMessages) {
            null, is JsonNull -> error("messages is required")
            is JsonArray -> rawMessages
            else -> error("messages must be an array")
        }
        if (arr.size > MAX_CHAT_MESSAGES) error("too many messages (limit $MAX_CHAT_MESSAGES)")
        if (arr.isEmpty()) error("messages is required")
        val explicitSystem = if (obj.containsKey("system") && obj["system"] !is JsonNull) {
            obj.optionalString("system") ?: error("system must be a string")
        } else {
            null
        }
        val system = explicitSystem ?: assistant?.systemPrompt
        if (system != null && system.length > MAX_SYSTEM_CHARS) error("system prompt too long")
        val out = mutableListOf<UIMessage>()
        var totalChars = system?.length ?: 0
        if (!system.isNullOrBlank()) out += UIMessage.system(system)
        arr.forEachIndexed { index, element ->
            val item = element as? JsonObject ?: error("messages[$index] must be an object")
            val role = item.optionalString("role")?.trim()?.lowercase()
                ?: error("messages[$index].role is required")
            if (role != "system" && role != "user" && role != "assistant") {
                error("messages[$index].role must be system, user, or assistant")
            }
            val content = item.optionalString("content")
                ?: error("messages[$index].content is required")
            if (content.length > MAX_SINGLE_MESSAGE_CHARS) error("messages[$index] too long")
            totalChars += content.length
            if (totalChars > MAX_TOTAL_CHAT_CHARS) error("chat request too large")
            out += when (role) {
                "system" -> UIMessage.system(content)
                "assistant" -> UIMessage.assistant(content)
                else -> UIMessage.user(content)
            }
        }
        if (out.none { it.role != me.rerere.ai.core.MessageRole.SYSTEM }) {
            error("messages needs at least one user or assistant message")
        }
        return out
    }

    private suspend fun resolveChatModel(
        settings: Settings,
        providerId: String?,
        modelId: String?,
        assistant: Assistant?,
        context: PluginCallContext?,
    ): Pair<Model, ProviderSetting> {
        if (providerId != null) {
            val pid = parseUuid(providerId, "providerId")
            val provider = settings.providers.firstOrNull { it.id == pid }
                ?: error("provider not found: $providerId")
            val model = if (modelId != null) {
                findModelInProvider(provider, modelId)
                    ?: error("model not found in provider: $modelId")
            } else {
                provider.models.firstOrNull { it.type == ModelType.CHAT }
                    ?: error("no chat model in provider: ${provider.name}")
            }
            return model to provider
        }
        if (modelId != null) {
            val ordered = settings.providers.filter { it.enabled } + settings.providers.filterNot { it.enabled }
            val uuid = runCatching { Uuid.parse(modelId) }.getOrNull()
            if (uuid != null) {
                ordered.forEach { provider ->
                    provider.models.firstOrNull { it.id == uuid }?.let { return it to provider }
                }
            }
            ordered.forEach { provider ->
                provider.models.firstOrNull { it.modelId == modelId }?.let { return it to provider }
            }
            error("model not found: $modelId")
        }
        val preferredAssistant = assistant ?: resolveContextAssistant(settings, context)
        val modelUuid = preferredAssistant?.chatModelId ?: settings.chatModelId
        val model = settings.findModelById(modelUuid) ?: settings.findModelById(settings.chatModelId)
            ?: error("no model configured")
        val provider = model.findProvider(settings.providers)
            ?: error("provider not found for model: ${model.displayName.ifBlank { model.modelId }}")
        return model to provider
    }

    private suspend fun resolveContextAssistant(settings: Settings, context: PluginCallContext?): Assistant? {
        context?.assistantId?.let { id -> settings.getAssistantById(id)?.let { return it } }
        val cid = context?.conversationId
        if (cid != null) {
            val conversation = conversationRepository.getConversationById(cid)
            conversation?.let { settings.getAssistantById(it.assistantId) }?.let { return it }
        }
        return settings.getAssistantById(settings.assistantId) ?: settings.assistants.firstOrNull()
    }

    private fun findModelInProvider(provider: ProviderSetting, rawModelId: String): Model? {
        val uuid = runCatching { Uuid.parse(rawModelId) }.getOrNull()
        if (uuid != null) {
            provider.models.firstOrNull { it.id == uuid }?.let { return it }
        }
        return provider.models.firstOrNull { it.modelId == rawModelId }
    }

    private fun providerJson(provider: ProviderSetting): JsonObject = buildJsonObject {
        put("id", provider.id.toString())
        put("name", provider.name)
        put("enabled", provider.enabled)
        put("type", providerType(provider))
        put("models", buildJsonArray {
            provider.models.forEach { model -> add(modelJson(model, provider = null)) }
        })
    }

    private fun providerType(provider: ProviderSetting): String = when (provider) {
        is ProviderSetting.OpenAI -> "openai"
        is ProviderSetting.Google -> "google"
        is ProviderSetting.Claude -> "claude"
    }

    private fun modelJson(model: Model, provider: ProviderSetting?): JsonObject = buildJsonObject {
        put("id", model.id.toString())
        put("modelId", model.modelId)
        put("displayName", model.displayName)
        put("type", model.type.name.lowercase())
        put("abilities", buildJsonArray {
            model.abilities.forEach { add(JsonPrimitive(it.name.lowercase())) }
        })
        put("inputModalities", buildJsonArray {
            model.inputModalities.forEach { add(JsonPrimitive(it.name.lowercase())) }
        })
        put("outputModalities", buildJsonArray {
            model.outputModalities.forEach { add(JsonPrimitive(it.name.lowercase())) }
        })
        if (provider != null) {
            put("providerId", provider.id.toString())
            put("providerName", provider.name)
        } else {
            put("providerId", JsonNull)
            put("providerName", JsonNull)
        }
    }

    private fun assistantJson(assistant: Assistant, settings: Settings): JsonObject {
        val effectiveModelId = assistant.chatModelId ?: settings.chatModelId
        val model = settings.findModelById(effectiveModelId)
        val provider = model?.findProvider(settings.providers)
        return buildJsonObject {
            put("id", assistant.id.toString())
            put("name", assistant.name)
            put("systemPrompt", assistant.systemPrompt)
            put("chatModelId", assistant.chatModelId?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            put("model", if (model != null) modelJson(model, provider) else JsonNull)
            put("temperature", assistant.temperature?.let(::JsonPrimitive) ?: JsonNull)
            put("topP", assistant.topP?.let(::JsonPrimitive) ?: JsonNull)
            put("maxTokens", assistant.maxTokens?.let(::JsonPrimitive) ?: JsonNull)
            put("reasoningLevel", assistant.reasoningLevel.name.lowercase())
            put("enabledPlugins", buildJsonArray {
                assistant.enabledPlugins.forEach { add(JsonPrimitive(it)) }
            })
        }
    }

    private fun usageJson(usage: TokenUsage): JsonObject = buildJsonObject {
        put("promptTokens", usage.promptTokens)
        put("completionTokens", usage.completionTokens)
        put("cachedTokens", usage.cachedTokens)
        put("totalTokens", usage.totalTokens)
        put("contextTokens", usage.contextTokens)
        put("calls", usage.calls)
    }

    private fun JsonObject.optionalString(key: String): String? {
        val value = this[key] ?: return null
        if (value is JsonNull) return null
        val primitive = value as? JsonPrimitive ?: error("$key must be a string")
        if (!primitive.isString) error("$key must be a string")
        return primitive.content
    }

    private fun JsonObject.optionalFloat(key: String): Float? {
        val value = this[key] ?: return null
        if (value is JsonNull) return null
        val primitive = value as? JsonPrimitive ?: error("$key must be a number")
        val text = primitive.contentOrNull ?: error("$key must be a number")
        return text.toFloatOrNull() ?: error("$key must be a number")
    }

    private fun JsonObject.optionalInt(key: String): Int? {
        val value = this[key] ?: return null
        if (value is JsonNull) return null
        val primitive = value as? JsonPrimitive ?: error("$key must be an integer")
        val text = primitive.contentOrNull ?: error("$key must be an integer")
        val asDouble = text.toDoubleOrNull() ?: error("$key must be an integer")
        if (!asDouble.isFinite() || asDouble % 1.0 != 0.0 || asDouble < Int.MIN_VALUE || asDouble > Int.MAX_VALUE) {
            error("$key must be an integer")
        }
        return asDouble.toInt()
    }

    private fun parseUuid(raw: String, label: String): Uuid =
        runCatching { Uuid.parse(raw.trim()) }.getOrNull() ?: error("invalid $label")
}
