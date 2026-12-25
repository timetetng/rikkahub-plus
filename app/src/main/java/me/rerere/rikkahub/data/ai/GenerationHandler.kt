package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.acp.core.AcpConfig
import me.rerere.rikkahub.data.compression.AcpAdapter
import me.rerere.rikkahub.data.compression.AcpRuntime
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.findSafeInsertIndex
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.compression.toAcpConfig
import me.rerere.rikkahub.data.ai.tools.ToolOutputBudget
import me.rerere.rikkahub.data.memory.PiMemoryContext
import me.rerere.rikkahub.data.memory.PiMemoryMigration
import me.rerere.rikkahub.data.memory.PiMemoryPaths
import me.rerere.rikkahub.data.memory.PiMemorySnapshot
import me.rerere.rikkahub.data.memory.PiMemoryStore
import me.rerere.rikkahub.data.memory.buildPiMemoryTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.assembleContext
import me.rerere.rikkahub.data.model.assembleCharacterCardMessages
import me.rerere.rikkahub.data.model.assembleMainPrompt
import me.rerere.rikkahub.data.model.buildExampleMessages
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.plugin.PluginEventSink
import me.rerere.rikkahub.utils.RhLog
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.rikkahub.utils.SILENT_REPLY_MARKER
import java.util.Locale
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk

    /**
     * 可落库的检查点：模型调用结束 / 一批工具执行完时发出。
     * 与 Messages 的区别是频率——Messages 每个流式片段都会发，Checkpoint 只在一轮结束后发。
     */
    data class Checkpoint(
        val messages: List<UIMessage>
    ) : GenerationChunk
}

class GenerationHandler(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val memoryRepo: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val acpRuntime: AcpRuntime,
) {
    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 96,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        conversationId: Uuid? = null,
        generationType: me.rerere.rikkahub.data.model.GenerationType = me.rerere.rikkahub.data.model.GenerationType.NORMAL,
        maxTokensOverride: Int? = null,
        // 任务计时驱动（null = 未启用）：loop start/end resume/pause + 超预估/未开工/挂起提醒
        timerRuntime: TaskTimerRuntime? = null,
        // 用户上次发言时间（epoch ms），用于提醒「距用户上次发言多久」
        lastUserAtMsProvider: () -> Long? = { null },
        // 追加插话队列的取用口：每个 step 边界（上一轮输出结束 / 一批工具执行完）调用一次。
        // 返回非空则把消息追加到 messages 末尾并推给 UI，模型在下一 step 就能看到。
        interjectionProvider: (suspend () -> List<UIMessage>)? = null,
        // 生成中到达的后台任务结果：下个 step 边界追加；隐藏 id，不落库、不在 UI 显示
        jobNoticeProvider: (suspend () -> List<UIMessage>)? = null,
        // 插件注入的消息：下个 step 边界追加（persist/ephemeral/hidden 由注解控制显示与模型可见性）
        pluginInjectProvider: (suspend () -> List<UIMessage>)? = null,
        // 只发给模型的上下文提醒（不落库、不在 UI 显示）
        contextNudge: String? = null,
        // 插件贡献的系统提示片段（生成开始时由 ChatService 快照传入）
        pluginPromptSections: List<String> = emptyList(),
        // 插件事件出口（按助手 enabledPlugins 过滤，异步派发）
        pluginEvents: PluginEventSink? = null,
    ): Flow<GenerationChunk> = flow {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)

        var messages: List<UIMessage> = messages

        fun emitPluginEvent(event: String, extra: JsonObject = JsonObject(emptyMap())) {
            val sink = pluginEvents ?: return
            runCatching {
                sink.emit(event, buildJsonObject {
                    if (conversationId != null) put("conversationId", conversationId.toString()) else put("conversationId", JsonNull)
                    put("assistantId", assistant.id.toString())
                    extra.forEach { (key, value) -> put(key, value) }
                })
            }.onFailure { Log.w(TAG, "plugin event $event failed: ${it.message}") }
        }
        var generationError: String? = null

    fun describeTool(name: String): String = when {
        name.startsWith("execute_python") -> "🔧 Python → 正在执行代码..."
        name.startsWith("execute_command") -> "🔧 Shell → 正在执行命令..."
        name == "file" -> "🔧 文件 → 正在操作..."
        name.startsWith("database_") -> "🔧 数据库 → 正在查询..."
        name.startsWith("search_web") || name.startsWith("scrape_") -> "🔧 搜索 → 正在搜索..."
        name.startsWith("use_skill") -> "🔧 知识 → 正在读取..."
        name.startsWith("clipboard") -> "🔧 剪贴板 → 正在操作..."
        name.startsWith("get_time") -> "🔧 时间 → 获取中..."
        name.startsWith("text_to_speech") -> "🔧 语音 → 正在朗读..."
        name.startsWith("present_file") -> "🔧 文件 → 正在发送..."
        name.startsWith("eval_javascript") -> "🔧 JS → 正在执行..."
        name == "codemode" -> "🔧 脚本 → 正在按序调用工具..."
        name.startsWith("memory_") -> "🔧 记忆 → 正在处理..."
        name.startsWith("env_") -> "🔧 环境 → 正在执行..."
        name.startsWith("plugin__") -> "🔧 插件 → 正在执行..."
            else -> "🔧 $name → 正在处理..."
    }

    /**
     * 缓存 system prompt（循环不变，避免每步重建 PromptContext + tool.systemPrompt）
     */
    suspend fun buildCachedSystemPrompt(
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        memories: List<AssistantMemory>,
        conversationSystemPrompt: String?,
        tools: List<Tool>,
        model: Model,
        context: android.content.Context,
        conversationRepo: me.rerere.rikkahub.data.repository.ConversationRepository,
        pluginPromptSections: List<String> = emptyList(),
    ): List<UIMessage> {
        // ── 酒馆模式前置分支 ──
        // 角色卡字段 / 示例对话 / 主提示词全部交给 PromptAssembler 按预设装配。
        // 这里只保留「工具 system prompt + 用户上下文」：工具是 rikkahub 自身能力，不能丢；
        // 其余若在这里也拼一份，就会和装配器双重注入。
        if (me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)) {
            val tavernText = buildString {
                tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(model, messages))
                }
                pluginPromptSections.forEach { section ->
                    appendLine()
                    append(section)
                }
                val userContext = buildUserContext(memories, assistant, settings)
                if (userContext.isNotBlank()) {
                    appendLine()
                    append(userContext)
                }
            }.trim()
            return if (tavernText.isBlank()) emptyList() else listOf(UIMessage.system(prompt = tavernText))
        }

        val activePersona = settings.personas
            .find { it.id == settings.activePersonaId }
            ?.takeIf { it.enabled && (it.lockedCharacterIds.isEmpty() || assistant.id in it.lockedCharacterIds) }
        val personaDesc = activePersona?.description?.takeIf { it.isNotBlank() } ?: ""
        // 官方：人设只在 IN_PROMPT 位置通过 {{persona}} 嵌入系统提示词，其余位置由独立消息注入
        val personaDescForPrompt = if (activePersona?.position == me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT) {
            personaDesc
        } else {
            ""
        }
        val userName = settings.displaySetting.userNickname.ifBlank { "User" }

        // 官方 Chat Completion 结构：默认模板的角色卡拆成独立消息（主提示 + 角色卡字段）
        // 默认模板（空 或 与内置默认完全一致）才按官方拆分；contextTemplate 无 UI 入口，
        // 默认值就是内置模板文本，因此绝大多数角色卡都走官方拆分
        val useOfficialSplit = assistant.tavernData != null &&
            (assistant.contextTemplate.isBlank() ||
                assistant.contextTemplate.trim() == me.rerere.rikkahub.data.model.DEFAULT_CONTEXT_TEMPLATE)
        val conversationOverride = assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()

        val mainIdentity = if (conversationOverride) {
            conversationSystemPrompt
        } else if (useOfficialSplit) {
            // 官方默认 Main Prompt：角色卡没有 system_prompt 时必须明确"下一句由角色回复"，
            // 否则模型只能靠内容猜角色——/sendas 等插入助手消息后会把角色认反
            assistant.assembleMainPrompt().ifBlank {
                "Write ${assistant.name}'s next reply in a fictional chat between ${assistant.name} and $userName."
            }
        } else if (assistant.tavernData != null) {
            assistant.assembleContext(userName = userName, personaDesc = personaDescForPrompt)
        } else {
            assistant.systemPrompt
        }

        val assemblerContext = me.rerere.rikkahub.data.ai.prompts.PromptContext(
            identitySection = mainIdentity,
            // 角色卡（tavernData）里塞 agent 行为准则会污染人设，只给普通助手加
            leadInInstructions = if (assistant.tavernData == null) buildAgentGuidelines() else "",
            workspaceDescription = "Working directory: ${context.filesDir?.absolutePath ?: "."}",
            extraInstructions = buildString {
                if (assistant.enableRecentChatsReference) {
                    appendLine()
                    append(buildRecentChatsPrompt(assistant, conversationRepo))
                }

                appendLine()
                val memNs = me.rerere.rikkahub.data.files.MemoryNamespace.resolve(context, assistant)
                val memDir = me.rerere.rikkahub.data.files.MemoryNamespace.dirPath(context, memNs)
                appendLine("<long_term_memory>")
                appendLine("你的长期记忆命名空间是「$memNs」，目录 $memDir（不存在会自动建）。")
                appendLine("- 要记住或回忆跨会话的事时，先 use_skill(name='memory') 读手册 —— 它会按这张卡的用途教你怎么记。")
                appendLine("- 本卡若不需要长期记忆，忽略本段。")
                val core = readCoreMemory(memDir, CORE_MEMORY_CAP)
                if (core != null) {
                    appendLine()
                    appendLine("### 常驻核心记忆（${core.first}，超 $CORE_MEMORY_CAP 字符则中段截断）")
                    appendLine(core.second)
                }
                val listing = buildMemoryListing(memDir, core?.first)
                if (listing.isNotBlank()) {
                    appendLine()
                    appendLine("### 记忆文件清单（正文未注入；要看就用 file read 带 offset/limit，别整篇读）")
                    append(listing)
                }
                append("</long_term_memory>")
                appendLine()
                if (assistant.enableMemory) {
                    val store = PiMemoryStore(PiMemoryPaths.dir(context, assistant))
                    PiMemoryMigration.migrateIfNeeded(store, memoryRepo, assistant)
                    val block = PiMemoryContext.injectedBlock(store, PiMemorySnapshot.get(store))
                    if (block.isNotBlank()) {
                        appendLine()
                        append(block)
                        appendLine()
                    }
                }
                appendLine("If you have nothing to say this turn, output exactly $SILENT_REPLY_MARKER and nothing else. It will be dropped before display and history.")
            },
            constraints = emptyList(),
        )
        val system = me.rerere.rikkahub.data.ai.prompts.SystemPromptAssembler.assemble(assemblerContext)
        val mainText = buildString {
            append(system)
            tools.forEach { tool ->
                appendLine()
                append(tool.systemPrompt(model, messages))
            }
            pluginPromptSections.forEach { section ->
                appendLine()
                append(section)
            }
        }
        return buildList {
            if (mainText.isNotBlank()) {
                add(UIMessage.system(prompt = mainText))
            }
            // 官方拆分：角色卡字段独立消息（charDescription/charPersonality/scenario，世界书 before/after char 锚点）
            if (useOfficialSplit && !conversationOverride) {
                addAll(assistant.assembleCharacterCardMessages())
            }
        }
    }

    // ── 预构建：tools + systemPrompt（循环不变，移到外面）──
    val toolsInternal = buildList {
        Log.i(TAG, "generateInternal: build tools($assistant)")
        if (assistant?.enableMemory == true) {
            val store = PiMemoryStore(PiMemoryPaths.dir(context, assistant))
            buildPiMemoryTools(
                store = store,
                sessionTag = conversationId?.toString()?.take(8) ?: "phone",
            ).let(this::addAll)
        }
        addAll(tools)
    }
    // ── 酒馆模式下**不发送工具**（2026-09-20 实测定性）──
    // 酒馆卡（角色卡）是**假设没有工具**的：预设不会告诉模型“有工具可用”，
    // 而一旦把工具定义发过去，模型很容易去调它们，进而掉进工具调用循环
    // （totalStepsLimit 默认 96 → 每轮重发整个 prompt + 重跑装配）。
    // 实测症状：“思维链跑完、准备输出时就卡着几分钟不动”，日志里能看到
    //   delta: {"tool_calls":[{"function":{"arguments":" Exception"}}]}
    // —— 模型在瞎调工具。
    // 注意：工具**执行**仍走 toolsInternal，不受影响；需要工具的场景请关掉该助手的酒馆模式。
    val sentTools = if (me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)) {
        emptyList()
    } else {
        toolsInternal
    }
    val statusTrackedTools = sentTools.map { tool ->
        if (tool.name == "ask_user") tool else tool.copy(
            execute = { args ->
                processingStatus.value = describeTool(tool.name)
                try {
                    val result = tool.execute(args)
                    processingStatus.value = null
                    result
                } catch (e: Exception) {
                    processingStatus.value = null
                    throw e
                }
            }
        )
    }
    // ── 预构建：system 消息列表（循环不变，移到外面）──
    val prebuiltSystemMessages = buildCachedSystemPrompt(assistant, settings, messages, memories ?: emptyList(), conversationSystemPrompt, tools, model, context, conversationRepo, pluginPromptSections)

    // 追加插话：把队列里的消息追加到 messages 末尾并推给 UI。返回 true 表示注入成功
    val injectQueuedMessages: suspend () -> Boolean = inject@{
        val injected = interjectionProvider?.invoke().orEmpty() +
            jobNoticeProvider?.invoke().orEmpty() +
            pluginInjectProvider?.invoke().orEmpty()
        if (injected.isEmpty()) return@inject false
        Log.i(TAG, "streamText: inject ${injected.size} queued/notice message(s)")
        messages = messages + injected
        emit(GenerationChunk.Messages(messages))
        emit(GenerationChunk.Checkpoint(messages))
        true
    }

    // 跨 step 的重复调用护栏：同一个 (toolName, input) 在一次生成里重复执行不会带来新信息
    val turnCallCounts = HashMap<String, Int>()
    var repeatedCallWarnings = 0

    // 长任务「催汇报」：连续多步不给正文时提醒一次，再犯就收掉
    val progressTracker = ProgressTracker()
    // 本步要注入的提醒（只进发送视图，不落库）
    var stepNudge: String? = null

    RhLog.i("gen", conversationId, "loop start: maxSteps=$maxSteps model=${model.id} msgs=${messages.size}")
    runCatching { timerRuntime?.onLoopStart() }
    emitPluginEvent("generation.start")
    try {
    for (stepIndex in 0 until maxSteps) {
            emitPluginEvent("step.start", buildJsonObject { put("stepIndex", stepIndex) })
            try {
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")
            RhLog.i("gen", conversationId, "step #$stepIndex start")

            // 催汇报：步数或时间超限时注入一次提醒；提醒后仍无正文则结束本轮
            val nudgeParts = mutableListOf<String>()
            when (progressTracker.tick()) {
                ProgressTracker.Action.REMIND -> {
                    val base = progressTracker.takeReminderText().orEmpty()
                    val decorated = runCatching {
                        timerRuntime?.decorateReminder(base, lastUserAtMsProvider())
                    }.getOrNull() ?: base
                    nudgeParts += decorated
                    Log.w(TAG, "Guardrail: no visible text for a long while at step #$stepIndex, reminding")
                }
                ProgressTracker.Action.NONE -> Unit
            }
            runCatching { timerRuntime?.stepNudge(stepIndex, lastUserAtMsProvider()) }
                .getOrNull()?.takeIf { it.isNotBlank() }
                ?.let { nudgeParts += it }
            stepNudge = nudgeParts.takeIf { it.isNotEmpty() }?.joinToString("\n")

            // 插话检查点：上一 step 的输出 / 工具执行都结束了，先把用户排队的话插进来
            injectQueuedMessages()

            // Check if we have tool calls ready to continue after user interaction.
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            val toolsToProcess: List<UIMessagePart.Tool>

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                val visibleTextBefore = messages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }?.visibleTextLength() ?: 0
                generateInternal(
                    assistant = assistant,
                    settings = settings,
                    messages = messages,
                    onUpdateMessages = { updated ->
                        // ACP 的 ref 标签只给模型看，UI/落库必须用无标签视图
                        val display = AcpAdapter.stripAcpTags(updated)
                        messages = display.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            conversationId = conversationId,
                            workspaceCwd = workspaceCwd,
                        )
                        emit(
                            GenerationChunk.Messages(
                                messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings,
                                    conversationId = conversationId,
                                    workspaceCwd = workspaceCwd,
                                )
                            )
                        )
                    },
                    transformers = inputTransformers,
                    model = model,
                    providerImpl = providerImpl,
                    provider = provider,
                    tools = statusTrackedTools,
                    memories = memories ?: emptyList(),
                    stream = assistant.streamOutput,
                    processingStatus = processingStatus,
                    conversationSystemPrompt = conversationSystemPrompt,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    prebuiltSystemMessages = prebuiltSystemMessages,
                    workspaceCwd = workspaceCwd,
                    conversationId = conversationId,
                    generationType = generationType,
                    maxTokensOverride = maxTokensOverride,
                    contextNudge = stepNudge ?: contextNudge,
                    pluginPromptSections = pluginPromptSections,
                )

                // 本步是否产出了可见正文（非思考、非工具）。
                // 注意 assistant 消息是跨 step 累积在同一条上的，所以要算增量。
                val visibleTextAfter = messages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }?.visibleTextLength() ?: 0
                progressTracker.onStepFinished(visibleTextAfter > visibleTextBefore)
                messages = messages.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                    conversationId = conversationId,
                    workspaceCwd = workspaceCwd,
                )
                messages = messages.onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                    conversationId = conversationId,
                    workspaceCwd = workspaceCwd,
                )
                messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                    finishedAt = Clock.System.now()
                        .toLocalDateTime(TimeZone.currentSystemDefault())
                )
                emit(GenerationChunk.Messages(messages))
                emit(GenerationChunk.Checkpoint(messages))

                val tools = messages.last().getTools().filter { !it.isExecuted }
                if (tools.isEmpty()) {
                    // 没有工具调用 = 本轮回答写完了。用户若在这期间插了话，先插进来再继续
                    if (injectQueuedMessages()) continue
                    // no tool calls, break
                    RhLog.i("gen", conversationId, "loop end: no tool calls at step #$stepIndex (normal finish)")
                    break
                }

                // 1. Deduplicate tools: same (toolName, input) only execute once
                val seenTools = mutableSetOf<Pair<String, String>>()
                val uniqueTools = tools.filter { tool ->
                    val key = tool.toolName to tool.input
                    if (key in seenTools) {
                        Log.w(TAG, "Deduplicated duplicate tool call: ${tool.toolName}")
                        false
                    } else {
                        seenTools.add(key)
                        true
                    }
                }

                // Check for tools that need approval
                var hasPendingApproval = false
                val updatedTools = uniqueTools.map { tool ->
                    val toolDef = statusTrackedTools.find { it.name == tool.toolName }
                    when {
                        // Tool needs approval and state is Auto -> set to Pending
                        toolDef?.needsApproval(tool.inputAsJson()) == true && tool.approvalState is ToolApprovalState.Auto -> {
                            hasPendingApproval = true
                            tool.copy(approvalState = ToolApprovalState.Pending)
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                }

                // If any tools were updated to Pending, update the message and break
                if (updatedTools != uniqueTools) {
                    val lastMessage = messages.last()
                    val updatedParts = lastMessage.parts.map { part ->
                        if (part is UIMessagePart.Tool) {
                            updatedTools.find { it.toolCallId == part.toolCallId } ?: part
                        } else {
                            part
                        }
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                    emit(GenerationChunk.Messages(messages))
                    emit(GenerationChunk.Checkpoint(messages))
                }

                // 3. Guardrail: same tool called N+ times in one batch → break
                if (!hasPendingApproval) {
                    val toolNameCount = updatedTools.groupingBy { it.toolName }.eachCount()
                    val looped = toolNameCount.entries.find { it.value >= assistant.toolRecurringLimit }
                    if (looped != null) {
                        Log.w(TAG, "Guardrail: ${looped.key} called ${looped.value} times in one batch, breaking")
                        RhLog.w("gen", conversationId, "loop end: tool ${looped.key} x${looped.value} in one batch at step #$stepIndex")
                        // 人工插话优先于护栏：插进来就继续，不直接断
                        if (injectQueuedMessages()) continue
                        break
                    }
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    Log.i(TAG, "generateText: waiting for tool approval")
                    RhLog.i("gen", conversationId, "loop end: waiting tool approval at step #$stepIndex")
                    break
                }

                toolsToProcess = updatedTools
            } else {
                // Resuming after user interaction - use the resumable tools directly.
                Log.i(TAG, "generateText: resuming with ${pendingTools.size} resumable tools")
                toolsToProcess = messages.last().getTools().filter { it.canResumeExecution }
            }

            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()

            // 跨 step 重复调用检测：第 4 次起不再真正执行，只回一段护栏提示
            fun toolSignature(tool: UIMessagePart.Tool) = tool.toolName + "::" + tool.input
            val repeatedSigs = mutableSetOf<String>()
            toolsToProcess.forEach { tool ->
                val sig = toolSignature(tool)
                val seen = (turnCallCounts[sig] ?: 0) + 1
                turnCallCounts[sig] = seen
                if (seen > 3) repeatedSigs += sig
            }
            val runnableTools = toolsToProcess.filter { toolSignature(it) !in repeatedSigs }
                .filter { !isExpensiveRootFindCall(it, json) }
            val blockedTools = toolsToProcess.filter { toolSignature(it) in repeatedSigs }
            // 全盘 find 护栏：不执行，只回 fd/rg 用法提示（真正执行前的每一轮都有效）
            val guardedTools = toolsToProcess.filter { isExpensiveRootFindCall(it, json) }
            RhLog.i("tool", conversationId, "step #$stepIndex batch=${toolsToProcess.size} run=${runnableTools.size} blocked=${blockedTools.size} guarded=${guardedTools.size}")
            if (guardedTools.isNotEmpty()) {
                Log.w(TAG, "Guardrail: blocked ${guardedTools.size} expensive root find(s) in step #$stepIndex")
            }
            if (blockedTools.isNotEmpty()) {
                Log.w(TAG, "Guardrail: blocked ${blockedTools.size} repeated tool call(s) in step #$stepIndex")
            }

            val isParallel = assistant.enableParallelToolExecution && runnableTools.size > 1

            suspend fun runRunnableTool(tool: UIMessagePart.Tool): Result<UIMessagePart.Tool> {
                val t0 = System.currentTimeMillis()
                emitPluginEvent("tool.before", buildJsonObject {
                    put("stepIndex", stepIndex)
                    put("toolName", tool.toolName)
                    put("toolCallId", tool.toolCallId)
                    put("inputPreview", tool.input.take(2048))
                })
                val result = runCatching {
                    kotlinx.coroutines.withTimeout(assistant.toolExecTimeout * 1000L) {
                        executeToolCall(tool, toolsInternal, json)
                    }
                }
                val err = result.exceptionOrNull()
                emitPluginEvent("tool.after", buildJsonObject {
                    put("stepIndex", stepIndex)
                    put("toolName", tool.toolName)
                    put("toolCallId", tool.toolCallId)
                    put("ok", result.isSuccess)
                    put("durationMs", System.currentTimeMillis() - t0)
                    if (err != null) put("error", err.message ?: err.javaClass.simpleName)
                })
                return result
            }

            if (isParallel) {
                // 并行执行所有工具
                coroutineScope {
                    val deferreds = runnableTools.map { tool ->
                        async {
                            tool to runRunnableTool(tool)
                        }
                    }
                    deferreds.forEach { deferred ->
                        val (tool, result) = deferred.await()
                        addToolResult(executedTools, tool, result, json)
                    }
                }
            } else {
                // 顺序执行（原版行为）
                runnableTools.forEach { tool ->
                    val t0 = System.currentTimeMillis()
                    val result = runRunnableTool(tool)
                    RhLog.i("tool", conversationId, "step #$stepIndex ${tool.toolName} ${System.currentTimeMillis()-t0}ms ok=${result.isSuccess}")
                    addToolResult(executedTools, tool, result, json)
                }
            }

            // 全盘 find 被拦：回一段用法提示，不执行命令
            guardedTools.forEach { tool ->
                executedTools += tool.copy(
                    output = listOf(UIMessagePart.Text(BashGuard.GUARD_MESSAGE))
                )
            }

            // 被护栏拦下的调用给模型一个明确提示，避免它继续原地重试
            blockedTools.forEach { tool ->
                executedTools += tool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            "[系统护栏] 同一个工具调用在本轮已经执行超过 3 次，结果不会变。停止重复检查，基于已有信息直接回答或汇报。"
                        )
                    )
                )
            }

            // 单轮总预算：一批并行工具即使每个都合规，合计也不能超过 16K tokens
            val budgetedTools = ToolOutputBudget.enforceTurnBudget(executedTools)
            if (budgetedTools.isEmpty()) {
                // No results to add (all tools were pending)
                RhLog.w("gen", conversationId, "loop end: budgetedTools empty at step #$stepIndex")
                break
            }

            // Update last message with executed tools (NOT create TOOL message)
            val lastMessage = messages.last()
            val updatedParts = lastMessage.parts.map { part ->
                if (part is UIMessagePart.Tool) {
                    budgetedTools.find { it.toolCallId == part.toolCallId } ?: part
                } else part
            }
            messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
            val displayMessages = messages.transforms(
                transformers = outputTransformers,
                context = context,
                model = model,
                assistant = assistant,
                settings = settings,
                conversationId = conversationId,
                workspaceCwd = workspaceCwd,
            )
            emit(GenerationChunk.Messages(displayMessages))
            emit(GenerationChunk.Checkpoint(displayMessages))

            // 连续两轮都只剩重复调用 → 直接收掉，别让一个 turn 无限空转
            if (blockedTools.isNotEmpty()) {
                repeatedCallWarnings++
                if (repeatedCallWarnings >= 2) {
                    Log.w(TAG, "Guardrail: repeated identical tool calls twice in a row, stopping turn")
                    RhLog.w("gen", conversationId, "loop end: repeated identical calls at step #$stepIndex")
                    break
                }
            } else if (guardedTools.isNotEmpty()) {
                // 连续几轮都在被全盘 find 挡回来 → 收掉本轮，别继续空转
                repeatedCallWarnings++
                if (repeatedCallWarnings >= 3) {
                    Log.w(TAG, "Guardrail: still issuing expensive root find, stopping turn")
                    RhLog.w("gen", conversationId, "loop end: expensive root find guard at step #$stepIndex")
                    break
                }
            } else {
                repeatedCallWarnings = 0
            }

            if ((stepIndex + 1) % 8 == 0) {
                Log.i(
                    TAG,
                    "streamText: step #${stepIndex + 1} done, messages=${messages.size}, " +
                        "noTextSteps=${progressTracker.idleSteps()}",
                )
            }
            } finally {
                emitPluginEvent("step.end", buildJsonObject { put("stepIndex", stepIndex) })
            }
        }
        RhLog.i("gen", conversationId, "loop finished normally (for exhausted or break)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            generationError = e.message ?: "cancelled"
            RhLog.w("gen", conversationId, "loop CANCELLED: ${e.message ?: e.javaClass.simpleName}")
            throw e
        } catch (e: Throwable) {
            generationError = e.message ?: e.javaClass.simpleName
            RhLog.e("gen", conversationId, "loop ERROR: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            runCatching { timerRuntime?.onLoopEnd() }
            emitPluginEvent("generation.end", buildJsonObject {
                put("ok", generationError == null)
                if (generationError != null) put("error", generationError)
            })
        }

    }.flowOn(Dispatchers.IO)

    private suspend fun generateInternal(
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        memories: List<AssistantMemory>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        prebuiltSystemMessages: List<UIMessage> = emptyList(),
        workspaceCwd: String? = null,
        conversationId: Uuid? = null,
        generationType: me.rerere.rikkahub.data.model.GenerationType = me.rerere.rikkahub.data.model.GenerationType.NORMAL,
        maxTokensOverride: Int? = null,
        contextNudge: String? = null,
        pluginPromptSections: List<String> = emptyList(),
    ) {
        // ACP 管线：refs → prune → hide calls → nudge → emergency → render
        val acpConfig = settings.toAcpConfig()
        val acpResult = conversationId?.let { acpRuntime.process(it, messages, acpConfig) }
        // 插件声明 modelVisible=false 的展示消息：留在会话/UI，但不发给模型
        val safeChat = (acpResult?.messages ?: messages).filterNot { msg ->
            msg.annotations.any { it is me.rerere.ai.ui.UIMessageAnnotation.PluginHiddenFromModel }
        }
        val effectiveNudge = AcpRuntime.nudgeText(acpResult?.nudge, acpResult?.terminalEscape) ?: contextNudge
        val limitedChat = safeChat.limitContext(assistant.contextMessageLimit)
        val internalMessages = buildList {
            val fallbackSystem = buildString {
                // ── s10: 使用 SystemPromptAssembler 替代硬编码 ──
                val assemblerContext = me.rerere.rikkahub.data.ai.prompts.PromptContext(
                identitySection = buildString {
                    val effectiveSystemPrompt =
                        if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                            conversationSystemPrompt
                        } else {
                            val fallbackPersona = settings.personas
                                .find { it.id == settings.activePersonaId }
                                ?.takeIf { it.enabled && (it.lockedCharacterIds.isEmpty() || assistant.id in it.lockedCharacterIds) }
                            val fallbackPersonaDesc = fallbackPersona?.description?.takeIf { it.isNotBlank() } ?: ""
                            val fallbackPersonaForPrompt =
                                if (fallbackPersona?.position == me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT) {
                                    fallbackPersonaDesc
                                } else {
                                    ""
                                }
                            if (assistant.tavernData != null) {
                                assistant.assembleContext(
                                    userName = settings.displaySetting.userNickname.ifBlank { "User" },
                                    personaDesc = fallbackPersonaForPrompt,
                                )
                            } else {
                                assistant.systemPrompt
                            }
                        }
                    append(effectiveSystemPrompt)
                },
                leadInInstructions = if (assistant.tavernData == null) buildAgentGuidelines() else "",
                workspaceDescription = "Working directory: ${context.filesDir?.absolutePath ?: "."}",
                extraInstructions = buildString {
                    if (assistant.enableRecentChatsReference) {
                        appendLine()
                        append(buildRecentChatsPrompt(assistant, conversationRepo))
                    }
                    appendLine()
                    appendLine("If you have nothing to say this turn, output exactly $SILENT_REPLY_MARKER and nothing else. It will be dropped before display and history.")
                },
                constraints = emptyList(),
            )
            val system = me.rerere.rikkahub.data.ai.prompts.SystemPromptAssembler.assemble(assemblerContext)

            // ── 工具prompt（追加在 assembler 结果之后）──
            append(system)
            tools.forEach { tool ->
                appendLine()
                append(tool.systemPrompt(model, messages))
            }
            pluginPromptSections.forEach { section ->
                appendLine()
                append(section)
            }
            }
            if (prebuiltSystemMessages.isNotEmpty()) {
                addAll(prebuiltSystemMessages)
            } else if (me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)) {
                // 酒馆模式：角色上下文由装配器产出，此处只放工具 prompt
                val toolOnly = buildString {
                    tools.forEach { tool ->
                        appendLine()
                        append(tool.systemPrompt(model, messages))
                    }
                }.trim()
                if (toolOnly.isNotBlank()) add(UIMessage.system(prompt = toolOnly))
            } else if (fallbackSystem.isNotBlank()) {
                add(UIMessage.system(prompt = fallbackSystem))
            }

            // ── 官方 mes_example：作为示例消息注入（story string 之后、聊天历史之前）──
            // 酒馆模式不在这里加：示例对话是预设的 dialogueExamples 骨架块，由装配器按预设位置产出
            if (assistant.tavernData != null &&
                !me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)
            ) {
                addAll(
                    assistant.buildExampleMessages(
                        userName = settings.displaySetting.userNickname.ifBlank { "User" }
                    )
                )
            }

            // ── s10: getUserContext — 用户上下文通过 <system-reminder> UserMessage 注入 ──
            // 对标 Claude Code context.ts → prependUserContext()
            // getUserContext 返回 { claudeMd, currentDate }，此处映射为 memories + currentDate
            // 酒馆模式改走系统消息（见 buildCachedSystemPrompt）：否则它会混进对话历史，把注入深度算歪
            if (!me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)) {
                val userContext = buildUserContext(memories, assistant, settings)
                if (userContext.isNotBlank()) {
                    add(UIMessage.user(prompt = userContext))
                }
            }

            addAll(limitedChat.withMessageNames())
            // 上下文提醒只进发送视图，不落到消息列表/UI
            if (!effectiveNudge.isNullOrBlank()) {
                add(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(wrapSystemUpdate(effectiveNudge)))))
            }
        }.let { base ->
            val persona = settings.personas.find { it.id == settings.activePersonaId }
            // 酒馆模式下人设完全交给 PromptAssembler（预设的 personaDescription 骨架块，兜底见装配器）——
            // 这里再插一次会落在错误位置：SYSTEM 角色会被装配器当系统消息过滤掉，非 SYSTEM 角色会混进对话历史
            if (persona != null && persona.enabled && persona.description.isNotBlank() &&
                (persona.lockedCharacterIds.isEmpty() || assistant.id in persona.lockedCharacterIds) &&
                !me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)
            ) {
                val personaText = "[User Persona]\n${persona.description}"
                when (persona.position) {
                    me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT -> {
                        // 官方拆分路径（主提示词不含人设）才注入独立 SYSTEM 消息；
                        // 自定义上下文模板已通过 {{persona}} 嵌入时不重复注入
                        val template = assistant.contextTemplate.ifBlank { me.rerere.rikkahub.data.model.DEFAULT_CONTEXT_TEMPLATE }
                        val useOfficialSplit = assistant.tavernData != null &&
                            (assistant.contextTemplate.isBlank() ||
                                assistant.contextTemplate.trim() == me.rerere.rikkahub.data.model.DEFAULT_CONTEXT_TEMPLATE)
                        val conversationOverride =
                            assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()
                        val embedded = assistant.tavernData != null && !useOfficialSplit && !conversationOverride &&
                            template.contains("{{persona}}")
                        if (!embedded) {
                            // 官方顺序（promptManagerDefaultPromptOrder）：人设位于 before_char 世界书之后、角色卡字段之前
                            val cardStart = base.indexOfFirst { msg ->
                                msg.annotations.any { it is me.rerere.ai.ui.UIMessageAnnotation.CharacterCardData }
                            }
                            val idx = if (cardStart >= 0) cardStart
                            else (base.indexOfLast { it.role == MessageRole.SYSTEM } + 1).coerceAtLeast(0)
                            base.take(idx) + UIMessage.system(personaText) + base.drop(idx)
                        } else {
                            base
                        }
                    }

                    me.rerere.rikkahub.data.model.PersonaInjectionPosition.AT_DEPTH -> {
                        val depth = persona.depth.coerceAtLeast(0)
                        val idx = findSafeInsertIndex(
                            base,
                            (base.size - minOf(depth, limitedChat.size))
                                .coerceIn(base.size - limitedChat.size, base.size),
                        )
                        val personaMsg = when (persona.role) {
                            MessageRole.ASSISTANT -> UIMessage.assistant(personaText)
                            MessageRole.USER -> UIMessage.user(personaText)
                            else -> UIMessage.system(personaText)
                        }
                        base.take(idx) + personaMsg + base.drop(idx)
                    }

                    else -> base
                }
            } else {
                base
            }
        }.transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            conversationId = conversationId,
            generationType = generationType,
            chatUserMessageCount = messages.count { it.role == MessageRole.USER },
            chatMessageCount = limitedChat.size,
        )

        var messages: List<UIMessage> = messages
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = maxTokensOverride ?: assistant.maxTokens,
            tools = tools,
            // 注：2.10.13 曾在这里「酒馆模式强制 ReasoningLevel.OFF」，实测是错的，已回退：
            // opencode.ai 落到 ChatCompletionsAPI 的 else 分支，AUTO → 不发任何参数，
            // 而 OFF 被硬转成 reasoning_effort="low"。直测那个网关：
            //   不发参数→reasoning 17 字（最少）；none→115；low→110；thinking.type=disabled→95；enable_thinking=false→98
            // 即这个模型的原生推理关不掉，而且发"关闭"参数反而让它想得更多。保持原样最好。
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            }
        )
        if (stream) {
            // 诊断：确认装配结果真的进了请求（transforms() 的返回值到 streamText 之间只剩这几行）
            run {
                val sysCount = internalMessages.count { it.role == MessageRole.SYSTEM }
                val chars = internalMessages.sumOf { m ->
                    m.parts.sumOf { p ->
                        if (p is me.rerere.ai.ui.UIMessagePart.Text) p.text.length else 0
                    }
                }
                // 标记计数：直接看发出去的 prompt 里还剩什么
                //   · {{setvar / {{getvar / {{// 残留 → 宏没展开
                //   · <think_rules> / <draft_notes> 缺失 → COT 指令没进去
                val joined = internalMessages.joinToString("\n") { m ->
                    m.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().joinToString("") { it.text }
                }
                val markers = listOf(
                    "{{setvar", "{{getvar", "{{//", "{{user}}", "{{char}}",
                    "<think_rules>", "<draft_notes>", "COT-pov", "COT-storycheck", "think_rules",
                )
                val counts = markers.joinToString(" ") { mk ->
                    var n = 0; var i = joined.indexOf(mk)
                    while (i >= 0) { n++; i = joined.indexOf(mk, i + mk.length) }
                    mk + "=" + n
                }
                android.util.Log.i(
                    "TavernDiag",
                    "发送前: internalMessages=" + internalMessages.size +
                        " 其中system=" + sysCount + " 总字符=" + chars,
                )
                android.util.Log.i("TavernDiag", "发送前标记: " + counts)

                // 把真正发出去的 prompt 原样落盘 —— 出问题时直接读，不再靠推理
                // ⚠️ 只在酒馆模式下落盘：否则沈墨这类普通会话的每次生成都会把它覆盖掉
                // （踩过：读出来的 dump 全是普通会话的内容，酒馆那次早就被冲了）。
                if (me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)) runCatching {
                    val body = internalMessages.joinToString("\n\n") { m ->
                        "===== role=" + m.role + " parts=" + m.parts.size + " =====\n" +
                            m.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                                .joinToString("\n") { it.text }
                    }
                    // ① 应用内目录（一定可写）
                    java.io.File(
                        context.filesDir.absolutePath + "/tavern-last-prompt.txt",
                    ).writeText(body)
                    // ② 外部产出目录（方便直接读）
                    runCatching {
                        val f = java.io.File(
                            "/storage/emulated/0/Documents/AgentWork/tavern-last-prompt.txt",
                        )
                        f.parentFile?.mkdirs()
                        f.writeText(body)
                    }
                }
            }
            // Streaming: retry once on transient error (429/5xx/timeout)
            val streamChunkHandler = StreamChunkHandler(model)
            try {
                providerImpl.streamText(
                    providerSetting = provider,
                    messages = internalMessages,
                    params = params
                ).collect {
                    messages = streamChunkHandler.handle(messages, it)
                    onUpdateMessages(messages)
                }
                // 诊断：生成结束，把**剥 <think> 之前**的原始文本落盘
                // 同样只在酒馆模式下落盘，避免被普通会话覆盖
                if (me.rerere.rikkahub.data.ai.prompts.PromptAssembler.isActive(assistant)) runCatching {
                    val raw = messages.filter { it.role == MessageRole.ASSISTANT }
                        .joinToString("\n=====\n") { m ->
                            m.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                                .joinToString("\n") { it.text }
                        }
                    java.io.File(
                        context.filesDir.absolutePath + "/tavern-last-output.txt",
                    ).writeText(raw)
                    runCatching {
                        java.io.File(
                            "/storage/emulated/0/Documents/AgentWork/tavern-last-output.txt",
                        ).writeText(raw)
                    }
                }
            } catch (e: Exception) {
                val msg = e.message ?: ""
                RhLog.w("stream", conversationId, "streamText failed: ${e.javaClass.simpleName}: ${e.message}")
                if (msg.contains("429 ") || msg.contains("5") || msg.contains("timeout") || msg.contains("reset")) {
                    Log.w(TAG, "streamText: retrying once after: ${e.message}")
                    providerImpl.streamText(
                        providerSetting = provider,
                        messages = internalMessages,
                        params = params
                    ).collect {
                        messages = streamChunkHandler.handle(messages, it)
                        onUpdateMessages(messages)
                    }
                } else {
                    throw e
                }
            }
        } else {
            val result = providerImpl.generateText(
                providerSetting = provider,
                messages = internalMessages,
                params = params,
            )
            messages = messages.handleTextGenerationResult(result = result, model = model)

            onUpdateMessages(messages)
        }
    }

    fun translateText(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        onStreamUpdate: ((String) -> Unit)? = null
    ): Flow<String> = flow {
        val model = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")

        val providerHandler = providerManager.getProviderByType(provider)

        if (!ModelRegistry.QWEN_MT.match(model.modelId)) {
            // Use regular translation with prompt
            val prompt = settings.translatePrompt.applyPlaceholders(
                "source_text" to sourceText,
                "target_lang" to targetLanguage.toString(),
            )

            var messages = listOf(UIMessage.user(prompt))
            var translatedText = ""
            val streamChunkHandler = StreamChunkHandler(model)

            providerHandler.streamText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                    customHeaders = model.customHeaders,
                ),
            ).collect { chunk ->
                messages = streamChunkHandler.handle(messages, chunk)
                translatedText = messages.lastOrNull()?.toText() ?: ""

                if (translatedText.isNotBlank()) {
                    onStreamUpdate?.invoke(translatedText)
                    emit(translatedText)
                }
            }
        } else {
            // Use Qwen MT model with special translation options
            val messages = listOf(UIMessage.user(sourceText))
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    temperature = 0.3f,
                    topP = 0.95f,
                    customHeaders = model.customHeaders,
                    customBody = listOf(
                        CustomBody(
                            key = "translation_options",
                            value = buildJsonObject {
                                put("source_lang", JsonPrimitive("auto"))
                                put(
                                    "target_lang",
                                    JsonPrimitive(targetLanguage.getDisplayLanguage(Locale.ENGLISH))
                                )
                            }
                        )
                    )
                ),
            )
            val translatedText = result.message.toText()

            if (translatedText.isNotBlank()) {
                onStreamUpdate?.invoke(translatedText)
                emit(translatedText)
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 单轮纯文本生成：给一段现成的 prompt，流式吐回文本。
     *
     * 给「选中文本 → 解释」这类一次性小请求用（无历史、无工具、无 transformer）。
     * 刻意与 translateText 分开写，避免动到既有翻译链路。
     */
    fun streamPromptText(
        settings: Settings,
        modelId: Uuid,
        prompt: String,
        reasoningBudget: Int = 0,
        onStreamUpdate: ((String) -> Unit)? = null,
    ): Flow<String> = flow {
        val model = settings.providers.findModelById(modelId)
            ?: error("Model not found: $modelId")
        val provider = model.findProvider(settings.providers)
            ?: error("Provider not found")

        val providerHandler = providerManager.getProviderByType(provider)
        val streamChunkHandler = StreamChunkHandler(model)

        var messages = listOf(UIMessage.user(prompt))
        var generatedText = ""

        providerHandler.streamText(
            providerSetting = provider,
            messages = messages,
            params = TextGenerationParams(
                model = model,
                reasoningLevel = ReasoningLevel.fromBudgetTokens(reasoningBudget),
                customHeaders = model.customHeaders,
            ),
        ).collect { chunk ->
            messages = streamChunkHandler.handle(messages, chunk)
            generatedText = messages.lastOrNull()?.toText() ?: ""

            if (generatedText.isNotBlank()) {
                onStreamUpdate?.invoke(generatedText)
                emit(generatedText)
            }
        }
    }.flowOn(Dispatchers.IO)
}

/**
 * 是否是大目录全盘 find（见 [BashGuard]）。只看参数里的 shell 命令，不看别的工具类型。
 */
private fun isExpensiveRootFindCall(tool: UIMessagePart.Tool, json: Json): Boolean {
    val argName = BashGuard.ARG_NAME[tool.toolName] ?: return false
    val command = runCatching {
        val obj = json.parseToJsonElement(tool.input.ifBlank { "{}" }) as? JsonObject
        (obj?.get(argName) as? JsonPrimitive)?.contentOrNull
    }.getOrNull().orEmpty()
    return command.isNotBlank() && BashGuard.isExpensiveRootFind(command)
}

/**
 * 执行单个工具调用（提取逻辑以避免并行/串行分支重复）
 */
private suspend fun executeToolCall(
    tool: UIMessagePart.Tool,
    toolsInternal: List<Tool>,
    json: kotlinx.serialization.json.Json,
): UIMessagePart.Tool {
    return when (tool.approvalState) {
        is ToolApprovalState.Denied -> {
            val reason = (tool.approvalState as ToolApprovalState.Denied).reason
            tool.copy(
                output = listOf(
                    UIMessagePart.Text(
                        json.encodeToString(
                            buildJsonObject {
                                put(
                                    "error",
                                    JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                )
                            }
                        )
                    )
                )
            )
        }

        is ToolApprovalState.Answered -> {
            val answer = (tool.approvalState as ToolApprovalState.Answered).answer
            tool.copy(
                output = listOf(UIMessagePart.Text(answer))
            )
        }

        is ToolApprovalState.Pending -> tool

        else -> {
            val toolDef = toolsInternal.find { it.name == tool.toolName }
                ?: error("Tool ${tool.toolName} not found")
            val args = runCatching {
                json.parseToJsonElement(tool.input.ifBlank { "{}" })
            }.getOrElse {
                error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}")
            }
            Log.i(TAG, "generateText: executing tool ${toolDef.name} with args: $args")

            val result = toolDef.execute(args)

            tool.copy(output = result)
        }
    }
}

/**
 * 将工具执行结果添加到列表中（处理成功和失败两种情况）
 */
private fun addToolResult(
    executedTools: ArrayList<UIMessagePart.Tool>,
    tool: UIMessagePart.Tool,
    result: Result<UIMessagePart.Tool>,
    json: kotlinx.serialization.json.Json,
) {
    result.onSuccess { executedTools.add(it) }
        .onFailure {
            // 完整堆栈只进 logcat；模型上下文里只留「错因 + 可执行提示」，
            // 否则一条失败就是几十行 vm 内部帧，既脏上下文又帮不上定位。
            android.util.Log.w(TAG, "tool ${tool.toolName} failed: ${it.message}", it)
            val detail = it.message?.trim().orEmpty()
                .ifBlank { it.javaClass.simpleName }
                .take(2000)
            executedTools.add(
                tool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            json.encodeToString(
                                buildJsonObject {
                                    put(
                                        "error",
                                        JsonPrimitive("[${it.javaClass.simpleName}] $detail")
                                    )
                                }
                            )
                        )
                    )
                )
            )
        }
}

/**
 * ── s10: getUserContext ──
 * 对标 Claude Code context.ts → getUserContext() → prependUserContext()
 *
 * CC 源码 (context.ts):
 *   getUserContext = memoize(async (): Promise<{claudeMd, currentDate}> => {
 *     const claudeMd = getClaudeMds(filterInjectedMemoryFiles(await getMemoryFiles()))
 *     return { ...(claudeMd && { claudeMd }), currentDate: "Today's date is ..." }
 *   })
 *
 * CC 源码 (api.ts → prependUserContext):
 *   createUserMessage({
 *     content: `<system-reminder>\nAs you answer the user's questions, you can use the following context:\n${
 *       Object.entries(context).map(([key, value]) => `# ${key}\n${value}`).join('\n')
 *     }\n\nIMPORTANT: this context may or may not be relevant...\n</system-reminder>\n`,
 *     isMeta: true,
 *   })
 *
 * 记忆：整轮对话缓存（memoize），仅当记忆列表变化时重建
 */
private var _lastUserContextKey: String? = null
private var _lastUserContext: String? = null

private fun buildUserContext(
    memories: List<AssistantMemory>,
    assistant: Assistant,
    settings: Settings,
): String {
    val contextMap = linkedMapOf<String, String>()

    // 原生 DB 记忆不再注入；长期记忆走 pi-memory 文件（MEMORY.md / daily / scratchpad）。

    // 对标 CC getUserContext: currentDate
    contextMap["currentDate"] = "Today's date is ${java.time.LocalDate.now()}."

    if (contextMap.isEmpty()) return ""

    // Memoize: 当 contextMap 内容不变时复用
    val key = contextMap.entries.joinToString("|") { "${it.key}=${it.value}" }
    if (key == _lastUserContextKey && _lastUserContext != null) {
        return _lastUserContext!!
    }

    val result = buildString {
        appendLine("<system-reminder>")
        appendLine("As you answer the user's questions, you can use the following context:")
        contextMap.forEach { (key, value) ->
            appendLine("# $key")
            appendLine(value)
        }
        appendLine()
        appendLine("IMPORTANT: this context may or may not be relevant to your tasks. You should not respond to this context unless it is highly relevant to your task.")
        append("</system-reminder>")
    }

    _lastUserContextKey = key
    _lastUserContext = result
    return result
}

/**
 * name= 注入：发送给模型前把消息自带的名字写入内容（对齐官方 names_behavior.DEFAULT），
 * 让 AI 明确知道这条消息是谁说的；本地保存与 UI 保持原始文本不变。
 *
 * 官方规则（openai.js:581-605）：sendas/群聊等 assistant 消息拼 "名字: " 前缀；
 * SYSTEM 角色（narrator，/sys /sysgen）不拼 —— 官方 narrator 消息带独立 name 字段但不进 content，
 * 否则会泄漏 "System: " 污染提示词。
 */
private fun List<UIMessage>.withMessageNames(): List<UIMessage> = map { message ->
    if (message.role == MessageRole.SYSTEM) return@map message
    val name = message.name?.takeIf { it.isNotBlank() } ?: return@map message
    val textIndex = message.parts.indexOfFirst { it is UIMessagePart.Text }
    if (textIndex >= 0) {
        val part = message.parts[textIndex] as UIMessagePart.Text
        message.copy(
            parts = message.parts.toMutableList().also { list ->
                list[textIndex] = part.copy(text = "$name: ${part.text}")
            }
        )
    } else {
        message.copy(parts = listOf(UIMessagePart.Text("$name: ")) + message.parts)
    }
}

/** 一条消息里可见正文的总长度（不含思考、工具、附件）。催汇报/退化判定用。 */
private fun UIMessage.visibleTextLength(): Int =
    parts.sumOf { part -> if (part is UIMessagePart.Text) part.text.length else 0 }

/** 常驻核心记忆的注入上限（字符）。超出则保留首尾、中段截断，细节靠 file read offset/limit 取。 */
private const val CORE_MEMORY_CAP = 12000

/** 清单最多列多少个记忆文件（再多就只给一行「另有 N 个」）。 */
private const val MEMORY_LISTING_MAX = 60

/** 文件头缓存：key = 路径:修改时间:长度，避免每轮重读几十个文件的头几行。 */
private val memoryHeadCache = java.util.concurrent.ConcurrentHashMap<String, String>()

private fun memoryHeadOf(file: java.io.File): String {
    val key = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
    memoryHeadCache[key]?.let { return it }
    val head = runCatching {
        file.bufferedReader().use { reader ->
            buildString {
                var line = reader.readLine()
                var n = 0
                while (line != null && n < 12) {
                    appendLine(line)
                    line = reader.readLine()
                    n++
                }
            }
        }
    }.getOrDefault("")
    if (memoryHeadCache.size > 512) memoryHeadCache.clear()
    memoryHeadCache[key] = head
    return head
}

/**
 * 读助手的常驻核心记忆：profile.md → core.md → index.md，取第一个存在的。
 * 返回（文件名, 正文）；不存在或为空返回 null（此时什么都不注入）。
 */
private fun readCoreMemory(dirPath: String, cap: Int): Pair<String, String>? {
    val dir = java.io.File(dirPath)
    val file = listOf("profile.md", "core.md", "index.md")
        .map { java.io.File(dir, it) }
        .firstOrNull { it.isFile }
        ?: return null
    val raw = runCatching { file.readText() }.getOrDefault("").trim()
    if (raw.isEmpty()) return null
    val body = if (raw.length <= cap) raw else {
        val head = cap * 2 / 3
        val tail = (cap - head - 80).coerceAtLeast(0)
        raw.take(head) +
            "\n\n…（中段截断：全文 ${raw.length} 字符，完整内容用 file read offset/limit 分段取）…\n\n" +
            raw.takeLast(tail)
    }
    return file.name to body
}

/**
 * 记忆文件清单：文件名 + 大小 + 修改日 + 首行标题。
 * 正文不注入 —— 看到清单就知道有哪些文件，需要时自己带 offset/limit 去读。
 */
private fun buildMemoryListing(dirPath: String, exclude: String?): String {
    val dir = java.io.File(dirPath)
    if (!dir.isDirectory) return ""
    val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".md", ignoreCase = true) }
        ?.filter { it.name != exclude }
        ?.filter { it.name != PiMemoryPaths.LONG_TERM && it.name != PiMemoryPaths.SCRATCHPAD }
        ?.sortedWith(compareByDescending<java.io.File> { it.lastModified() }.thenBy { it.name })
        ?: return ""
    if (files.isEmpty()) return ""
    val fmt = java.text.SimpleDateFormat("MM-dd", java.util.Locale.US)
    return buildString {
        files.take(MEMORY_LISTING_MAX).forEach { f ->
            val title = memoryHeadOf(f)
                .lineSequence()
                .map { it.trim().trimStart('#').trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.take(80)
                ?: ""
            val kb = (f.length() / 1024).coerceAtLeast(1)
            appendLine("- ${f.name}（${kb}KB，${fmt.format(java.util.Date(f.lastModified()))}）$title")
        }
        if (files.size > MEMORY_LISTING_MAX) {
            appendLine("- …另有 ${files.size - MEMORY_LISTING_MAX} 个文件未列出")
        }
    }
}
