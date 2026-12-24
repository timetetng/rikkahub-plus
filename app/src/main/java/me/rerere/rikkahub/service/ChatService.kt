package me.rerere.rikkahub.service

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import org.koin.java.KoinJavaComponent
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.plugin.PluginInjectMessageRequest
import me.rerere.rikkahub.plugin.buildPluginPartsJson
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.TaskTimerRuntime
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.compression.AcpAdapter
import me.rerere.rikkahub.data.compression.AcpRuntime
import me.rerere.rikkahub.data.compression.toAcpConfig
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createAcpTools
import me.rerere.rikkahub.data.ai.tools.createFileTools
import me.rerere.rikkahub.data.ai.tools.createShellTools
import me.rerere.rikkahub.data.ai.tools.createPythonTool
import me.rerere.rikkahub.data.ai.tools.createDatabaseQueryTool
import me.rerere.rikkahub.data.ai.tools.createCalculatorTool
import me.rerere.rikkahub.data.ai.tools.createCodemodeTool
import me.rerere.rikkahub.data.ai.tools.createEnvTools
import me.rerere.rikkahub.data.ai.tools.createWebFetchTool
import me.rerere.rikkahub.data.ai.tools.createTaskTools
import me.rerere.rikkahub.data.ai.tools.createTaskTimerTool
import me.rerere.rikkahub.data.ai.tools.TaskTimerBridge
import me.rerere.rikkahub.data.ai.tools.createConversationTools
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.TavernRegexInputTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.AuthorsNoteTransformer
import me.rerere.rikkahub.data.ai.transformers.SkillAutoTriggerTransformer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.memory.PiMemoryPaths
import me.rerere.rikkahub.data.memory.PiMemoryStore
import me.rerere.rikkahub.data.memory.PiMemorySummary
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.GenerationType
import me.rerere.rikkahub.data.model.TaskTimerState
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.utils.RhLog
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.rikkahub.utils.isSilentReply
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.utils.cancelNotification
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal fun backgroundTextGenerationParams(
    model: Model,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
)

private const val TAG = "ChatService"

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckTitleModelSettings,
}

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        AuthorsNoteTransformer,
        PlaceholderTransformer,
        // 酒馆模式下的输入侧正则：必须在宏之后（官方语义是先宏后正则）；
        // 非酒馆模式内部直接返回原列表，不影响旧行为
        TavernRegexInputTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        SkillAutoTriggerTransformer,
    )
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

/**
 * 后台任务回传时补的那条收尾消息，固定用这个 id。
 *
 * 为什么要补：卡片消息（assistant + tool part）转换后，消息列表以 tool_result 收尾，
 * opencode zen 这类网关会直接 400（响应体只有 {"model":"..."}），所以末尾要顶一条 user 文本。
 *
 * 为什么不显示：流式回吐（GenerationChunk.Messages）时按这个 id 剔除，
 * 不写回会话 —— 它只存在于发给模型的那一次请求里，界面上看不到。
 */
private val ENVJOB_TAIL_NOTICE_ID: Uuid = Uuid.parse("00000000-0000-0000-0000-00000000e001")

/**
 * 排队中的「追加插话」消息：生成过程中用户提交、等当前 step（输出 / 工具执行）结束后插入对话的消息。
 * 只存在内存里，真正插话（追加到 messages 并 emit）时才落库。
 */
data class QueuedInterjection(
    val id: Uuid,
    val text: String,
    val parts: List<UIMessagePart>,
)

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val generationHandler: GenerationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val localTools: LocalTools,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val envJobWatcher: EnvJobWatcher,
    private val acpRuntime: AcpRuntime,
    private val pluginManager: me.rerere.rikkahub.plugin.PluginManager,
    private val pluginMessageBus: me.rerere.rikkahub.plugin.PluginMessageBus,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()

    /** task_timer 工具与 GenerationHandler 共用：读写 Conversation.taskTimer 并落检查点 */
    private fun bindTaskTimerBridge(conversationId: Uuid): TaskTimerBridge =
        object : TaskTimerBridge {
            override fun current(): TaskTimerState =
                getConversationFlow(conversationId).value.taskTimer

            override suspend fun mutate(transform: (TaskTimerState) -> TaskTimerState): TaskTimerState =
                // GenerationHandler 的 flow 跑在 Dispatchers.IO，ChatService 收集 GenerationChunk 在 Main 上
                // 读改写 Conversation.state；这里也必须回到 Main，否则会和收集器的 read-modify-write 互相覆盖
                withContext(Dispatchers.Main.immediate) {
                    val current = getConversationFlow(conversationId).value
                    val next = transform(current.taskTimer)
                    if (next != current.taskTimer) {
                        updateConversation(conversationId, current.copy(taskTimer = next))
                        enqueueCheckpoint(conversationId)
                    }
                    next
                }

            override suspend fun lastUserAtMs(): Long? =
                lastUserMessageAtMs(conversationId).takeIf { it > 0L }
        }

    /** 该会话已落库的最近一条用户消息时间（epoch ms），没有则为 0。 */
    private suspend fun lastUserMessageAtMs(conversationId: Uuid): Long {
        val conversation = getConversationFlow(conversationId).value
        val node = conversation.messageNodes.lastOrNull { it.role == MessageRole.USER }
        val msg = node?.currentMessage ?: return 0L
        return runCatching {
            msg.createdAt.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault()).toEpochMilliseconds()
        }.getOrDefault(0L)
    }

    /**
     * 每个会话一条「回传注入」通道。
     * 两个后台任务同时跑完时，两次 notifyBackgroundJob 会先后 setJob，而 setJob 会
     * cancel 掉前一个 job（ConversationSession.setJob 的第一件事）—— 结果就是先注入的
     * 那一次生成被打断、报成"生成失败"。串行化之后一次只走一个。
     */
    private val injectionLocks = ConcurrentHashMap<Uuid, Mutex>()

    /** 生成中到达的后台任务结果：下个 step 边界注入给模型（隐藏消息 id，不落库、不显示）。 */
    private val jobNoticeQueues = ConcurrentHashMap<Uuid, MutableList<UIMessage>>()
    private val _sessionsVersion = MutableStateFlow(0L)

    /** 追加插话队列：按会话分开，顺序 = 用户提交顺序 */
    private val interjectionQueues = ConcurrentHashMap<Uuid, MutableList<QueuedInterjection>>()

    /** 插件注入消息：生成中排队到下一个 step 边界 */
    private val pluginStepQueues = ConcurrentHashMap<Uuid, MutableList<UIMessage>>()

    /** 插件注入的 model-only 临时消息：挂到下一次生成（不落库） */
    private val pendingPluginExtras = ConcurrentHashMap<Uuid, MutableList<UIMessage>>()

    init {
        appScope.launch {
            for (request in pluginMessageBus.requests) {
                runCatching { handlePluginInjectRequest(request) }
                    .onFailure { Log.e(TAG, "plugin inject failed", it) }
            }
        }
    }

    /**
     * 生成检查点写库队列。
     * 生成过程中每个模型调用、每批工具执行结束都会发 Checkpoint；这里合并短时间内的多次信号，
     * 在 IO 线程按会话增量写库（只 upsert 尾部节点），不阻塞流式输出。
     */
    private val pendingCheckpoints = java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()
    private val checkpointSignal = Channel<Unit>(Channel.CONFLATED)
    private val checkpointWorker = appScope.launch(Dispatchers.IO) {
        for (unused in checkpointSignal) {
            delay(150)
            val ids = pendingCheckpoints.toList()
            pendingCheckpoints.removeAll(ids.toSet())
            ids.forEach { id ->
                runCatching { persistCheckpointNow(id) }
                    .onFailure { Log.e(TAG, "persistCheckpoint failed: $id", it) }
            }
        }
    }
    private val _interjectionsFlow = MutableStateFlow<Map<Uuid, List<QueuedInterjection>>>(emptyMap())

    /** UI 用：各会话当前排队中的插话 */
    val interjectionsFlow: StateFlow<Map<Uuid, List<QueuedInterjection>>> = _interjectionsFlow.asStateFlow()

    private val database: AppDatabase by lazy {
        KoinJavaComponent.get<AppDatabase>(AppDatabase::class.java)
    }

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> {
                _isForeground.value = true
                stopGenerationForeground()
            }
            Lifecycle.Event.ON_STOP -> {
                _isForeground.value = false
                summarizeReferencedMemories()
            }
            else -> {}
        }
    }

    init {
        // 添加生命周期观察者
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
    }

    fun cleanup() = runCatching {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
    }

    // ---- Session 管理 ----

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) }
            ).also {
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    /** 离开会话时补一次记忆摘要（等价 pi-memory 的 session_shutdown）。 */
    fun summarizeMemoryOnLeave(conversationId: Uuid) {
        if (sessions[conversationId]?.isGenerating == true) return
        val conversation = getConversationFlow(conversationId).value
        appScope.launch(Dispatchers.IO) {
            summarizeMemory(conversation, reason = "leave", minDelta = PiMemorySummary.MIN_MESSAGES)
        }
    }

    /** App 切后台时，给所有还挂着的会话补摘要；没有新内容就跳过。 */
    private fun summarizeReferencedMemories() {
        sessions.keys.toList().forEach { id ->
            if (sessions[id]?.isGenerating == true) return@forEach
            val conversation = getConversationFlow(id).value
            appScope.launch(Dispatchers.IO) {
                summarizeMemory(conversation, reason = "background", minDelta = PiMemorySummary.MIN_MESSAGES)
            }
        }
    }

    /**
     * 自动摘要：每 N 轮或离开/切后台时，把决定、教训、备注、后续写进当天 daily 日志。
     * 失败静默（只进 logcat），不打断聊天。
     */
    suspend fun summarizeMemory(
        conversation: Conversation,
        reason: String,
        minDelta: Int = 0,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.getAssistantById(conversation.assistantId) ?: return@runCatching
            if (!assistant.enableMemory || !assistant.enableAutoMemoryExtract) return@runCatching
            val store = PiMemoryStore(PiMemoryPaths.dir(context, assistant))
            val messages = conversation.currentMessages
            val total = messages.count { it.role != MessageRole.SYSTEM }
            val tag = conversation.id.toString().take(8)
            val delta = if (minDelta > 0) minDelta else assistant.autoMemoryExtractInterval.coerceAtLeast(PiMemorySummary.MIN_MESSAGES)
            if (!PiMemorySummary.shouldSummarize(store, tag, total, delta)) return@runCatching

            val model = settings.findModelById(assistant.chatModelId, fallback = settings.chatModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching
            val (transcript, truncated) = PiMemorySummary.transcript(messages)
            if (transcript.isBlank()) return@runCatching

            val providerHandler = providerManager.getProviderByType(provider)
            val prompt = PiMemorySummary.buildPrompt(transcript, truncated, transcript.length)
            val result = withTimeout(10_000) {
                providerHandler.generateText(
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.system(PiMemorySummary.systemPrompt),
                        UIMessage.user(prompt),
                    ),
                    params = backgroundTextGenerationParams(model),
                )
            }
            val summary = result.message.toText().trim()
            if (summary.isBlank() || PiMemorySummary.isEmpty(summary)) return@runCatching
            PiMemorySummary.append(store, summary, reason, tag)
            PiMemorySummary.markDone(store, tag, total)
            Logging.log(TAG, "memory summary written ($reason, $total messages)")
        }.onFailure {
            Logging.log(TAG, "memory summary failed: ${it.message}")
        }
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    /** 这一轮是否正在生成，悬浮窗/通知用来决定发送时走插话还是新消息 */
    fun isGenerating(conversationId: Uuid): Boolean =
        sessions[conversationId]?.isGenerating == true

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        val session = sessions[conversationId] ?: return MutableStateFlow(null)
        return session.processingStatus
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    // ---- 初始化对话 ----

    suspend fun initializeConversation(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId) // 确保 session 存在
        // 这一轮还在生成：内存里的会话（消息、任务计时运行段）是权威的，别拿库里落后的副本盖掉。
        // 但内存为空时（刚建的空 session 被外部任务先占住）仍需从库里加载，否则保存时会盖掉原会话。
        if (session.isGenerating && session.state.value.messageNodes.isNotEmpty()) return
        val conversation = conversationRepo.getConversationById(conversationId)
        if (conversation != null) {
            updateConversation(conversationId, conversation)
            settingsStore.updateAssistant(conversation.assistantId)
        } else {
            // 新建对话, 并添加预设消息
            val currentSettings = settingsStore.settingsFlowRaw.first()
            val assistant = currentSettings.getCurrentAssistant()
            val newConversation = Conversation.ofId(
                id = conversationId,
                assistantId = assistant.id,
                newConversation = true
            ).updateCurrentMessages(assistant.presetMessages)
            updateConversation(conversationId, newConversation)
        }
    }

    // ---- 追加插话队列 ----

    private fun publishInterjections() {
        _interjectionsFlow.value = interjectionQueues
            .mapValues { (_, list) -> list.toList() }
            .filterValues { it.isNotEmpty() }
    }

    /** 某会话排队中的插话（UI 订阅） */
    fun getInterjectionsFlow(conversationId: Uuid): Flow<List<QueuedInterjection>> =
        _interjectionsFlow.map { it[conversationId].orEmpty() }

    /**
     * 生成中追加一条消息：入队，等当前 step（输出 / 工具执行）结束后插话。
     * 和正常发送一样先过助手的正则预处理。
     */
    fun enqueueInterjection(conversationId: Uuid, content: List<UIMessagePart>) {
        if (content.isEmptyInputMessage()) return
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(getConversationFlow(conversationId).value.assistantId)
            ?: settings.getCurrentAssistant()
        val processed = preprocessUserInputParts(content, assistant)
        val item = QueuedInterjection(
            id = Uuid.random(),
            text = processed.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text },
            parts = processed,
        )
        interjectionQueues.compute(conversationId) { _, list ->
            (list ?: mutableListOf()).also { it.add(item) }
        }
        publishInterjections()
    }

    /** 撤销一条排队消息 */
    fun removeInterjection(conversationId: Uuid, id: Uuid) {
        interjectionQueues.computeIfPresent(conversationId) { _, list ->
            list.also { l -> l.removeAll { item -> item.id == id } }
        }
        if (interjectionQueues[conversationId]?.isEmpty() == true) {
            interjectionQueues.remove(conversationId)
        }
        publishInterjections()
    }

    /** 取出并清空队列（生成循环调用），转成可直接追加到 messages 的 UIMessage */
    private fun drainInterjections(conversationId: Uuid): List<UIMessage> {
        val list = interjectionQueues.remove(conversationId)
        if (list.isNullOrEmpty()) return emptyList()
        publishInterjections()
        return list.map { UIMessage(role = MessageRole.USER, parts = it.parts) }
    }

    private fun enqueueJobNotices(conversationId: Uuid, reports: List<EnvJobWatcher.JobReport>) {
        val body = reports.joinToString("\n") { r ->
            val state = if (r.interim) "仍在跑" else "已结束"
            val exit = if (r.exitCode.isNotBlank()) "，exit=${r.exitCode}" else ""
            buildString {
                append("· ").append(r.jobName).append("（").append(r.target).append("）")
                append(state).append(exit).append("，用时 ").append(r.elapsedSec).append("s")
                if (!r.interim && r.logTail.isNotBlank()) {
                    append("\n日志（尾部）：\n").append(r.logTail.take(1500))
                }
            }
        }
        val msg = UIMessage(
            id = ENVJOB_TAIL_NOTICE_ID,
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("（后台任务回传；生成中直接注入，不走卡片）\n$body")),
        )
        val list = jobNoticeQueues.computeIfAbsent(conversationId) { mutableListOf() }
        synchronized(list) { list.add(msg) }
    }

    private fun drainJobNotices(conversationId: Uuid): List<UIMessage> {
        val list = jobNoticeQueues.remove(conversationId) ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    /** 用户手动中断后，把还在排队的消息直接发出去（等于「别等下一步了，现在就插」） */
    private fun flushInterjections(conversationId: Uuid) {
        val list = interjectionQueues.remove(conversationId)
        if (list.isNullOrEmpty()) return
        publishInterjections()
        sendMessage(conversationId, list.flatMap { it.parts })
    }

    // ---- 发送消息 ----

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return

        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        if (previousJob != null && previousJob.isActive) {
            RhLog.w("chat", conversationId, "sendMessage cancels active generation job")
        }

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)

                val currentConversation = session.state.value
                val settings = settingsStore.settingsFlow.first()
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val processedContent = preprocessUserInputParts(content, assistant)

                // 添加消息到列表
                val userMessage = UIMessage(
                    role = MessageRole.USER,
                    parts = processedContent,
                )
                val newConversation = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes + userMessage.toMessageNode(),
                )
                saveConversation(conversationId, newConversation)
                val pluginExtra = buildJsonObject {
                    put("messageId", userMessage.id.toString())
                    put(
                        "text",
                        processedContent.filterIsInstance<UIMessagePart.Text>()
                            .joinToString("\n") { it.text }
                    )
                    put("parts", buildPluginPartsJson(context, processedContent))
                }
                runCatching {
                    pluginManager.emitGlobalEvent(
                        event = "user.message",
                        conversationId = conversationId,
                        assistantId = currentConversation.assistantId,
                        extra = pluginExtra,
                    )
                }.onFailure { Log.w(TAG, "emit user.message failed: ${it.message}") }

                // 开始补全；插件可接管这条消息（返回 true 则跳过模型回复）
                val intercepted = answer && runCatching {
                    pluginManager.interceptUserMessage(
                        enabledPluginIds = assistant.enabledPlugins,
                        conversationId = conversationId,
                        assistantId = currentConversation.assistantId,
                        extra = pluginExtra,
                    )
                }.onFailure { Log.w(TAG, "plugin intercept failed: ${it.message}") }.getOrDefault(false)
                if (answer && !intercepted) {
                    handleMessageComplete(conversationId)
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        job.start()
    }

    /**
     * 插入指定角色消息（不触发生成）
     *
     * 用于 /sys（系统消息）和 /sendas（以助手身份发言）等官方斜杠命令
     */
    fun insertMessage(
        conversationId: Uuid,
        role: MessageRole,
        content: List<UIMessagePart>,
        name: String? = null,
        at: Int? = null,
    ) {
        if (content.isEmptyInputMessage()) return

        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)

                val currentConversation = session.state.value
                // 官方：/send 应用 USER_INPUT 正则，/sendas 应用 SLASH_COMMAND 正则（本地无 SLASH_COMMAND placement，映射 ASSISTANT scope），/sys 不应用
                val scope = when (role) {
                    MessageRole.USER -> AssistantAffectScope.USER
                    MessageRole.ASSISTANT -> AssistantAffectScope.ASSISTANT
                    else -> null
                }
                val processedContent = if (scope != null) {
                    val settings = settingsStore.settingsFlow.first()
                    val assistant = settings.getAssistantById(currentConversation.assistantId)
                        ?: settings.getCurrentAssistant()
                    content.map { part ->
                        if (part is UIMessagePart.Text) {
                            part.copy(text = part.text.replaceRegexes(assistant, scope, visual = false))
                        } else {
                            part
                        }
                    }
                } else {
                    content
                }
                val node = UIMessage(
                    role = role,
                    parts = processedContent,
                    name = name,
                ).toMessageNode()
                val messageNodes = if (at == null) {
                    currentConversation.messageNodes + node
                } else {
                    // 官方 at 语义：非负按索引插入，负数从末尾往前（-1 = 最后一条之前），越界安全截断
                    val index = when {
                        at < 0 -> (currentConversation.messageNodes.size + at).coerceIn(0, currentConversation.messageNodes.size)
                        else -> at.coerceIn(0, currentConversation.messageNodes.size)
                    }
                    currentConversation.messageNodes.toMutableList().apply { add(index, node) }
                }
                val newConversation = currentConversation.copy(messageNodes = messageNodes)
                saveConversation(conversationId, newConversation)
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        job.start()
    }

    // ---- 插件注入消息队列 ----

    private fun enqueuePluginStepMessage(conversationId: Uuid, message: UIMessage) {
        val list = pluginStepQueues.computeIfAbsent(conversationId) { mutableListOf() }
        synchronized(list) { list.add(message) }
    }

    private fun drainPluginStepMessages(conversationId: Uuid): List<UIMessage> {
        val list = pluginStepQueues.remove(conversationId) ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    private fun enqueuePendingPluginExtra(conversationId: Uuid, message: UIMessage) {
        val list = pendingPluginExtras.computeIfAbsent(conversationId) { mutableListOf() }
        synchronized(list) { list.add(message) }
    }

    private fun drainPendingPluginExtras(conversationId: Uuid): List<UIMessage> {
        val list = pendingPluginExtras.remove(conversationId) ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    private fun buildPluginMessage(request: PluginInjectMessageRequest): UIMessage {
        val annotations = buildList {
            if (!request.persist) add(UIMessageAnnotation.PluginEphemeral)
            if (!request.modelVisible) add(UIMessageAnnotation.PluginHiddenFromModel)
        }
        return UIMessage(
            role = when (request.role) {
                "system" -> MessageRole.SYSTEM
                "assistant" -> MessageRole.ASSISTANT
                else -> MessageRole.USER
            },
            parts = request.parts,
            annotations = annotations,
        )
    }

    private suspend fun handlePluginInjectRequest(request: PluginInjectMessageRequest) {
        val conversationId = request.conversationId
        val session = getOrCreateSession(conversationId)
        if (!session.isGenerating && session.state.value.messageNodes.isEmpty()) {
            initializeConversation(conversationId)
        }
        val message = buildPluginMessage(request)
        if (session.isGenerating) {
            // 生成中：下个 step 边界注入；persist/modelVisible 由消息注解控制
            if (!request.persist && !request.modelVisible) return
            enqueuePluginStepMessage(conversationId, message)
            return
        }
        if (request.persist) {
            val current = getConversationFlow(conversationId).value
            saveConversation(
                conversationId,
                current.copy(messageNodes = current.messageNodes + message.toMessageNode())
            )
            if (request.trigger) triggerGeneration(conversationId)
        } else {
            if (request.modelVisible) {
                enqueuePendingPluginExtra(conversationId, message)
            }
            if (request.trigger) triggerGeneration(conversationId)
        }
    }

    /**
     * 触发一次 AI 回复（/trigger，不添加新消息）
     */
    fun triggerGeneration(conversationId: Uuid, generationType: GenerationType = GenerationType.NORMAL) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)
                handleMessageComplete(conversationId, generationType = generationType)
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        job.start()
    }

    /**
     * 后台任务结果回传（批量）：一条消息装多张工具卡片，可选让模型接着说一句。
     *
     * 两个必须守住的点：
     *  1. **绝不打断正在跑的那一轮**。ConversationSession.setJob() 第一件事就是
     *     `_generationJob.value?.cancel()` —— 直接插进去会把用户正在看的输出干掉
     *     （旧实现就是这么干的）。所以这里先等会话空闲，再动手。
     *  2. **用工具卡片而不是纯文本**：消息里放一个 UIMessagePart.Tool，UI 会走
     *     ChatMessageToolStep 渲染成可折叠的步骤，日志默认收着，不刷屏。
     */
    fun notifyBackgroundJob(conversationId: Uuid, reports: List<EnvJobWatcher.JobReport>) {
        val valid = reports.filter { it.jobName.isNotBlank() }
        if (valid.isEmpty()) return
        val session = getOrCreateSession(conversationId)
        val lock = injectionLocks.computeIfAbsent(conversationId) { Mutex() }

        appScope.launch {
          lock.withLock {
            // 正在生成：直接塞进「下个 step 边界」的注入队列，让当前这一轮马上看到；
            // 不等待、不插卡片、不另起一轮。生成结束后才走下面的卡片路径。
            if (session.isGenerating) {
                enqueueJobNotices(conversationId, valid)
                return@withLock
            }

            val job = appScope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (session.state.value.messageNodes.isEmpty()) {
                        initializeConversation(conversationId)
                    }
                    val current = session.state.value
                    val now = System.currentTimeMillis()
                    // 一批任务 → 一条消息、多张卡片；不再一个任务一条消息地刷屏
                    val parts = valid.mapIndexed { idx, report ->
                        val summary = buildJsonObject {
                            put("job", report.jobName)
                            put("target", report.target)
                            if (report.exitCode.isNotBlank()) put("exit", report.exitCode)
                            put("elapsed", "${report.elapsedSec}s")
                            if (report.interim) put("status", "still running (interim)")
                            else if (report.exitCode.isBlank()) put("status", "finished")
                        }
                        UIMessagePart.Tool(
                            toolCallId = "bgjob-${report.jobName}-$now-$idx",
                            toolName = "env_bg",
                            input = summary.toString(),
                            output = listOf(UIMessagePart.Text(report.logTail)),
                        )
                    }
                    val node = UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = parts,
                    ).toMessageNode()
                    saveConversation(conversationId, current.copy(messageNodes = current.messageNodes + node))
                    // 一批里只要有一个任务要求回复，就只触发一次；quiet / 中间报告不触发
                    if (valid.any { it.autoReply }) {
                        finishInterruptedPendingTools(conversationId)
                        // 卡片消息（assistant + tool part）转换后，列表末尾是一条 tool_result，
                        // 网关不认这种结尾，直接 400。补一条只发给模型、不落库的 user 消息收尾，
                        // 会话里看不到它，UI 上不会多出东西。
                        val names = valid.filter { !it.interim }.joinToString("、") { it.jobName }
                        handleMessageComplete(
                            conversationId,
                            extraMessages = listOf(
                                UIMessage(
                                    id = ENVJOB_TAIL_NOTICE_ID,
                                    role = MessageRole.USER,
                                    parts = listOf(
                                        UIMessagePart.Text(
                                            "（后台任务 $names 已结束，日志见上方卡片）"
                                        )
                                    ),
                                )
                            ),
                        )
                    }
                    _generationDoneFlow.emit(conversationId)
                } catch (e: CancellationException) {
                    throw e        // 取消就是取消，不是错误：别弹红窗
                } catch (e: Exception) {
                    e.printStackTrace()
                    addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
                }
            }
            session.setJob(job)
            job.start()
            // 等这次注入 + 生成彻底结束再放行下一个回传，否则后一个 setJob 会把前一个掐掉
            runCatching { job.join() }
          }
        }
    }

    /**
     * 生成系统旁白并插入聊天（/sysgen，不触发普通回复）
     *
     * 参考官方 /sysgen：按提示词让模型写一条系统叙述消息，
     * 生成结果以 SYSTEM 角色插入对话历史（AI 下次回复可见）。
     */
    fun generateSystemNarration(conversationId: Uuid, prompt: String, name: String? = null, at: Int? = null, trim: Boolean = false) {
        if (prompt.isBlank()) return

        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)

                val currentConversation = session.state.value
                if (currentConversation.currentMessages.isEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.slash_error_sysgen_no_messages)),
                        conversationId,
                        title = context.getString(R.string.error_title_send_message),
                    )
                    return@launch
                }

                session.processingStatus.value = context.getString(R.string.slash_sysgen_status)

                val settings = settingsStore.settingsFlow.first()
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                val provider = model?.findProvider(settings.providers)
                if (model == null || provider == null) {
                    addError(
                        IllegalStateException(context.getString(R.string.slash_error_no_model)),
                        conversationId,
                        title = context.getString(R.string.error_title_send_message),
                    )
                    return@launch
                }

                val providerHandler = providerManager.getProviderByType(provider)
                val history = currentConversation.currentMessages.takeLast(12)
                val narratorSystem = UIMessage.system(
                    "You are the system narrator of a roleplay story. " +
                        "Read the chat history, then write a short narration according to the user's instruction. " +
                        "Output ONLY the narration text itself, without quotes, prefixes, or explanations."
                )
                val result = providerHandler.generateText(
                    providerSetting = provider,
                    messages = listOf(narratorSystem) + history + UIMessage.user(prompt),
                    params = backgroundTextGenerationParams(model),
                )
                // 官方 /sysgen trim=true：先按最后一个句子边界裁剪（trimToEndSentence），再走 getRegexedString(message, SLASH_COMMAND)
                val rawNarration = result.message.toText()
                val trimmed = if (trim) trimToEndSentence(rawNarration) else rawNarration.trim()
                val narration = trimmed.replaceRegexes(assistant, AssistantAffectScope.ASSISTANT, visual = false)
                if (narration.isBlank()) {
                    addError(
                        IllegalStateException(context.getString(R.string.slash_error_sysgen_empty)),
                        conversationId,
                        title = context.getString(R.string.error_title_send_message),
                    )
                    return@launch
                }

                // 以 SYSTEM 角色插入对话历史（不触发回复），支持官方 name= 与 at=
                val latest = getConversationFlow(conversationId).value
                val node = UIMessage(
                    role = MessageRole.SYSTEM,
                    parts = listOf(UIMessagePart.Text(narration)),
                    name = name,
                ).toMessageNode()
                val messageNodes = if (at == null) {
                    latest.messageNodes + node
                } else {
                    val index = when {
                        at < 0 -> (latest.messageNodes.size + at).coerceIn(0, latest.messageNodes.size)
                        else -> at.coerceIn(0, latest.messageNodes.size)
                    }
                    latest.messageNodes.toMutableList().apply { add(index, node) }
                }
                saveConversation(
                    conversationId,
                    latest.copy(messageNodes = messageNodes),
                )
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            } finally {
                session.processingStatus.value = null
                _generationDoneFlow.emit(conversationId)
            }
        }
        session.setJob(job)
        job.start()
    }

    /**
     * 官方 utils.js trimToEndSentence：从尾部向前找最后一个标点/emoji 作为句子边界，
     * 标点前是空白则连标点一起裁掉，否则保留标点；找不到边界时整体 trimEnd。
     */
    private fun trimToEndSentence(input: String): String {
        if (input.isEmpty()) return ""
        val punctuation = setOf('.', '!', '?', '*', '"', ')', '}', '`', ']', '$', '。', '！', '？', '”', '）', '】', '’', '」', '_')
            .map { it.code }
        val cps = input.codePoints().toArray()
        var last = -1
        for (i in cps.indices.reversed()) {
            val cp = cps[i]
            val emoji = isEmojiCodePoint(cp)
            if (cp in punctuation || emoji) {
                last = if (!emoji && i > 0 && Character.isWhitespace(cps[i - 1])) i - 1 else i
                break
            }
        }
        if (last == -1) return input.trimEnd()
        return String(cps, 0, last + 1).trimEnd()
    }

    // 近似官方 \p{Emoji_Presentation}|\p{Extended_Pictographic}：覆盖常用 emoji 区段
    private fun isEmojiCodePoint(cp: Int): Boolean {
        return cp == 0xFE0F || cp in 0x1F300..0x1F5FF || cp in 0x1F600..0x1F64F ||
            cp in 0x1F680..0x1F6FF || cp in 0x1F700..0x1F77F || cp in 0x1F900..0x1F9FF ||
            cp in 0x1FA70..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF
    }

    private fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                val conversation = session.state.value

                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    val node = conversation.getMessageNodeByMessage(message)
                    val indexAt = conversation.messageNodes.indexOf(node)
                    val newConversation = conversation.copy(
                        messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
                    )
                    saveConversation(conversationId, newConversation)
                    handleMessageComplete(conversationId, generationType = GenerationType.REGENERATE)
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex, generationType = GenerationType.REGENERATE)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
        job.start()
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                val conversation = session.state.value
                val newApprovalState = when {
                    answer != null -> ToolApprovalState.Answered(answer)
                    approved -> ToolApprovalState.Approved
                    else -> ToolApprovalState.Denied(reason)
                }

                // Update the tool approval state
                val updatedNodes = conversation.messageNodes.map { node ->
                    node.copy(
                        messages = node.messages.map { msg ->
                            msg.copy(
                                parts = msg.parts.map { part ->
                                    when {
                                        part is UIMessagePart.Tool && part.toolCallId == toolCallId -> {
                                            part.copy(approvalState = newApprovalState)
                                        }

                                        else -> part
                                    }
                                }
                            )
                        }
                    )
                }
                val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                saveConversation(conversationId, updatedConversation)

                // Check if there are still pending tools
                val hasPendingTools = updatedNodes.any { node ->
                    node.currentMessage.parts.any { part ->
                        part is UIMessagePart.Tool && part.isPending
                    }
                }

                // Only continue generation when all pending tools are handled
                if (!hasPendingTools) {
                    handleMessageComplete(conversationId)
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job)
        job.start()
    }

    // ---- 继续上一条回复（官方 /continue） ----

    /**
     * 官方 /continue：续写最后一条助手消息（追加到原消息，不新开一条）
     */
    fun continueGeneration(conversationId: Uuid, extraPrompt: String? = null) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)

                val settings = settingsStore.settingsFlow.first()
                val conversation = getConversationFlow(conversationId).value
                val nodes = conversation.messageNodes
                // 官方（script.js Generate continue 分支）：最后一条不是助手消息时退化为正常回复，
                // 在用户最新消息后生成回复，用户发言不会从上下文丢失
                if (nodes.lastOrNull()?.role != MessageRole.ASSISTANT) {
                    handleMessageComplete(conversationId, generationType = GenerationType.NORMAL)
                    _generationDoneFlow.emit(conversationId)
                    return@launch
                }
                val lastAssistantIndex = nodes.indexOfLast { it.role == MessageRole.ASSISTANT }
                if (lastAssistantIndex < 0) {
                    addError(
                        IllegalStateException(context.getString(R.string.slash_error_continue_no_message)),
                        conversationId,
                        title = context.getString(R.string.error_title_generation),
                    )
                    return@launch
                }
                val assistant = settings.getAssistantById(conversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val targetNode = nodes[lastAssistantIndex]
                val lastText = targetNode.messages.getOrNull(targetNode.selectIndex)?.toText().orEmpty()
                // 官方语义：把最后一条助手消息作为“预填”，模型接着它继续写。
                // 可选参数作为预填的追加文本（quiet_prompt），由模型继续接写，而不是当作指令。
                val prompt = buildString {
                    append(lastText)
                    extraPrompt?.trim()?.takeIf { it.isNotBlank() }?.let {
                        appendLine()
                        append(it)
                    }
                }
                val continuation = generateForAssistant(
                    assistant = assistant,
                    settings = settings,
                    prompt = prompt,
                    promptRole = MessageRole.ASSISTANT,
                    history = nodes.take(lastAssistantIndex).map { node ->
                        UIMessage(
                            role = node.role,
                            parts = listOf(UIMessagePart.Text(
                                node.messages.getOrNull(node.selectIndex)?.toText().orEmpty()
                            )),
                        )
                    },
                    conversationId = conversationId,
                    generationType = GenerationType.CONTINUE,
                )
                if (continuation.isBlank()) return@launch

                updateConversationState(conversationId) { conv ->
                    val idx = conv.messageNodes.indexOfLast { it.role == MessageRole.ASSISTANT }
                    if (idx < 0) return@updateConversationState conv
                    val node = conv.messageNodes[idx]
                    conv.copy(
                        messageNodes = conv.messageNodes.mapIndexed { i, n ->
                            if (i != idx) n else node.copy(
                                messages = node.messages.mapIndexed { mi, m ->
                                    if (mi == node.selectIndex) {
                                        m.copy(parts = m.parts + UIMessagePart.Text("\n\n" + continuation))
                                    } else m
                                }
                            )
                        }
                    )
                }
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        job.start()
    }

    // ---- 生成你的发言草稿（官方 /impersonate） ----

    /**
     * 官方 /impersonate：让 AI 站在 {{user}} 的视角生成“你下一条要说的话”，
     * 结果通过 onDraft 交回（本地填入输入框），不保存进聊天、不自动发送。
     * extraInstruction 作为补充系统提示词（官方 quiet_prompt）。
     */
    fun impersonateDraft(conversationId: Uuid, extraInstruction: String?, onDraft: (String) -> Unit) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)

                val settings = settingsStore.settingsFlow.first()
                val conversation = getConversationFlow(conversationId).value
                val assistant = settings.getAssistantById(conversation.assistantId)
                    ?: settings.getCurrentAssistant()
                // 官方 name1：激活人设名优先，其次临时用户名
                val userName = settings.personas.firstOrNull { it.id == settings.activePersonaId }?.name
                    ?: settings.displaySetting.userNickname.ifBlank { "User" }
                val history = conversation.messageNodes.map { node ->
                    UIMessage(
                        role = node.role,
                        parts = listOf(UIMessagePart.Text(
                            node.messages.getOrNull(node.selectIndex)?.toText().orEmpty()
                        )),
                    )
                }
                // 官方 /impersonate：prompt 作为 quiet_prompt（quietToLoud=true）追加到历史最后一行
                // （script.js modifyLastPromptLine，非 instruct 模式 \n${prompt}），无额外系统指令；
                // 提示词末尾加 "name1:" 引导，模型续写即用户发言（non-instruct impersonation line）
                val effectiveHistory = history.toMutableList()
                val instruction = extraInstruction?.trim()?.takeIf { it.isNotBlank() }
                if (instruction != null && effectiveHistory.isNotEmpty()) {
                    val last = effectiveHistory.last()
                    val lastText = last.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    effectiveHistory[effectiveHistory.size - 1] = last.copy(
                        parts = listOf(UIMessagePart.Text("$lastText\n$instruction"))
                    )
                }
                val draftHistory = effectiveHistory + UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("$userName:")),
                )
                val draft = generateForAssistant(
                    assistant = assistant,
                    settings = settings,
                    prompt = "",
                    promptRole = MessageRole.USER,
                    history = draftHistory,
                    conversationId = conversationId,
                    generationType = GenerationType.IMPERSONATE,
                    // 官方 onProgressStreaming：结果流式写入输入框（sendTextarea.value = processedText）
                    onChunk = { text, _ ->
                        onDraft(text)
                    },
                )
                if (draft.isBlank()) return@launch
                onDraft(draft.trim())
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        job.start()
    }

    // ---- 安静生成（官方 /gen） ----

    /**
     * 官方 /gen 的 as= 参数：generateCallback 中 `as = args?.as || 'system'`，
     * 只有 char 特殊（quietToLoud=true），其余一律按系统指令处理。
     */
    enum class QuietPromptAs {
        /** as=system / 缺省：prompt 作为系统指令注入 */
        SYSTEM,

        /** as=char：quietToLoud，prompt 以角色发言注入（名字用角色名） */
        CHAR,
    }

    /**
     * 官方 /gen 参数集（generateCallback）：lock/trim/as/length/name + 本地适配。
     */
    data class GenArgs(
        val prompt: String,
        val asRole: QuietPromptAs = QuietPromptAs.SYSTEM,
        val lock: Boolean = false,
        val length: Int = 0,
        val name: String? = null,
        val trim: Boolean = false,
    )

    /**
     * 官方 /gen：安静生成（quiet generation）。
     * 输入/输出都不写入聊天历史，结果通过 onDraft 交回（本地填入输入框，
     * trim=true 替换、否则追加到命令文本后，对齐官方 setInputText / setInputTextAfterPrompt）。
     */
    fun quietGenerate(
        conversationId: Uuid,
        args: GenArgs,
        onDraft: (String) -> Unit,
    ) {
        if (args.prompt.isBlank()) return

        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching { previousJob?.join() }
                finishInterruptedPendingTools(conversationId)

                val settings = settingsStore.settingsFlow.first()
                val conversation = getConversationFlow(conversationId).value
                val assistant = settings.getAssistantById(conversation.assistantId)
                    ?: settings.getCurrentAssistant()

                // 官方 lock=true：生成期间禁用发送按钮防递归；本地生成期间 UI 已有 loading 保护，
                // 且 /gen 不写入聊天，lock 无需特殊处理，保留参数兼容。
                val history = conversation.messageNodes.map { node ->
                    UIMessage(
                        role = node.role,
                        parts = listOf(UIMessagePart.Text(
                            node.messages.getOrNull(node.selectIndex)?.toText().orEmpty()
                        )),
                    )
                }
                // 官方 as=char（quietToLoud）：prompt 以角色发言注入，instruct 模式名字用 name2；
                // name= 优先，其次角色卡名（本地单角色，官方 name= 是多角色选卡）
                val charName = if (args.asRole == QuietPromptAs.CHAR) {
                    args.name?.takeIf { it.isNotBlank() }
                        ?: (assistant.tavernData?.name?.takeIf { it.isNotBlank() } ?: assistant.name)
                } else {
                    null
                }
                val effectivePrompt = if (!charName.isNullOrBlank()) {
                    "$charName: ${args.prompt}"
                } else {
                    args.prompt
                }
                val promptRole = when (args.asRole) {
                    QuietPromptAs.SYSTEM -> MessageRole.SYSTEM
                    QuietPromptAs.CHAR -> MessageRole.ASSISTANT
                }
                val result = generateForAssistant(
                    assistant = assistant,
                    settings = settings,
                    prompt = effectivePrompt,
                    promptRole = promptRole,
                    history = history,
                    conversationId = conversationId,
                    generationType = GenerationType.QUIET,
                    // 官方 length=：TempResponseLength 临时设置模型响应长度（max_tokens），非拼 prompt
                    maxTokensOverride = args.length.takeIf { it > 0 },
                )
                // 官方 trim=true：trimToEndSentence 按最后一个句子边界裁剪
                val finalText = if (args.trim) trimToEndSentence(result.trim()) else result.trim()
                if (finalText.isBlank()) return@launch
                onDraft(finalText)
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
        job.start()
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        generationType: GenerationType = GenerationType.NORMAL,
        /**
         * 只发给模型、不落库的收尾消息。
         * 后台任务回传用它把消息列表的末尾从 tool_result 顶成 user 文本 ——
         * 否则网关会以 400 拒收（见 notifyBackgroundJob 的注释）。
         */
        extraMessages: List<UIMessage> = emptyList(),
    ) {
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        val assistant = settings.getAssistantById(initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: return

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)

        runCatching {

            // reset suggestions
            updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (useExternalWebSearch || mcpManager.getAllAvailableTools().isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // check invalid messages
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value

            // ACP 由 GenerationHandler 在发送前跑管线；旧自动摘要停用
            val contextNudge: String? = null
            val timerBridge = bindTaskTimerBridge(conversation.id)
            val timerRuntime = if (assistant.enableTaskTimer) {
                TaskTimerRuntime(bridge = timerBridge, enabled = true)
            } else null
            val lastUserAtMs = lastUserMessageAtMs(conversation.id)

            // start generating
            val session = getOrCreateSession(conversationId)

            // 如果不在前台，提前启动前台 Service：异步启动 + 失败兜底，绝不让 Service 启动阻塞/中断生成
            if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration) {
                appScope.launch {
                    runCatching { startGenerationForeground(senderName, conversationId.toString()) }
                }
            }

            // 监听前后台切换：切后台 600ms 后才启动 FG Service 保活（防短暂切走造成反复启停），
            // 启动失败不影响生成（Android 12+ 后台启动限制等）
            val fgJob: Job? = if (settings.displaySetting.enableNotificationOnMessageGeneration) {
                appScope.launch {
                    isForeground.drop(1).debounce(600).collect { foreground ->
                        if (!foreground) {
                            runCatching { startGenerationForeground(senderName, conversationId.toString()) }
                        } else {
                            stopGenerationForeground()
                        }
                    }
                }
            } else null

            generationHandler.generateText(
                settings = settings,
                model = model,
                generationType = generationType,
                processingStatus = session.processingStatus,
                messages = conversation.currentMessages.let {
                    if (messageRange != null) {
                        it.subList(messageRange.start, messageRange.endInclusive + 1)
                    } else {
                        it
                    }
                } + extraMessages + drainPendingPluginExtras(conversationId),
                assistant = assistant,
                maxSteps = assistant.totalStepsLimit,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                conversationId = conversation.id,
                // 生成中可随时追加插话：队列在 ChatService，循环在每个 step 边界来取
                interjectionProvider = { drainInterjections(conversationId) },
                jobNoticeProvider = { drainJobNotices(conversationId) },
                pluginInjectProvider = { drainPluginStepMessages(conversationId) },
                memories = if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                },
                contextNudge = contextNudge,
                pluginPromptSections = pluginManager.promptSections(assistant.enabledPlugins),
                pluginEvents = pluginManager.eventSink(assistant.enabledPlugins),
                timerRuntime = timerRuntime,
                lastUserAtMsProvider = { lastUserAtMs },
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                    addAll(pluginManager.inputTransformers(assistant.enabledPlugins))
                },
                outputTransformers = outputTransformers + pluginManager.outputTransformers(assistant.enabledPlugins),
                tools = buildList {
                    if (assistant.localTools.contains(LocalToolOption.FileTools)) {
                        addAll(createFileTools(context))
                    }
                    if (useExternalWebSearch) {
                        addAll(createSearchTools(settings))
                    }
                    if (assistant.enableRecentChatsReference) {
                        addAll(createConversationTools(conversationRepo, assistant.id))
                    }
                    addAll(createWorkspaceToolsIfReady(assistant.workspaceId?.toString(), conversation.workspaceCwd))
                    if (settings.exposeCompressionTools) {
                        addAll(
                            createAcpTools(
                                conversationId = conversation.id,
                                conversationRepo = conversationRepo,
                                acpRuntime = acpRuntime,
                                settings = settings,
                            )
                        )
                    }
                    addAll(localTools.getTools(assistant.localTools))
                    if (assistant.localTools.contains(LocalToolOption.ShellTools)) {
                        addAll(createShellTools())
                    }
                    if (assistant.localTools.contains(LocalToolOption.PythonEngine)) {
                        add(createPythonTool(context, assistant.toolExecTimeout))
                    }
                    if (assistant.localTools.contains(LocalToolOption.ContainerTools)) {
                        addAll(
                            createEnvTools(
                                context,
                                assistant.envTarget,
                                assistant.envCwd,
                                assistant.toolExecTimeout,
                                conversationId = conversationId,
                                jobWatcher = envJobWatcher,
                            )
                        )
                    }
                    if (assistant.localTools.contains(LocalToolOption.DatabaseQuery)) {
                        add(createDatabaseQueryTool(database))
                    }
                    if (assistant.localTools.contains(LocalToolOption.Calculator)) {
                        add(createCalculatorTool(context))
                    }
                    add(createWebFetchTool())
                    if (assistant.localTools.contains(LocalToolOption.TaskTools)) {
                        addAll(createTaskTools())
                    }
                    if (assistant.enableTaskTimer) {
                        add(createTaskTimerTool(timerBridge))
                    }
                    if (assistant.enabledSkills.isNotEmpty()) {
                        addAll(
                            createSkillTools(
                                enabledSkills = assistant.enabledSkills,
                                allSkills = skillManager.listSkills(),
                                skillManager = skillManager,
                            )
                        )
                    }
                    // 对齐上游：MCP 工具名带服务器名前缀，且校验服务器名（仅字母数字），非法名直接报错返回
                    mcpManager.getAllAvailableTools().also { allTools ->
                        val invalidNames = allTools
                            .map { it.second }
                            .distinct()
                            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
                        if (invalidNames.isNotEmpty()) {
                            addError(
                                error = IllegalStateException(
                                    context.getString(
                                        R.string.error_mcp_invalid_server_name,
                                        invalidNames.joinToString(", ")
                                    )
                                ),
                                conversationId = conversationId,
                            )
                            return
                        }
                    }.forEach { (serverId, serverName, tool) ->
                        add(
                            Tool(
                                name = "mcp__${serverName}__${tool.name}",
                                description = tool.description ?: "",
                                parameters = { tool.inputSchema },
                                needsApproval = { tool.needsApproval },
                                execute = {
                                    mcpManager.callTool(serverId, tool.name, it.jsonObject)
                                },
                            )
                        )
                    }
                    addAll(pluginManager.tools(assistant.enabledPlugins, conversationId, assistant.id))
                }.let { built ->
                    if (assistant.localTools.contains(LocalToolOption.Codemode)) {
                        built + createCodemodeTool({ built }, assistant.toolExecTimeout.toLong())
                    } else built
                },
            ).onCompletion { cause ->
                RhLog.i("chat", conversationId, "generateText flow onCompletion cause=${cause?.javaClass?.simpleName}:${cause?.message}")
                // 取消前台服务；通知由 ChatNotificationManager 通过 AppEventBus 消费
                fgJob?.cancel()
                stopGenerationForeground()

                // 生成结束时尚未到 step 边界的插件消息：非临时的补进会话，临时消息丢弃
                val leftoverPlugin = drainPluginStepMessages(conversationId)
                    .filterNot { msg -> msg.annotations.any { it is UIMessageAnnotation.PluginEphemeral } }
                if (leftoverPlugin.isNotEmpty()) {
                    val current = getConversationFlow(conversationId).value
                    updateConversation(
                        conversationId,
                        current.copy(messageNodes = current.messageNodes + leftoverPlugin.map { it.toMessageNode() })
                    )
                }

                // 可能被取消了，或者意外结束，兜底更新
                val updatedConversation = getConversationFlow(conversationId).value.copy(
                    messageNodes = getConversationFlow(conversationId).value.messageNodes.map { node ->
                        node.copy(messages = node.messages.map { it.finishReasoning() })
                    },
                    updateAt = Instant.now()
                )
                updateConversation(conversationId, updatedConversation)
                // 生成收尾的 reasoning 状态也要落库（成功时随后还有全量保存，失败/取消时靠这次）
                enqueueCheckpoint(conversationId)

                // 生成结束：取消 Live Update 通知，后台时发送完成通知
                appEventBus.emit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        contentPreview = updatedConversation.currentMessages.lastOrNull()
                            ?.toText()?.take(50)?.trim() ?: "",
                    )
                )
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        // 回传补的收尾消息只发给模型，按固定 id 剔除；插件临时注入也不写回会话（界面不显示）
                        val visibleMessages = chunk.messages.filterNot {
                            it.id == ENVJOB_TAIL_NOTICE_ID ||
                                it.annotations.any { a -> a is UIMessageAnnotation.PluginEphemeral }
                        }
                        val updatedConversation = getConversationFlow(conversationId).value
                            .updateCurrentMessages(visibleMessages)
                        updateConversation(conversationId, updatedConversation)

                        // 前台时停止前台 Service（用户切回来了）
                        if (isForeground.value) {
                            stopGenerationForeground()
                        }

                        // 通知等边缘副作用由 ChatNotificationManager 消费；
                        // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                        visibleMessages.lastOrNull()?.let { lastMessage ->
                            appEventBus.tryEmit(
                                AppEvent.ChatGenerationUpdate(conversationId, lastMessage, senderName)
                            )
                        }
                    }
                    is GenerationChunk.Checkpoint -> {
                        // 一轮（模型调用 / 工具批）已结束：更新内存后落一次检查点
                        val visibleMessages = chunk.messages.filterNot {
                            it.id == ENVJOB_TAIL_NOTICE_ID ||
                                it.annotations.any { a -> a is UIMessageAnnotation.PluginEphemeral }
                        }
                        val updatedConversation = getConversationFlow(conversationId).value
                            .updateCurrentMessages(visibleMessages)
                        updateConversation(conversationId, updatedConversation)
                        enqueueCheckpoint(conversationId)
                    }
                }
            }
        }.onFailure {
            RhLog.e("chat", conversationId, "generate failed: ${it.javaClass.simpleName}: ${it.message}")
            // 兜底取消 Live Update 通知（生成开始前失败时 onCompletion 不会执行）
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))

            // 取消前台服务
            stopGenerationForeground()

            // 把内存里已有的步骤落库，避免进程退出后整轮丢失
            enqueueCheckpoint(conversationId)

            it.printStackTrace()
            addError(it, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            RhLog.i("chat", conversationId, "generate completed successfully")
            val finalConversation = getConversationFlow(conversationId).value.let { conversation ->
                conversation.copy(
                    messageNodes = conversation.messageNodes
                        .map { node -> node.copy(messages = AcpAdapter.stripAcpTags(node.messages)) }
                        .filterNot { node ->
                            node.messages.getOrNull(node.selectIndex)?.isSilentReply() == true ||
                                node.messages.lastOrNull()?.isSilentReply() == true
                        }
                )
            }
            saveConversation(conversationId, finalConversation)

            launchWithConversationReference(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
            appScope.launch(Dispatchers.IO) {
                summarizeMemory(finalConversation, reason = "turn")
            }
        }
    }

    // ---- 检查无效消息 ----

    private fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // 移除无效 tool (未执行的 Tool)
        messagesNodes = messagesNodes.mapIndexed { _, node ->
            // Check for Tool type with non-executed tools
            val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

            if (hasPendingTools) {
                // Keep messages that are ready to resume, such as approved/denied/answered tools.
                val hasResumableTool = node.currentMessage.getTools().any {
                    !it.isExecuted && it.approvalState.canResumeToolExecution()
                }
                if (hasResumableTool) {
                    return@mapIndexed node
                }

                // If all tools are executed, it's valid
                val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                    return@mapIndexed node
                }

                // Remove messages that still have unresolved tool approvals.
                return@mapIndexed node.copy(
                    messages = node.messages.filter { it.id != node.currentMessage.id },
                    selectIndex = node.selectIndex - 1
                )
            }
            node
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        updateConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied("Generation cancelled by user")
        )
    }

    /**
     * 进程被杀后重新打开会话时的恢复：
     * 最后一条助手消息里可能残留“执行到一半”的工具调用，没人会再填结果，UI 就永远转圈。
     * - Pending（等用户审批）：不动，等用户处理
     * - Auto（随进程一起被杀）：标记为 interrupted，给模型一个明确的失败结果
     * - Approved/Denied/Answered：保留，交给 GenerationHandler 继续执行
     * 处理完自动续跑一次，让模型接着干。
     */
    fun recoverInterruptedGeneration(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        if (session.isGenerating) return

        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                val conversation = getConversationFlow(conversationId).value
                val lastNode = conversation.messageNodes.lastOrNull() ?: return@launch
                if (lastNode.role != MessageRole.ASSISTANT) return@launch

                val lastMessage = lastNode.currentMessage
                val unfinished = lastMessage.getTools().filter { !it.isExecuted }
                if (unfinished.isEmpty()) return@launch
                val hasPending = unfinished.any { it.isPending }

                val updatedParts = lastMessage.parts.map { part ->
                    if (part is UIMessagePart.Tool &&
                        !part.isExecuted &&
                        part.approvalState is ToolApprovalState.Auto
                    ) {
                        part.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    """{"status":"interrupted","error":"App process was killed before this tool finished."}"""
                                )
                            ),
                            approvalState = ToolApprovalState.Denied("Interrupted by app restart")
                        )
                    } else {
                        part
                    }
                }
                val updatedMessage = lastMessage.copy(parts = updatedParts).finishReasoning()
                val updatedConversation = conversation.copy(
                    messageNodes = conversation.messageNodes.dropLast(1) + lastNode.copy(
                        messages = lastNode.messages.map { message ->
                            if (message.id == lastMessage.id) updatedMessage else message
                        }
                    )
                )
                saveConversation(conversationId, updatedConversation)

                // 还有工具在等用户审批：先把同批被中断的 Auto 工具收尾，等用户处理
                if (hasPending) {
                    Log.i(TAG, "recoverInterruptedGeneration: pending approval, cleanup only $conversationId")
                    return@launch
                }

                Log.i(TAG, "recoverInterruptedGeneration: resuming $conversationId")
                handleMessageComplete(conversationId)
            } catch (e: Exception) {
                Log.e(TAG, "recoverInterruptedGeneration failed: $conversationId", e)
            }
        }
        session.setJob(job)
        job.start()
    }

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser)
        if (updatedMessage == lastMessage) {
            return
        }

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversation(conversationId, updatedConversation)
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.titleModelId, fallback = settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText() })
                    ),
                ),
                params = backgroundTextGenerationParams(model),
            )

            // 生成完，conversation可能不是最新了；内存态比 DB 新，优先后者
            val latestConversation = sessions[conversationId]?.state?.value
                ?: conversationRepo.getConversationById(conversation.id)
            latestConversation?.let {
                saveConversation(
                    conversationId,
                    it.copy(title = result.message.toText().trim())
                )
            }
        }.onFailure {
            it.printStackTrace()
            addError(
                error = it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckTitleModelSettings,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return@runCatching
            val model = settings.findModelById(settings.suggestionModelId, fallback = settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            withContext(Dispatchers.Main.immediate) {
                sessions[conversationId]?.let { session ->
                    updateConversation(
                        conversationId,
                        session.state.value.copy(chatSuggestions = emptyList())
                    )
                }
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText() }),
                    )
                ),
                params = backgroundTextGenerationParams(model),
            )
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }

            // 内存里的会话可能比 DB 新（taskTimer/新消息还在增量 checkpoint 之前），优先取内存
            val latestConversation = sessions[conversationId]?.state?.value
                ?: conversationRepo.getConversationById(conversationId)
                ?: conversation
            saveConversation(
                conversationId,
                latestConversation.copy(
                    chatSuggestions = suggestions.take(
                        10
                    )
                )
            )
        }.onFailure {
            it.printStackTrace()
        }
    }

    /**
     * 为指定 Assistant 生成回复（群聊用），支持流式回调
     */
    suspend fun generateForAssistant(
        assistant: Assistant,
        settings: Settings,
        prompt: String,
        history: List<UIMessage>,
        conversationId: Uuid? = null,
        generationType: GenerationType = GenerationType.NORMAL,
        promptRole: MessageRole = MessageRole.USER,
        extraSystemMessages: List<UIMessage> = emptyList(),
        maxTokensOverride: Int? = null,
        onChunk: ((String, List<UIMessagePart>?) -> Unit)? = null,
    ): String {
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: error("No model configured for assistant '${assistant.name}'")

        val pendingPluginExtras = conversationId?.let { drainPendingPluginExtras(it) } ?: emptyList()
        val messages = history + extraSystemMessages + pendingPluginExtras + if (prompt.isBlank()) {
            emptyList()
        } else {
            listOf(UIMessage(
                role = promptRole,
                parts = listOf(UIMessagePart.Text(prompt)),
            ))
        }
        var result = ""

        // MCP 工具：对齐上游校验服务器名（仅字母数字），非法名直接报错返回
        val mcpTools = mcpManager.getAllAvailableTools()
        val invalidMcpNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidMcpNames.isNotEmpty()) {
            addError(
                error = IllegalStateException(
                    context.getString(
                        R.string.error_mcp_invalid_server_name,
                        invalidMcpNames.joinToString(", ")
                    )
                ),
                conversationId = conversationId,
            )
            return ""
        }

        generationHandler.generateText(
            settings = settings,
            model = model,
            messages = messages,
            assistant = assistant,
            generationType = generationType,
            conversationId = conversationId,
            memories = if (assistant.useGlobalMemory) {
                memoryRepository.getGlobalMemories()
            } else {
                memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
            },
            tools = buildList {
                if (assistant.localTools.contains(LocalToolOption.FileTools)) {
                    addAll(createFileTools(context))
                }
                if (assistant.enableWebSearch) {
                    addAll(createSearchTools(settings))
                }
                if (settings.exposeCompressionTools && conversationId != null) {
                    addAll(
                        createAcpTools(
                            conversationId = conversationId,
                            conversationRepo = conversationRepo,
                            acpRuntime = acpRuntime,
                            settings = settings,
                        )
                    )
                }
                addAll(localTools.getTools(assistant.localTools))
                if (assistant.localTools.contains(LocalToolOption.ShellTools)) {
                    addAll(createShellTools())
                }
                if (assistant.localTools.contains(LocalToolOption.ContainerTools)) {
                    addAll(
                        createEnvTools(
                            context,
                            assistant.envTarget,
                            assistant.envCwd,
                            assistant.toolExecTimeout,
                            conversationId = conversationId,
                            jobWatcher = envJobWatcher,
                        )
                    )
                }
                if (assistant.localTools.contains(LocalToolOption.DatabaseQuery)) {
                    add(createDatabaseQueryTool(database))
                }
                if (assistant.localTools.contains(LocalToolOption.Calculator)) {
                    add(createCalculatorTool(context))
                }
                add(createWebFetchTool())
                if (assistant.localTools.contains(LocalToolOption.TaskTools)) {
                    addAll(createTaskTools())
                }
                if (assistant.enabledSkills.isNotEmpty()) {
                    addAll(
                        createSkillTools(
                            enabledSkills = assistant.enabledSkills,
                            allSkills = skillManager.listSkills(),
                            skillManager = skillManager,
                        )
                    )
                }
                mcpTools.forEach { (serverId, serverName, tool) ->
                    add(
                        Tool(
                            name = "mcp__${serverName}__${tool.name}",
                            description = tool.description ?: "",
                            parameters = { tool.inputSchema },
                            needsApproval = { tool.needsApproval },
                            execute = {
                                mcpManager.callTool(serverId, tool.name, it.jsonObject)
                            },
                        )
                    )
                }
                addAll(pluginManager.tools(assistant.enabledPlugins, conversationId, assistant.id))
            }.let { built ->
                if (assistant.localTools.contains(LocalToolOption.Codemode)) {
                    built + createCodemodeTool({ built }, assistant.toolExecTimeout.toLong())
                } else built
            },
            pluginPromptSections = pluginManager.promptSections(assistant.enabledPlugins),
            pluginEvents = pluginManager.eventSink(assistant.enabledPlugins),
            pluginInjectProvider = { conversationId?.let { drainPluginStepMessages(it) } ?: emptyList() },
            inputTransformers = buildList {
                addAll(inputTransformers)
                add(templateTransformer)
                addAll(pluginManager.inputTransformers(assistant.enabledPlugins))
            },
            outputTransformers = outputTransformers + pluginManager.outputTransformers(assistant.enabledPlugins),
            // 官方 /gen length=：临时覆盖响应长度（TempResponseLength 语义），用完即弃
            maxTokensOverride = maxTokensOverride,
        ).collect { chunk ->
            when (chunk) {
                is GenerationChunk.Messages -> {
                    val lastMsg = chunk.messages.lastOrNull()
                    val text = lastMsg?.toText() ?: ""
                    result = text
                    onChunk?.invoke(text, lastMsg?.parts)
                }
                is GenerationChunk.Checkpoint -> Unit
            }
        }

        return result
    }

    /**
     * 主动压缩：忽略阈值，立刻压一次（压掉可用区间的约一半）。
     * 返回是否写入了新摘要。
     */
    suspend fun compressNow(conversationId: Uuid): Boolean {
        val settings = settingsStore.settingsFlow.value
        if (!settings.contextCompressionEnabled) return false
        val conversation = getConversationFlow(conversationId).value
        val messages = conversation.currentMessages
        if (messages.isEmpty()) return false
        val assistant = settings.getAssistantById(conversation.assistantId)
            ?: settings.getCurrentAssistant()
        val acpConfig = settings.toAcpConfig()

        // 和生成时同一条 ACP 管线：refs → prune → recommend，拿到可压缩区间。
        val ranges = acpRuntime.planCompression(conversationId, messages, acpConfig)
        if (ranges.isEmpty()) return false
        val state = acpRuntime.loadState(conversationId)

        // 手动压缩最多取 3 段（按体积），按原始顺序提交，避免一次按钮触发太多摘要调用。
        val chosen = ranges.withIndex()
            .sortedByDescending { it.value.tokens }
            .take(3)
            .sortedBy { it.index }
            .map { it.value }

        val model = settings.findModelById(settings.compressModelId)
            ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: settings.getCurrentChatModel()
            ?: return false
        val provider = model.findProvider(settings.providers) ?: return false
        val providerHandler = providerManager.getProviderByType(provider)
        val target = (settings.contextWindowTokens.toLong() * settings.compressTargetPercent / 100)
            .toInt().coerceAtLeast(2_000)

        val specs = mutableListOf<me.rerere.rikkahub.acp.core.AcpPipeline.RangeSpec>()
        for (range in chosen) {
            val startRaw = state.messageRefs.byRef[range.startRef] ?: continue
            val endRaw = state.messageRefs.byRef[range.endRef] ?: continue
            val startBase = me.rerere.rikkahub.acp.core.baseIdOf(startRaw)
            val endBase = me.rerere.rikkahub.acp.core.baseIdOf(endRaw)
            val startIndex = messages.indexOfFirst { it.id.toString() == startBase }
            val endIndex = messages.indexOfFirst { it.id.toString() == endBase }
            if (startIndex < 0 || endIndex < startIndex) continue
            val chunk = messages.subList(startIndex, endIndex + 1)
            val summary = runCatching {
                val prompt = settings.compressPrompt.applyPlaceholders(
                    "content" to chunk.joinToString("\n\n") { it.summaryAsText() },
                    "target_tokens" to target.toString(),
                    "additional_context" to "",
                    "locale" to Locale.getDefault().displayName,
                )
                providerHandler.generateText(
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(model),
                ).message.toText().trim()
            }.getOrNull()
            if (summary.isNullOrBlank()) {
                Log.w(TAG, "compressNow: summary failed for ${range.startRef}..${range.endRef}")
                continue
            }
            val topic = chunk.firstOrNull { it.role == MessageRole.USER }
                ?.toText()?.lineSequence()?.firstOrNull()?.take(40).orEmpty()
            specs += me.rerere.rikkahub.acp.core.AcpPipeline.RangeSpec(
                startRef = range.startRef,
                endRef = range.endRef,
                summary = summary,
                topic = topic,
            )
        }
        if (specs.isEmpty()) return false
        val result = acpRuntime.applyCompression(conversationId, messages, acpConfig, specs)
        Log.i(TAG, "compressNow(acp): blocks=${result.blocksCreated} errors=${result.errors}")
        return result.blocksCreated > 0
    }

    // ---- 压缩对话历史 ----

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> = runCatching {
        val settings = settingsStore.settingsFlow.first()
        runCatching {
            val assistant = settings.getAssistantById(conversation.assistantId) ?: return@runCatching
            if (assistant.enableMemory) {
                val store = PiMemoryStore(PiMemoryPaths.dir(context, assistant))
                PiMemorySummary.appendHandoff(store, conversation.id.toString().take(8))
            }
        }
        val model = settings.findModelById(settings.compressModelId)
            ?: settings.getCurrentChatModel()
            ?: throw IllegalStateException("No model available for compression")
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")

        val providerHandler = providerManager.getProviderByType(provider)

        val maxMessagesPerChunk = 256
        val allMessages = conversation.currentMessages

        // Split messages into those to compress and those to keep
        val messagesToCompress: List<UIMessage>
        val messagesToKeep: List<UIMessage>

        if (keepRecentMessages > 0 && allMessages.size > keepRecentMessages) {
            messagesToCompress = allMessages.dropLast(keepRecentMessages)
            messagesToKeep = allMessages.takeLast(keepRecentMessages)
        } else if (keepRecentMessages > 0) {
            // Not enough messages to compress while keeping recent ones
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        } else {
            messagesToCompress = allMessages
            messagesToKeep = emptyList()
        }

        fun splitMessages(messages: List<UIMessage>): List<List<UIMessage>> {
            if (messages.size <= maxMessagesPerChunk) return listOf(messages)
            val mid = messages.size / 2
            val left = splitMessages(messages.subList(0, mid))
            val right = splitMessages(messages.subList(mid, messages.size))
            return left + right
        }

        suspend fun compressMessages(messages: List<UIMessage>): String {
            val contentToCompress = AcpAdapter.stripAcpTags(
                messages.joinToString("\n\n") { it.summaryAsText() }
            )
            val prompt = settings.compressPrompt.applyPlaceholders(
                "content" to contentToCompress,
                "target_tokens" to targetTokens.toString(),
                "additional_context" to if (additionalPrompt.isNotBlank()) {
                    "Additional instructions from user: $additionalPrompt"
                } else "",
                "locale" to Locale.getDefault().displayName
            )

            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt)),
                params = backgroundTextGenerationParams(model),
            )

            return result.message.toText().trim().takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        val compressedSummaries = coroutineScope {
            splitMessages(messagesToCompress)
                .map { chunk -> async { compressMessages(chunk) } }
                .awaitAll()
        }

        // Create new conversation with compressed history as multiple user messages + kept messages
        val newMessageNodes = buildList {
            compressedSummaries.forEach { summary ->
                add(UIMessage.user(summary).toMessageNode())
            }
            addAll(messagesToKeep.map { it.toMessageNode() })
        }
        val newConversation = conversation.copy(
            messageNodes = newMessageNodes,
            chatSuggestions = emptyList(),
        )

        saveConversation(conversationId, newConversation)
    }

    // 通知已迁移至 ChatNotificationManager（通过 AppEventBus 通信）

    private suspend fun createWorkspaceToolsIfReady(workspaceId: String?, cwd: String? = null): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd)
    }

    // 通知已迁移至 ChatNotificationManager（通过 AppEventBus 通信）

    // region Foreground Service — 后台生成时保持进程存活

    private fun startGenerationForeground(title: String, conversationId: String) {
        val intent = Intent(context, GenerationForegroundService::class.java).apply {
            action = GenerationForegroundService.ACTION_START
            putExtra(GenerationForegroundService.EXTRA_TITLE, title)
            putExtra(GenerationForegroundService.EXTRA_CONVERSATION_ID, conversationId)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private fun updateGenerationForeground(text: String) {
        val intent = Intent(context, GenerationForegroundService::class.java).apply {
            action = GenerationForegroundService.ACTION_UPDATE
            putExtra(GenerationForegroundService.EXTRA_TEXT, text.take(200))
        }
        context.startService(intent)
    }

    private fun stopGenerationForeground() {
        val intent = Intent(context, GenerationForegroundService::class.java).apply {
            action = GenerationForegroundService.ACTION_STOP
        }
        context.startService(intent)
    }

    // endregion

    private fun getPendingIntent(context: Context, conversationId: Uuid): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        return PendingIntent.getActivity(
            context,
            conversationId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // ---- 对话状态更新 ----

    private fun enqueueCheckpoint(conversationId: Uuid) {
        pendingCheckpoints.add(conversationId)
        checkpointSignal.trySend(Unit)
    }

    /** 增量落库：只写尾部节点 + 会话行，避免长会话全量重写。 */
    private suspend fun persistCheckpointNow(conversationId: Uuid) {
        val conversation = sessions[conversationId]?.state?.value ?: return
        if (conversation.messageNodes.isEmpty()) return
        if (!conversationRepo.existsConversationById(conversationId)) return
        conversationRepo.persistCheckpoint(conversation)
    }

    private fun updateConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        checkFilesDelete(conversation, session.state.value)
        session.state.value = conversation
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val current = getConversationFlow(conversationId).value
        updateConversation(conversationId, update(current))
    }

    /**
     * 文件夹内是否存在正在生成回复的会话（对齐上游行为）。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹前，先把内存中归属该文件夹的活跃 session folderId 置空，
     * 避免后续整对象保存写回一个已被删除的 folder_id（对齐上游 deleteFolder 语义）。
     */
    fun clearFolderFromSessions(folderId: Uuid) {
        sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val newFiles = newConversation.files
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        // 静默回复整条丢弃：即使收尾任务被打断/取消，也不让它落库、进历史
        val sanitized = conversation.copy(
            messageNodes = conversation.messageNodes.filterNot { node ->
                node.messages.getOrNull(node.selectIndex)?.isSilentReply() == true
            }
        )
        val exists = conversationRepo.existsConversationById(sanitized.id)
        if (!exists && sanitized.title.isBlank() && sanitized.messageNodes.isEmpty()) {
            return // 新会话且为空时不保存
        }

        val updatedConversation = sanitized.copy()
        withContext(Dispatchers.Main.immediate) {
            updateConversation(conversationId, updatedConversation)
        }

        if (!exists) {
            conversationRepo.insertConversation(updatedConversation)
        } else {
            conversationRepo.updateConversation(updatedConversation)
        }
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                generationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = translationText)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = preprocessUserInputParts(parts, assistant)
        var edited = false

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (!node.messages.any { it.id == messageId }) {
                return@map node
            }
            edited = true

            node.copy(
                messages = node.messages + UIMessage(
                    role = node.role,
                    parts = processedParts,
                ),
                selectIndex = node.messages.size
            )
        }

        if (!edited) return

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            }
                        )
                    }
                )
            }

        val forkConversation = Conversation(
            id = Uuid.random(),
            assistantId = currentConversation.assistantId,
            messageNodes = copiedNodes,
            customSystemPrompt = currentConversation.customSystemPrompt,
            modeInjectionIds = currentConversation.modeInjectionIds,
            lorebookIds = currentConversation.lorebookIds,
        )

        saveConversation(forkConversation.id, forkConversation)
        // 分叉不复制压缩状态下，新会话会把整段历史原样发给模型
        acpRuntime.copyStateForFork(
            sourceId = currentConversation.id,
            targetId = forkConversation.id,
            messages = forkConversation.currentMessages,
        )
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.id == nodeId) {
                node.copy(selectIndex = selectIndex)
            } else {
                node
            }
        }

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)

        if (updatedConversation == null) {
            if (failIfMissing) {
                throw NotFoundException("Message not found")
            }
            return
        }

        saveConversation(conversationId, updatedConversation)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        // 同步清理群聊 speakerMap，避免残留已删除节点的发言人映射
        return conversation.copy(
            messageNodes = updatedNodes,
            speakerMap = conversation.speakerMap.filterKeys { id -> updatedNodes.any { it.id == id } },
        )
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = null)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid) {
        RhLog.w("chat", conversationId, "stopGeneration called by user")
        val job = sessions[conversationId]?.getJob()
        if (job != null) {
            job.cancel()
            runCatching { job.join() }
            finishInterruptedPendingTools(conversationId)
        }
        // 用户点的是「中断」：若之前排了话，直接发出去，别把输入丢了
        flushInterjections(conversationId)
    }
}
