package me.rerere.rikkahub.plugin

import android.content.Context
import android.util.Base64
import android.util.Log
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.plugin.api.PluginAi
import me.rerere.rikkahub.plugin.api.PluginAiChatRequest
import me.rerere.rikkahub.plugin.api.PluginAiResult
import me.rerere.rikkahub.plugin.api.PluginApi
import me.rerere.rikkahub.plugin.api.PluginAsyncTool
import me.rerere.rikkahub.plugin.api.PluginAssistants
import me.rerere.rikkahub.plugin.api.PluginAssistantsResult
import me.rerere.rikkahub.plugin.api.PluginAttachment
import me.rerere.rikkahub.plugin.api.PluginAttachmentResult
import me.rerere.rikkahub.plugin.api.PluginContext
import me.rerere.rikkahub.plugin.api.PluginFileInfo
import me.rerere.rikkahub.plugin.api.PluginFiles
import me.rerere.rikkahub.plugin.api.PluginFileWriter
import me.rerere.rikkahub.plugin.api.PluginHttpRequest
import me.rerere.rikkahub.plugin.api.PluginHttpResponse
import me.rerere.rikkahub.plugin.api.PluginHttpResult
import me.rerere.rikkahub.plugin.api.PluginHttpStreamHandle
import me.rerere.rikkahub.plugin.api.PluginHttpStreamInfo
import me.rerere.rikkahub.plugin.api.PluginHttpStreamListener
import me.rerere.rikkahub.plugin.api.PluginPart
import me.rerere.rikkahub.plugin.api.PluginSession
import me.rerere.rikkahub.plugin.api.PluginSessionMessagesRequest
import me.rerere.rikkahub.plugin.api.PluginSessionResult
import me.rerere.rikkahub.plugin.api.PluginSettings
import me.rerere.rikkahub.plugin.api.PluginStorage
import me.rerere.rikkahub.plugin.api.PluginTool
import me.rerere.rikkahub.plugin.api.PluginTransformer
import me.rerere.rikkahub.plugin.api.RikkaPlugin
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

private const val DEX_TAG = "DexPluginRuntime"
private const val DEX_TRANSFORMER_TIMEOUT_MS = 5_000L
private const val DEX_ASYNC_TOOL_TIMEOUT_MS = 600_000L
private const val DEX_MAX_TIMER_DELAY_MS = 24 * 60 * 60 * 1000L

private fun PluginSavedFileMeta.toApiInfo(): PluginFileInfo = PluginFileInfo(
    id = id,
    url = url,
    fileName = fileName,
    mime = mime,
    size = size,
)

private data class DexEventHandler(
    val event: String,
    val handler: (String) -> Unit,
)

private data class DexToolMeta(
    val name: String,
    val description: String,
    val parametersJson: String,
)

private data class DexAsyncToolOutcome(
    val parts: List<PluginPart>?,
    val error: String?,
)

/**
 * Kotlin/dex 插件运行时：用 DexClassLoader 从插件目录加载 plugin.dex/plugin.jar/plugin.apk，
 * 反射实例化 manifest.entry 指定的 RikkaPlugin 并 activate。
 * 能力与 JS 运行时对齐：工具、提示词、事件、日志、存储、设置、定时器、fetch、transformer。
 */
internal class DexPluginRuntime(
    override val manifest: PluginManifest,
    private val context: Context,
    private val pluginDir: File,
    private val cacheDir: File,
    private val dataDir: File,
    private val json: Json,
    private val isActive: () -> Boolean = { true },
    private val hostBridge: PluginHostBridge,
    private val sessionServiceProvider: () -> PluginSessionService,
    private val aiServiceProvider: () -> PluginAiService,
) : PluginRuntime {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "plugin-${manifest.id}-dex").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val networkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()
    private val toolDefs = LinkedHashMap<String, PluginTool>()
    private val asyncToolDefs = LinkedHashMap<String, PluginAsyncTool>()
    private val toolCallSeq = AtomicLong(0)
    private val pendingAsyncToolCalls = ConcurrentHashMap<Long, CompletableDeferred<DexAsyncToolOutcome>>()
    private val promptRegs = mutableListOf<PluginPromptEntry>()
    private val eventHandlers = LinkedHashMap<String, DexEventHandler>()
    private val eventSeq = AtomicLong(0)
    private val inputTransformers = mutableListOf<PluginTransformer>()
    private val outputTransformers = mutableListOf<PluginTransformer>()
    private val timerFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val timerSeq = AtomicLong(0)
    private val streamJobs = ConcurrentHashMap<String, Job>()
    private val streamSeq = AtomicLong(0)
    private val aiSeq = AtomicLong(0)
    private val assistantSeq = AtomicLong(0)

    private val storageService = PluginStorageService(manifest.id, dataDir, json, DEX_TAG)
    private val settingsService = PluginSettingsService(manifest, dataDir, json, DEX_TAG)
    private val fileService = PluginFileService(context, manifest.id)

    @Volatile
    private var toolMetas: List<DexToolMeta> = emptyList()

    @Volatile
    private var promptEntries: List<PluginPromptEntry> = emptyList()

    @Volatile
    private var registeredEvents: Set<String> = emptySet()

    @Volatile
    private var inputTransformerCount: Int = 0

    @Volatile
    private var outputTransformerCount: Int = 0

    @Volatile
    private var plugin: RikkaPlugin? = null

    @Volatile
    private var classLoader: DexClassLoader? = null

    @Volatile
    private var closed = false

    @Volatile
    private var activeCallContext: PluginCallContext? = null

    @Volatile
    override var lastError: String? = null
        private set

    override val dirName: String get() = pluginDir.name
    override val toolCount: Int get() = toolMetas.size
    override val promptCount: Int get() = promptEntries.size
    override val handlesInputTransformer: Boolean get() = lastError == null && inputTransformerCount > 0
    override val handlesOutputTransformer: Boolean get() = lastError == null && outputTransformerCount > 0

    override suspend fun start() {
        withContext(dispatcher) {
            try {
                if (!PluginValidation.validClassName(manifest.entry)) {
                    error("非法 entry 类名: ${manifest.entry}")
                }
                settingsService.load()
                val dexFile = resolveDexFile()
                val workDir = File(cacheDir, "plugin-dex/${manifest.id}")
                if (!workDir.exists() && !workDir.mkdirs()) error("无法创建插件缓存目录")
                val codeDir = File(workDir, "code")
                val codeFiles = prepareCodeFiles(dexFile, codeDir)
                val oatDir = File(workDir, "oat").apply { if (!exists()) mkdirs() }
                val dexPath = codeFiles.joinToString(File.pathSeparator) { it.absolutePath }
                val loader = DexClassLoader(dexPath, oatDir.absolutePath, null, javaClass.classLoader)
                val clazz = Class.forName(manifest.entry, true, loader)
                if (!RikkaPlugin::class.java.isAssignableFrom(clazz)) {
                    error("entry 未实现 RikkaPlugin: ${manifest.entry}")
                }
                val instance = clazz.getDeclaredConstructor().newInstance() as RikkaPlugin
                plugin = instance
                classLoader = loader
                instance.activate(ContextImpl())
                lastError = null
            } catch (t: Throwable) {
                lastError = t.message ?: t.toString()
                plugin = null
                classLoader = null
                Log.w(DEX_TAG, "plugin ${manifest.id} dex start failed: $lastError")
            }
            synchronized(lock) {
                toolMetas = toolDefs.values.map { DexToolMeta(it.name, it.description, it.parametersJson) } +
                    asyncToolDefs.values.map { DexToolMeta(it.name, it.description, it.parametersJson) }
                promptEntries = promptRegs.toList()
                registeredEvents = eventHandlers.values.map { it.event }.toSet()
                inputTransformerCount = inputTransformers.size
                outputTransformerCount = outputTransformers.size
            }
            Log.i(
                DEX_TAG,
                "plugin ${manifest.id} loaded (dex): tools=${toolMetas.size} prompts=${promptEntries.size} " +
                    "events=${registeredEvents.size} transformers=${inputTransformerCount + outputTransformerCount} " +
                    "err=$lastError"
            )
        }
    }

    /**
     * APK/JAR 可能是 multidex：把 classes*.dex 全部解出来，按 path list 交给 DexClassLoader。
     * 普通 .dex 或解压失败时退回单文件复制。
     */
    private fun prepareCodeFiles(dexFile: File, codeDir: File): List<File> {
        if (codeDir.exists()) codeDir.deleteRecursively()
        if (!codeDir.mkdirs() && !codeDir.isDirectory) error("无法创建插件代码缓存目录")
        val isArchive = dexFile.name.endsWith(".apk", ignoreCase = true) ||
            dexFile.name.endsWith(".jar", ignoreCase = true) ||
            dexFile.name.endsWith(".zip", ignoreCase = true)
        if (isArchive) {
            val extracted = runCatching {
                val files = mutableListOf<File>()
                java.util.zip.ZipFile(dexFile).use { zip ->
                    val dexEntries = zip.entries().asSequence()
                        .filter { it.name.matches(Regex("""classes\d*\.dex""")) }
                        .sortedBy { it.name }
                        .toList()
                    for (entry in dexEntries) {
                        val out = File(codeDir, entry.name)
                        zip.getInputStream(entry).use { input ->
                            out.outputStream().use { output -> input.copyTo(output) }
                        }
                        out.setReadOnly()
                        files += out
                    }
                }
                files
            }.getOrElse { emptyList() }
            if (extracted.isNotEmpty()) return extracted
        }
        val codeFile = File(codeDir, dexFile.name)
        dexFile.copyTo(codeFile, overwrite = true)
        codeFile.setReadOnly()
        return listOf(codeFile)
    }

    private fun resolveDexFile(): File {
        if (manifest.dex.isNotBlank()) {
            val file = File(pluginDir, manifest.dex)
            if (!isInside(pluginDir, file) || !file.isFile) error("dex file not found: ${manifest.dex}")
            return file
        }
        for (name in PluginValidation.DEX_CANDIDATES) {
            val file = File(pluginDir, name)
            if (isInside(pluginDir, file) && file.isFile) return file
        }
        error("dex file not found（需要 plugin.dex / plugin.jar / plugin.apk 或 manifest.dex）")
    }

    private fun isInside(root: File, file: File): Boolean = runCatching {
        file.canonicalFile.path.startsWith(root.canonicalFile.path + File.separator)
    }.getOrDefault(false)

    private fun jsonValueToText(element: JsonElement?): String? = when (element) {
        null, is JsonNull -> null
        is JsonPrimitive -> element.contentOrNull ?: element.toString()
        else -> element.toString()
    }

    private fun requirePermission(name: String) {
        if (name !in manifest.permissions) throw SecurityException("permission denied: $name")
    }

    private fun resolveContextConversationId(raw: String?): Uuid? {
        if (raw.isNullOrBlank()) return activeCallContext?.conversationId
        return runCatching { Uuid.parse(raw) }.getOrElse { throw IllegalArgumentException("invalid conversationId") }
    }

    private fun callContextFromPayload(payloadJson: String): PluginCallContext? {
        val payload = runCatching { json.parseToJsonElement(payloadJson).jsonObject }.getOrNull() ?: return null
        val cid = (payload["conversationId"] as? JsonPrimitive)?.contentOrNull
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        val aid = (payload["assistantId"] as? JsonPrimitive)?.contentOrNull
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        return if (cid != null || aid != null) PluginCallContext(cid, aid) else null
    }

    private fun scheduleTimer(delayMs: Long, repeat: Boolean, callback: () -> Unit): String {
        if (closed) throw IllegalStateException("plugin closed")
        val id = "t" + timerSeq.incrementAndGet()
        val delay = delayMs.coerceIn(0L, DEX_MAX_TIMER_DELAY_MS).toInt()
        timerFutures.remove(id)?.cancel(false)
        val future = schedulePluginTimer(delay, repeat) fire@{
            if (closed) return@fire
            if (!repeat) timerFutures.remove(id)
            if (!isActive()) return@fire
            runCatching {
                executor.execute {
                    if (closed) return@execute
                    runCatching { callback() }.onFailure {
                        Log.w(DEX_TAG, "plugin ${manifest.id} timer failed: ${it.message}")
                    }
                }
            }.onFailure {
                Log.w(DEX_TAG, "plugin ${manifest.id} schedule timer callback failed: ${it.message}")
            }
        }
        timerFutures[id] = future
        return id
    }

    private fun dispatchFetchCallback(callback: (PluginHttpResult) -> Unit, outcome: PluginHttpResult) {
        if (closed) return
        runCatching {
            executor.execute {
                if (closed) return@execute
                runCatching { callback(outcome) }.onFailure {
                    Log.w(DEX_TAG, "plugin ${manifest.id} fetch callback failed: ${it.message}")
                }
            }
        }.onFailure {
            Log.w(DEX_TAG, "plugin ${manifest.id} dispatch fetch callback failed: ${it.message}")
        }
    }

    private inner class ContextImpl : PluginContext {
        override val pluginId: String = manifest.id
        override val apiVersion: Int = PluginApi.VERSION

        override val storage: PluginStorage = object : PluginStorage {
            override fun get(key: String): String? {
                requirePermission("storage")
                return jsonValueToText(storageService.get(key))
            }

            override fun set(key: String, value: String) {
                requirePermission("storage")
                storageService.set(key, JsonPrimitive(value))
            }

            override fun remove(key: String) {
                requirePermission("storage")
                storageService.remove(key)
            }
        }

        override val settings: PluginSettings = object : PluginSettings {
            override fun get(key: String): String? {
                requirePermission("settings")
                if (key.length > 256) throw IllegalArgumentException("invalid settings key")
                return jsonValueToText(settingsService.get(key))
            }

            override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
                requirePermission("settings")
                val value = settingsService.get(key)
                return (value as? JsonPrimitive)?.booleanOrNull ?: defaultValue
            }

            override fun getInt(key: String, defaultValue: Int): Int {
                requirePermission("settings")
                val value = settingsService.get(key) as? JsonPrimitive ?: return defaultValue
                return value.intOrNull
                    ?: value.contentOrNull?.toDoubleOrNull()?.toInt()
                    ?: defaultValue
            }

            override fun all(): Map<String, String> {
                requirePermission("settings")
                return settingsService.all().mapNotNull { (key, value) ->
                    jsonValueToText(value)?.let { key to it }
                }.toMap()
            }
        }

        override val files: PluginFiles = object : PluginFiles {
            override fun save(name: String, bytes: ByteArray, mime: String?): PluginFileInfo {
                requirePermission("files")
                return fileService.save(
                    name = name,
                    mime = mime,
                    text = null,
                    base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                ).toApiInfo()
            }

            override fun saveText(name: String, text: String, mime: String?): PluginFileInfo {
                requirePermission("files")
                return fileService.save(name = name, mime = mime, text = text, base64 = null).toApiInfo()
            }

            override fun begin(name: String, mime: String?): PluginFileWriter {
                requirePermission("files")
                val info = fileService.begin(name, mime)
                return object : PluginFileWriter {
                    override val id: String = info.id
                    override val fileName: String = info.fileName
                    override val mime: String = info.mime

                    override fun append(bytes: ByteArray): Long = fileService.appendBytes(id, bytes)

                    override fun appendText(text: String): Long = fileService.appendText(id, text)

                    override fun appendBase64(base64: String): Long = fileService.appendBase64(id, base64)

                    override fun finish(): PluginFileInfo = fileService.finish(id).toApiInfo()

                    override fun cancel() {
                        fileService.cancel(id)
                    }
                }
            }
        }

        override fun registerTool(tool: PluginTool) {
            if (!PluginValidation.validToolName(tool.name)) {
                error("registerTool: invalid tool name")
            }
            synchronized(lock) {
                asyncToolDefs.remove(tool.name)
                toolDefs[tool.name] = tool
            }
        }

        override fun registerTool(tool: PluginAsyncTool) {
            if (!PluginValidation.validToolName(tool.name)) {
                error("registerTool: invalid tool name")
            }
            synchronized(lock) {
                toolDefs.remove(tool.name)
                asyncToolDefs[tool.name] = tool
            }
        }

        override fun addSystemPromptSection(content: String, id: String, priority: Int) {
            if (content.isBlank()) return
            synchronized(lock) {
                promptRegs.add(PluginPromptEntry(content, priority.coerceIn(-1_000_000, 1_000_000)))
            }
        }

        override fun on(event: String, handler: (String) -> Unit): String {
            if (event !in PLUGIN_EVENT_NAMES) error("on: unknown event: $event")
            val id = "e" + eventSeq.incrementAndGet()
            synchronized(lock) {
                eventHandlers[id] = DexEventHandler(event, handler)
                registeredEvents = eventHandlers.values.map { it.event }.toSet()
            }
            return id
        }

        override fun off(id: String): Boolean {
            synchronized(lock) {
                val removed = eventHandlers.remove(id) != null
                if (removed) registeredEvents = eventHandlers.values.map { it.event }.toSet()
                return removed
            }
        }

        override fun log(message: String) {
            Log.i(DEX_TAG, "[${manifest.id}] $message")
        }

        override fun setTimeout(delayMs: Long, callback: () -> Unit): String =
            scheduleTimer(delayMs, repeat = false, callback = callback)

        override fun setInterval(delayMs: Long, callback: () -> Unit): String =
            scheduleTimer(delayMs, repeat = true, callback = callback)

        override fun clearTimer(id: String) {
            timerFutures.remove(id)?.cancel(false)
        }

        override fun addInputTransformer(transformer: PluginTransformer): Boolean {
            synchronized(lock) { inputTransformers.add(transformer) }
            return true
        }

        override fun addOutputTransformer(transformer: PluginTransformer): Boolean {
            synchronized(lock) { outputTransformers.add(transformer) }
            return true
        }

        override fun fetch(request: PluginHttpRequest, callback: (PluginHttpResult) -> Unit) {
            val payload = buildJsonObject {
                put("url", request.url)
                put("method", request.method)
                if (request.headers.isNotEmpty()) {
                    put("headers", JsonObject(request.headers.mapValues { JsonPrimitive(it.value) }))
                }
                request.body?.let { put("body", it) }
                request.bodyBase64?.let { put("bodyBase64", it) }
                put("followRedirects", request.followRedirects)
                put("maxRedirects", request.maxRedirects)
                put("responseType", request.responseType)
                put("timeoutMs", request.timeoutMs)
            }
            val spec = try {
                parsePluginHttpRequest(manifest, payload)
            } catch (t: Throwable) {
                dispatchFetchCallback(callback, PluginHttpResult.Failure(t.message ?: "fetch failed"))
                return
            }
            networkScope.launch {
                val result = runCatching {
                    withTimeout(spec.timeoutMs.toLong()) {
                        executePluginHttp(manifest, spec)
                    }
                }
                if (closed) return@launch
                val info = result.getOrNull()
                val err = result.exceptionOrNull()
                val outcome = if (info != null) {
                    val headers = (info["headers"] as? JsonObject)?.mapValues {
                        it.value.jsonPrimitive.contentOrNull ?: ""
                    } ?: emptyMap()
                    Log.i(
                        DEX_TAG,
                        "plugin ${manifest.id} fetch ${spec.method} ${spec.url.host}${spec.url.encodedPath} -> ${info["status"]}"
                    )
                    PluginHttpResult.Success(
                        PluginHttpResponse(
                            status = info["status"]?.jsonPrimitive?.intOrNull ?: 0,
                            url = info["url"]?.jsonPrimitive?.contentOrNull ?: spec.url.toString(),
                            redirects = info["redirects"]?.jsonPrimitive?.intOrNull ?: 0,
                            headers = headers,
                            bodyText = info["bodyText"]?.jsonPrimitive?.contentOrNull,
                            bodyBase64 = info["bodyBase64"]?.jsonPrimitive?.contentOrNull,
                        )
                    )
                } else {
                    val message = when (err) {
                        is TimeoutCancellationException -> "timeout after ${spec.timeoutMs}ms"
                        else -> err?.message ?: "fetch failed"
                    }
                    Log.w(
                        DEX_TAG,
                        "plugin ${manifest.id} fetch ${spec.method} ${spec.url.host}${spec.url.encodedPath} failed: $message"
                    )
                    PluginHttpResult.Failure(message)
                }
                dispatchFetchCallback(callback, outcome)
            }
        }

        override fun fetchStream(
            request: PluginHttpRequest,
            listener: PluginHttpStreamListener,
        ): PluginHttpStreamHandle {
            val payload = buildJsonObject {
                put("url", request.url)
                put("method", request.method)
                if (request.headers.isNotEmpty()) {
                    put("headers", JsonObject(request.headers.mapValues { JsonPrimitive(it.value) }))
                }
                request.body?.let { put("body", it) }
                request.bodyBase64?.let { put("bodyBase64", it) }
                put("followRedirects", request.followRedirects)
                put("maxRedirects", request.maxRedirects)
                put("responseType", request.responseType)
                put("timeoutMs", request.timeoutMs)
            }
            val spec = parsePluginHttpRequest(manifest, payload)
            val id = "s${streamSeq.incrementAndGet()}"
            val job = networkScope.launch(start = CoroutineStart.LAZY) {
                val thisJob = coroutineContext[Job]
                suspend fun deliver(block: suspend () -> Unit) {
                    withContext(dispatcher) {
                        if (closed) return@withContext
                        runCatching { block() }.onFailure {
                            Log.w(DEX_TAG, "plugin ${manifest.id} fetchStream callback failed: ${it.message}")
                        }
                    }
                }
                try {
                    streamPluginHttp(manifest, spec) { event ->
                        if (closed) throw CancellationException("plugin closed")
                        deliver {
                            when (event) {
                                is PluginHttpStreamEvent.Open -> listener.onOpen(
                                    PluginHttpStreamInfo(
                                        status = event.status,
                                        url = event.url,
                                        redirects = event.redirects,
                                        headers = event.headers,
                                    )
                                )
                                is PluginHttpStreamEvent.Chunk -> listener.onChunk(event.data)
                                PluginHttpStreamEvent.End -> listener.onEnd()
                            }
                        }
                    }
                    Log.i(
                        DEX_TAG,
                        "plugin ${manifest.id} fetchStream ${spec.method} ${spec.url.host}${spec.url.encodedPath} done"
                    )
                } catch (e: TimeoutCancellationException) {
                    if (!closed && streamJobs[id] === thisJob) {
                        val message = "timeout after ${spec.timeoutMs}ms waiting for response headers"
                        Log.w(
                            DEX_TAG,
                            "plugin ${manifest.id} fetchStream ${spec.method} ${spec.url.host}${spec.url.encodedPath} failed: $message"
                        )
                        deliver { listener.onError(message) }
                    }
                } catch (e: CancellationException) {
                    // 主动取消或插件关闭，不再回调
                } catch (t: Throwable) {
                    if (!closed && streamJobs[id] === thisJob) {
                        val message = t.message ?: "fetchStream failed"
                        Log.w(
                            DEX_TAG,
                            "plugin ${manifest.id} fetchStream ${spec.method} ${spec.url.host}${spec.url.encodedPath} failed: $message"
                        )
                        deliver { listener.onError(message) }
                    }
                } finally {
                    if (thisJob != null) streamJobs.remove(id, thisJob)
                }
            }
            streamJobs[id] = job
            job.start()
            return object : PluginHttpStreamHandle {
                override fun cancel() {
                    streamJobs.remove(id)?.cancel()
                }
            }
        }

        override fun notify(text: String, title: String?, conversationId: String?) {
            requirePermission("notify")
            if (text.isBlank()) throw IllegalArgumentException("text is required")
            val cid = resolveContextConversationId(conversationId)
            val err = hostBridge.notify(PluginNotifyRequest(manifest.id, title, text, cid))
            if (err != null) error(err)
        }

        override fun injectMessage(
            text: String,
            conversationId: String?,
            role: String,
            persist: Boolean,
            modelVisible: Boolean,
            trigger: Boolean,
        ) {
            requirePermission("message")
            if (text.isBlank()) throw IllegalArgumentException("text is required")
            injectMessage(listOf(PluginPart.Text(text)), conversationId, role, persist, modelVisible, trigger)
        }

        override fun injectMessage(
            parts: List<PluginPart>,
            conversationId: String?,
            role: String,
            persist: Boolean,
            modelVisible: Boolean,
            trigger: Boolean,
        ) {
            requirePermission("message")
            if (role != "user" && role != "system") throw IllegalArgumentException("role must be user or system")
            val uiParts = parts.mapNotNull { toUiPart(it) }
            if (uiParts.isEmpty()) throw IllegalArgumentException("parts is required")
            val cid = resolveContextConversationId(conversationId)
                ?: error("conversationId required outside tool/event context")
            val err = hostBridge.injectMessage(
                PluginInjectMessageRequest(manifest.id, cid, uiParts, role, persist, modelVisible, trigger)
            )
            if (err != null) error(err)
        }

        override fun readAttachment(url: String, callback: (PluginAttachmentResult) -> Unit) {
            requirePermission("media")
            if (url.isBlank()) throw IllegalArgumentException("url is required")
            networkScope.launch {
                val result = runCatching { readPluginAttachment(context, url) }
                if (closed) return@launch
                val data = result.getOrNull()
                val outcome = if (data != null) {
                    PluginAttachmentResult.Success(PluginAttachment(data.mime, data.size, data.base64))
                } else {
                    PluginAttachmentResult.Failure(result.exceptionOrNull()?.message ?: "read attachment failed")
                }
                dispatchAttachmentCallback(callback, outcome)
            }
        }

        override val session: PluginSession = object : PluginSession {
            override fun current(callback: (PluginSessionResult) -> Unit) {
                requirePermission("session")
                val cid = activeCallContext?.conversationId
                    ?: throw IllegalStateException("conversationId required outside tool/event context")
                launchSessionRequest(callback) { sessionServiceProvider().summaryJson(cid) }
            }

            override fun get(conversationId: String?, callback: (PluginSessionResult) -> Unit) {
                requirePermission("session")
                val cid = resolveContextConversationId(conversationId)
                    ?: throw IllegalStateException("conversationId required outside tool/event context")
                launchSessionRequest(callback) { sessionServiceProvider().summaryJson(cid) }
            }

            override fun messages(request: PluginSessionMessagesRequest, callback: (PluginSessionResult) -> Unit) {
                requirePermission("session")
                val cid = resolveContextConversationId(request.conversationId)
                    ?: throw IllegalStateException("conversationId required outside tool/event context")
                launchSessionRequest(callback) {
                    sessionServiceProvider().messagesJson(cid, request.offset, request.limit)
                }
            }

            override fun message(messageId: String, conversationId: String?, callback: (PluginSessionResult) -> Unit) {
                requirePermission("session")
                val cid = resolveContextConversationId(conversationId)
                    ?: throw IllegalStateException("conversationId required outside tool/event context")
                val mid = runCatching { Uuid.parse(messageId) }.getOrNull()
                    ?: throw IllegalArgumentException("invalid messageId")
                launchSessionRequest(callback) { sessionServiceProvider().messageJson(cid, mid) }
            }
        }

        override val ai: PluginAi = object : PluginAi {
            override fun listProviders(callback: (PluginAiResult) -> Unit) {
                requirePermission("ai")
                launchDataRequest({ aiServiceProvider().listProvidersJson() }) { result ->
                    callback(result.fold(
                        onSuccess = { PluginAiResult.Success(it) },
                        onFailure = { PluginAiResult.Failure(it.message ?: "ai request failed") },
                    ))
                }
            }

            override fun listModels(providerId: String?, callback: (PluginAiResult) -> Unit) {
                requirePermission("ai")
                launchDataRequest({ aiServiceProvider().listModelsJson(providerId) }) { result ->
                    callback(result.fold(
                        onSuccess = { PluginAiResult.Success(it) },
                        onFailure = { PluginAiResult.Failure(it.message ?: "ai request failed") },
                    ))
                }
            }

            override fun chat(request: PluginAiChatRequest, callback: (PluginAiResult) -> Unit) {
                requirePermission("ai")
                val callContext = activeCallContext
                val payload = pluginChatRequestJson(request)
                launchDataRequest({ aiServiceProvider().chatJson(payload, callContext) }) { result ->
                    callback(result.fold(
                        onSuccess = { PluginAiResult.Success(it) },
                        onFailure = { PluginAiResult.Failure(it.message ?: "ai request failed") },
                    ))
                }
            }
        }

        override val assistants: PluginAssistants = object : PluginAssistants {
            override fun list(callback: (PluginAssistantsResult) -> Unit) {
                requirePermission("assistants")
                launchDataRequest({ aiServiceProvider().listAssistantsJson() }) { result ->
                    callback(result.fold(
                        onSuccess = { PluginAssistantsResult.Success(it) },
                        onFailure = { PluginAssistantsResult.Failure(it.message ?: "assistants request failed") },
                    ))
                }
            }

            override fun current(callback: (PluginAssistantsResult) -> Unit) {
                requirePermission("assistants")
                val callContext = activeCallContext
                launchDataRequest({ aiServiceProvider().currentAssistantJson(callContext) }) { result ->
                    callback(result.fold(
                        onSuccess = { PluginAssistantsResult.Success(it) },
                        onFailure = { PluginAssistantsResult.Failure(it.message ?: "assistants request failed") },
                    ))
                }
            }

            override fun get(assistantId: String?, callback: (PluginAssistantsResult) -> Unit) {
                requirePermission("assistants")
                val callContext = activeCallContext
                launchDataRequest({ aiServiceProvider().getAssistantJson(assistantId, callContext) }) { result ->
                    callback(result.fold(
                        onSuccess = { PluginAssistantsResult.Success(it) },
                        onFailure = { PluginAssistantsResult.Failure(it.message ?: "assistants request failed") },
                    ))
                }
            }
        }
    }

    private fun pluginChatRequestJson(request: PluginAiChatRequest): String = buildJsonObject {
        put("messages", JsonArray(request.messages.map { message ->
            buildJsonObject {
                put("role", message.role)
                put("content", message.content)
            }
        }))
        request.system?.let { put("system", it) }
        request.assistantId?.let { put("assistantId", it) }
        request.providerId?.let { put("providerId", it) }
        request.modelId?.let { put("modelId", it) }
        request.temperature?.let { put("temperature", JsonPrimitive(it)) }
        request.topP?.let { put("topP", JsonPrimitive(it)) }
        request.maxTokens?.let { put("maxTokens", it) }
        request.reasoningLevel?.let { put("reasoningLevel", it) }
    }.toString()

    private fun launchDataRequest(
        work: suspend () -> String,
        deliver: (Result<String>) -> Unit,
    ) {
        val requestContext = activeCallContext
        networkScope.launch {
            val result = runCatching { work() }
            if (closed) return@launch
            runCatching {
                executor.execute {
                    if (closed) return@execute
                    val prevContext = activeCallContext
                    activeCallContext = requestContext
                    try {
                        runCatching { deliver(result) }.onFailure {
                            Log.w(DEX_TAG, "plugin ${manifest.id} data callback failed: ${it.message}")
                        }
                    } finally {
                        activeCallContext = prevContext
                    }
                }
            }.onFailure {
                Log.w(DEX_TAG, "plugin ${manifest.id} dispatch data callback failed: ${it.message}")
            }
        }
    }

    override fun buildTools(context: PluginCallContext?): List<Tool> {
        if (lastError != null) return emptyList()
        return toolMetas.map { def ->
            Tool(
                name = "plugin__${manifest.id}__${def.name}",
                description = def.description,
                parameters = { parseSchema(def.parametersJson) },
                needsApproval = { false },
                execute = { args -> callTool(def.name, args.toString(), context) },
            )
        }
    }

    private fun parseSchema(parametersJson: String): InputSchema {
        val obj = runCatching { json.parseToJsonElement(parametersJson).jsonObject }.getOrNull()
            ?: return InputSchema.Obj(JsonObject(emptyMap()))
        val props = obj["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = (obj["required"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.takeIf { it.isNotEmpty() }
        return InputSchema.Obj(properties = props, required = required)
    }

    private suspend fun callTool(name: String, argsJson: String, context: PluginCallContext? = null): List<UIMessagePart> = withContext(dispatcher) {
        if (closed) return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id} is not running"))
        val (syncDef, asyncDef) = synchronized(lock) { toolDefs[name] to asyncToolDefs[name] }
        if (syncDef == null && asyncDef == null) {
            return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id}: unknown tool: $name"))
        }
        if (asyncDef != null) {
            val callId = toolCallSeq.incrementAndGet()
            val waiting = CompletableDeferred<DexAsyncToolOutcome>()
            pendingAsyncToolCalls[callId] = waiting
            val once = AtomicBoolean(false)
            val callback: (List<PluginPart>?, String?) -> Unit = { parts, error ->
                if (once.compareAndSet(false, true)) {
                    waiting.complete(DexAsyncToolOutcome(parts, error))
                }
            }
            try {
                val prevContext = activeCallContext
                activeCallContext = context
                try {
                    asyncDef.execute(argsJson, callback)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    callback(null, t.message ?: t.toString())
                } finally {
                    activeCallContext = prevContext
                }
                val outcome = withTimeoutOrNull(DEX_ASYNC_TOOL_TIMEOUT_MS) { waiting.await() }
                if (outcome == null) {
                    Log.w(DEX_TAG, "plugin ${manifest.id} async tool $name timed out after ${DEX_ASYNC_TOOL_TIMEOUT_MS}ms")
                    return@withContext listOf(
                        UIMessagePart.Text("plugin ${manifest.id}: tool $name timed out after ${DEX_ASYNC_TOOL_TIMEOUT_MS / 1000}s")
                    )
                }
                if (!outcome.error.isNullOrBlank()) {
                    return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id}: ${outcome.error}"))
                }
                val parts = outcome.parts.orEmpty().mapNotNull(::toUiPart)
                return@withContext parts.ifEmpty { listOf(UIMessagePart.Text("plugin ${manifest.id}: empty parts")) }
            } finally {
                pendingAsyncToolCalls.remove(callId)
            }
        }
        val def = syncDef ?: return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id}: unknown tool: $name"))
        val result = try {
            val prevContext = activeCallContext
            activeCallContext = context
            try {
                def.execute(argsJson)
            } finally {
                activeCallContext = prevContext
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(DEX_TAG, "plugin ${manifest.id} tool $name threw: ${t.message}")
            return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id}: ${t.message ?: t}"))
        }
        val parts = result.orEmpty().mapNotNull(::toUiPart)
        parts.ifEmpty { listOf(UIMessagePart.Text("plugin ${manifest.id}: empty parts")) }
    }

    private fun toUiPart(part: PluginPart): UIMessagePart? = when (part) {
        is PluginPart.Text -> UIMessagePart.Text(part.text)
        is PluginPart.Image -> {
            val url = part.url
            val data = part.data
            when {
                !url.isNullOrBlank() -> UIMessagePart.Image(url = url)
                !data.isNullOrBlank() -> UIMessagePart.Image(url = "data:${part.mimeType};base64,$data")
                else -> null
            }
        }
        is PluginPart.Document -> UIMessagePart.Document(url = part.url, fileName = part.fileName, mime = part.mime)
        is PluginPart.Video -> mediaUrlFromPart(part.url, part.data, part.mimeType)?.let {
            UIMessagePart.Video(url = it, metadata = mediaMetadata(part.headers))
        }
        is PluginPart.Audio -> mediaUrlFromPart(part.url, part.data, part.mimeType)?.let {
            UIMessagePart.Audio(url = it, metadata = mediaMetadata(part.headers))
        }
    }

    private fun mediaMetadata(headers: Map<String, String>): JsonObject? {
        if (headers.isEmpty()) return null
        return buildJsonObject {
            put("headers", buildJsonObject { headers.forEach { (k, v) -> put(k, v) } })
        }
    }

    private fun mediaUrlFromPart(url: String?, data: String?, mimeType: String): String? = when {
        !url.isNullOrBlank() -> url
        !data.isNullOrBlank() && data.length <= 4_000_000 -> "data:$mimeType;base64,$data"
        else -> null
    }

    private fun dispatchAttachmentCallback(
        callback: (PluginAttachmentResult) -> Unit,
        outcome: PluginAttachmentResult,
    ) {
        if (closed) return
        runCatching {
            executor.execute {
                if (closed) return@execute
                runCatching { callback(outcome) }.onFailure {
                    Log.w(DEX_TAG, "plugin ${manifest.id} readAttachment callback failed: ${it.message}")
                }
            }
        }.onFailure {
            Log.w(DEX_TAG, "plugin ${manifest.id} dispatch readAttachment callback failed: ${it.message}")
        }
    }

    private fun launchSessionRequest(
        callback: (PluginSessionResult) -> Unit,
        work: suspend () -> String,
    ) {
        networkScope.launch {
            val result = runCatching { work() }
            if (closed) return@launch
            val outcome = result.fold(
                onSuccess = { PluginSessionResult.Success(it) },
                onFailure = { PluginSessionResult.Failure(it.message ?: "session request failed") },
            )
            dispatchSessionCallback(callback, outcome)
        }
    }

    private fun dispatchSessionCallback(
        callback: (PluginSessionResult) -> Unit,
        outcome: PluginSessionResult,
    ) {
        if (closed) return
        runCatching {
            executor.execute {
                if (closed) return@execute
                runCatching { callback(outcome) }.onFailure {
                    Log.w(DEX_TAG, "plugin ${manifest.id} session callback failed: ${it.message}")
                }
            }
        }.onFailure {
            Log.w(DEX_TAG, "plugin ${manifest.id} dispatch session callback failed: ${it.message}")
        }
    }

    override fun promptSections(): List<PluginPromptEntry> = promptEntries

    override suspend fun transformMessages(
        kind: String,
        messages: List<UIMessage>,
        tctx: TransformerContext,
    ): List<UIMessage> {
        if (lastError != null) return messages
        val transformers = synchronized(lock) {
            when (kind) {
                "input" -> inputTransformers.toList()
                "output" -> outputTransformers.toList()
                else -> emptyList()
            }
        }
        if (transformers.isEmpty()) return messages
        val encoded = runCatching {
            JsonInstant.encodeToString(ListSerializer(UIMessage.serializer()), messages)
        }.getOrElse {
            Log.w(DEX_TAG, "plugin ${manifest.id} transformer $kind encode failed: ${it.message}")
            return messages
        }
        val ctxJson = buildJsonObject {
            put("assistantId", tctx.assistant.id.toString())
            put("assistantName", tctx.assistant.name)
            put("conversationId", tctx.conversationId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
            put("modelId", tctx.model.id.toString())
            put("generationType", tctx.generationType.name)
        }.toString()
        val raw = withTimeoutOrNull(DEX_TRANSFORMER_TIMEOUT_MS) {
            withContext(dispatcher) {
                if (closed) null else runCatching {
                    var current = encoded
                    val prevContext = activeCallContext
                    activeCallContext = PluginCallContext(tctx.conversationId, tctx.assistant.id)
                    try {
                        for (transformer in transformers) {
                            current = transformer.transform(current, ctxJson)
                            val element = json.parseToJsonElement(current)
                            if (element !is JsonArray) throw IllegalArgumentException("transformer must return messages array")
                        }
                    } finally {
                        activeCallContext = prevContext
                    }
                    current
                }.getOrElse {
                    Log.w(DEX_TAG, "plugin ${manifest.id} transformer $kind failed: ${it.message}")
                    null
                }
            }
        }
        if (raw == null) {
            Log.w(DEX_TAG, "plugin ${manifest.id} transformer $kind timed out or returned nothing")
            return messages
        }
        return runCatching {
            JsonInstant.decodeFromString(ListSerializer(UIMessage.serializer()), raw)
        }.getOrElse {
            Log.w(DEX_TAG, "plugin ${manifest.id} transformer $kind decode failed: ${it.message}")
            messages
        }
    }

    override fun handlesEvent(event: String): Boolean = event in registeredEvents

    override fun postEvent(event: String, payloadJson: String) {
        if (closed || event !in registeredEvents) return
        val handlers = synchronized(lock) {
            eventHandlers.values.filter { it.event == event }
        }
        if (handlers.isEmpty()) return
        val eventContext = callContextFromPayload(payloadJson)
        runCatching {
            executor.execute {
                if (closed) return@execute
                val prevContext = activeCallContext
                activeCallContext = eventContext
                try {
                    for (h in handlers) {
                        runCatching { h.handler(payloadJson) }.onFailure {
                            Log.w(DEX_TAG, "plugin ${manifest.id} event $event failed: ${it.message}")
                        }
                    }
                } finally {
                    activeCallContext = prevContext
                }
            }
        }.onFailure { Log.w(DEX_TAG, "plugin ${manifest.id} post event failed: ${it.message}") }
    }

    override fun updateSettings(values: JsonObject) {
        settingsService.update(values)
    }

    override fun readStorageValue(key: String): JsonElement? = storageService.get(key)

    override fun writeStorageValue(key: String, value: JsonElement) {
        storageService.set(key, value)
    }

    override fun removeStorageValue(key: String) {
        storageService.remove(key)
    }

    override suspend fun close() {
        closed = true
        pendingAsyncToolCalls.values.forEach { runCatching { it.complete(DexAsyncToolOutcome(null, "plugin closed")) } }
        pendingAsyncToolCalls.clear()
        runCatching { fileService.close() }
        timerFutures.values.forEach { runCatching { it.cancel(false) } }
        timerFutures.clear()
        streamJobs.values.forEach { runCatching { it.cancel() } }
        streamJobs.clear()
        networkScope.cancel()
        plugin = null
        classLoader = null
        runCatching { dispatcher.close() }
        runCatching { executor.shutdownNow() }
    }
}
