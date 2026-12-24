package me.rerere.rikkahub.plugin

import android.content.Context
import android.util.Log
import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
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
import kotlinx.coroutines.suspendCancellableCoroutine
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
import kotlinx.serialization.json.buildJsonArray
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
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.uuid.Uuid

private const val TAG = "JsPluginRuntime"
private const val PLUGIN_MEMORY_LIMIT_BYTES = 64 * 1024 * 1024
private const val MAX_TOOL_IMAGE_BASE64_CHARS = 4 * 1024 * 1024
private const val TRANSFORMER_TIMEOUT_MS = 5_000L
private const val INTERCEPT_TIMEOUT_MS = 3_000L
private const val ASYNC_TOOL_TIMEOUT_MS = 600_000L
private const val MAX_PLUGIN_MODULE_BYTES = 8 * 1024 * 1024

private val WS_CLIENT: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
}

internal data class PluginToolMeta(
    val name: String,
    val description: String,
    val parameters: JsonObject?,
)

internal data class PluginPromptEntry(
    val content: String,
    val priority: Int,
)

/**
 * 一个插件的 JS 运行时：专属单线程 + 一个 QuickJSContext。
 * QuickJSContext 只能在其创建线程上调用（wrapper 的 checkSameThread 约束）。
 * 宿主 API：工具、提示词、事件、定时器、fetch、storage、transformer。
 */
internal class JsPluginRuntime(
    override val manifest: PluginManifest,
    private val context: Context,
    private val pluginDir: File,
    private val dataDir: File,
    private val json: Json,
    private val isActive: () -> Boolean = { true },
    private val hostBridge: PluginHostBridge,
    private val sessionServiceProvider: () -> PluginSessionService,
    private val aiServiceProvider: () -> PluginAiService,
) : PluginRuntime {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "plugin-${manifest.id}") }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val networkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var ctx: QuickJSContext? = null

    @Volatile
    private var closed = false

    private val lock = Any()
    private val toolRegs = mutableListOf<PluginToolMeta>()
    private val promptRegs = mutableListOf<PluginPromptEntry>()
    private val eventNames = mutableSetOf<String>()
    private var inputTransformerRegs = 0
    private var outputTransformerRegs = 0
    private var interceptorRegs = 0

    @Volatile
    private var toolMetas: List<PluginToolMeta> = emptyList()

    @Volatile
    private var promptEntries: List<PluginPromptEntry> = emptyList()

    @Volatile
    private var registeredEvents: Set<String> = emptySet()

    @Volatile
    private var inputTransformerCount: Int = 0

    @Volatile
    private var outputTransformerCount: Int = 0

    @Volatile
    private var interceptorCount: Int = 0

    @Volatile
    override var lastError: String? = null
        private set

    private val timerFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val fetchSeq = AtomicLong(0)
    private val streamJobs = ConcurrentHashMap<String, Job>()
    private val streamSeq = AtomicLong(0)
    private val wsSeq = AtomicLong(0)
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    private val attachmentSeq = AtomicLong(0)
    private val sessionSeq = AtomicLong(0)
    private val aiSeq = AtomicLong(0)
    private val assistantSeq = AtomicLong(0)
    private val fileSeq = AtomicLong(0)
    private val toolCallSeq = AtomicLong(0)
    private val pendingToolCalls = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile
    private var activeCallContext: PluginCallContext? = null

    private val storageService = PluginStorageService(manifest.id, dataDir, json, TAG)
    private val settingsService = PluginSettingsService(manifest, dataDir, json, TAG)
    private val fileService = PluginFileService(context, manifest.id)

    override val dirName: String get() = pluginDir.name
    override val toolCount: Int get() = toolMetas.size
    override val promptCount: Int get() = promptEntries.size
    override val handlesInputTransformer: Boolean get() = lastError == null && inputTransformerCount > 0
    override val handlesOutputTransformer: Boolean get() = lastError == null && outputTransformerCount > 0
    override val handlesUserMessageInterceptor: Boolean get() = lastError == null && interceptorCount > 0

    override suspend fun start(): Unit = withContext(dispatcher) {
        try {
            settingsService.load()
            val mainFile = File(pluginDir, manifest.main)
            if (!isInside(pluginDir, mainFile) || !mainFile.isFile) {
                error("main script not found: ${manifest.main}")
            }
            val code = mainFile.readText()
            val c = QuickJSContext.create()
            ctx = c
            c.setMemoryLimit(PLUGIN_MEMORY_LIMIT_BYTES)
            c.globalObject.setProperty("__host_call", JSCallFunction { argv ->
                hostCall(
                    argv.getOrNull(0)?.toString().orEmpty(),
                    argv.getOrNull(1)?.toString().orEmpty(),
                )
            })
            val root = pluginDir.canonicalFile
            val mainRel = mainFile.canonicalFile.relativeTo(root).path.replace(File.separatorChar, '/')
            c.evaluate(SHIM_JS)
            c.evaluate(
                "__rikka_run_entry(${JsonPrimitive(mainRel)}, function(exports, module, require, __filename, __dirname) {\n" +
                    code + "\n})"
            )
            lastError = null
        } catch (t: Throwable) {
            lastError = t.message ?: t.toString()
            Log.w(TAG, "plugin ${manifest.id} start failed: $lastError")
        }
        synchronized(lock) {
            toolMetas = toolRegs.toList()
            promptEntries = promptRegs.toList()
            registeredEvents = eventNames.toSet()
            inputTransformerCount = inputTransformerRegs
            outputTransformerCount = outputTransformerRegs
            interceptorCount = interceptorRegs
        }
        Log.i(
            TAG,
            "plugin ${manifest.id} loaded: tools=${toolMetas.size} prompts=${promptEntries.size} " +
                "events=${registeredEvents.size} transformers=${inputTransformerCount}/${outputTransformerCount} interceptors=$interceptorCount err=$lastError"
        )
    }

    private fun isInside(root: File, file: File): Boolean = runCatching {
        file.canonicalFile.path.startsWith(root.canonicalFile.path + File.separator)
    }.getOrDefault(false)

    /**
     * 只能从插件线程（evaluate 期间或工具/回调执行期间）调用。
     */
    private fun hostCall(method: String, payload: String): String = when (method) {
        "register_tool" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val name = obj?.get("name")?.jsonPrimitive?.contentOrNull
            if (name.isNullOrBlank() || !PluginValidation.validToolName(name)) {
                errorJson("invalid tool name")
            } else {
                val meta = PluginToolMeta(
                    name = name,
                    description = obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
                    parameters = obj["parameters"] as? JsonObject,
                )
                synchronized(lock) {
                    toolRegs.removeAll { it.name == name }
                    toolRegs.add(meta)
                }
                okJson()
            }
        }

        "register_prompt" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val content = obj?.get("content")?.jsonPrimitive?.contentOrNull
            if (!content.isNullOrBlank()) {
                val priority = (obj?.get("priority")?.jsonPrimitive?.intOrNull ?: 100)
                    .coerceIn(-1_000_000, 1_000_000)
                synchronized(lock) { promptRegs.add(PluginPromptEntry(content, priority)) }
            }
            okJson()
        }

        "register_event" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val event = obj?.get("event")?.jsonPrimitive?.contentOrNull
            if (event.isNullOrBlank() || event !in PLUGIN_EVENT_NAMES) {
                errorJson("unknown event: ${event ?: ""}")
            } else {
                synchronized(lock) {
                    eventNames.add(event)
                    registeredEvents = eventNames.toSet()
                }
                okJson()
            }
        }

        "unregister_event" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val event = obj?.get("event")?.jsonPrimitive?.contentOrNull
            if (event.isNullOrBlank() || event !in PLUGIN_EVENT_NAMES) {
                errorJson("unknown event: ${event ?: ""}")
            } else {
                synchronized(lock) {
                    eventNames.remove(event)
                    registeredEvents = eventNames.toSet()
                }
                okJson()
            }
        }

        "register_transformer" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            when (obj?.get("kind")?.jsonPrimitive?.contentOrNull) {
                "input" -> {
                    synchronized(lock) { inputTransformerRegs++ }
                    okJson()
                }
                "output" -> {
                    synchronized(lock) { outputTransformerRegs++ }
                    okJson()
                }
                else -> errorJson("unknown transformer kind")
            }
        }

        "register_interceptor" -> {
            synchronized(lock) { interceptorRegs++ }
            okJson()
        }

        "log" -> {
            val msg = runCatching {
                json.parseToJsonElement(payload).jsonObject["msg"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            Log.i(TAG, "[${manifest.id}] $msg")
            "null"
        }

        "client_error" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val where = obj?.get("where")?.jsonPrimitive?.contentOrNull ?: "callback"
            val err = obj?.get("error")?.jsonPrimitive?.contentOrNull ?: "error"
            Log.w(TAG, "plugin ${manifest.id} $where failed: $err")
            "null"
        }

        "timer_set" -> scheduleTimer(payload)
        "timer_clear" -> clearTimer(payload)
        "storage_get" -> storageGet(payload)
        "storage_set" -> storageSet(payload)
        "storage_remove" -> storageRemove(payload)
        "settings_get" -> settingsGet(payload)
        "http_fetch" -> handleHttpFetch(payload)
        "http_stream_start" -> handleHttpStreamStart(payload)
        "http_stream_cancel" -> handleHttpStreamCancel(payload)
        "ws_open" -> handleWsOpen(payload)
        "ws_send" -> handleWsSend(payload)
        "ws_close" -> handleWsClose(payload)
        "module_resolve" -> moduleResolve(payload)
        "module_read" -> moduleRead(payload)
        "notify" -> handleNotify(payload)
        "inject_message" -> handleInjectMessage(payload)
        "read_attachment" -> handleReadAttachment(payload)
        "session_current" -> handleSessionCurrent(payload)
        "session_get" -> handleSessionGet(payload)
        "session_messages" -> handleSessionMessages(payload)
        "session_message" -> handleSessionMessage(payload)
        "ai_list_providers" -> handleAiListProviders(payload)
        "ai_list_models" -> handleAiListModels(payload)
        "ai_chat" -> handleAiChat(payload)
        "assistant_list" -> handleAssistantList(payload)
        "assistant_current" -> handleAssistantCurrent(payload)
        "assistant_get" -> handleAssistantGet(payload)
        "files_save" -> handleFileSave(payload)
        "files_begin" -> handleFileBegin(payload)
        "files_append" -> handleFileAppend(payload)
        "files_finish" -> handleFileFinish(payload)
        "files_cancel" -> handleFileCancel(payload)
        "files_list" -> handleFileList()
        "files_read" -> handleFileRead(payload)
        "tool_result" -> handleToolResult(payload)

        else -> errorJson("unknown host method: $method")
    }

    private fun okJson(): String = buildJsonObject { put("ok", true) }.toString()

    private fun errorJson(message: String): String = buildJsonObject {
        put("ok", false)
        put("error", message)
    }.toString()

    private fun errorOnly(message: String): String = buildJsonObject {
        put("error", message)
    }.toString()

    private fun handleToolResult(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad tool_result payload")
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return errorJson("tool_result id required")
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        val result = buildJsonObject {
            put("ok", ok)
            if (ok) {
                put("parts", obj["parts"] ?: JsonNull)
            } else {
                put("error", obj["error"]?.jsonPrimitive?.contentOrNull ?: "async tool failed")
            }
        }.toString()
        val waiting = pendingToolCalls.remove(id)
        if (waiting != null) {
            waiting.complete(result)
        }
        return okJson()
    }

    private fun scheduleTimer(payload: String): String {
        if (closed) return errorJson("plugin closed")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad timer payload")
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return errorJson("timer id required")
        val repeat = obj["repeat"]?.jsonPrimitive?.booleanOrNull ?: false
        val delay = obj["delayMs"]?.jsonPrimitive?.intOrNull ?: 0
        timerFutures.remove(id)?.cancel(false)
        val future = schedulePluginTimer(delay, repeat) fire@{
            if (closed) return@fire
            if (!repeat) timerFutures.remove(id)
            if (!isActive()) return@fire
            postToPlugin("__rikka_fire_timer(${JsonPrimitive(id)})")
        }
        timerFutures[id] = future
        return okJson()
    }

    private fun clearTimer(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
        val id = obj?.get("id")?.jsonPrimitive?.contentOrNull
        if (!id.isNullOrBlank()) {
            timerFutures.remove(id)?.cancel(false)
        }
        return okJson()
    }

    private fun moduleResolve(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad module request")
        val from = obj["from"]?.jsonPrimitive?.contentOrNull ?: ""
        val spec = obj["spec"]?.jsonPrimitive?.contentOrNull ?: ""
        if (spec.isEmpty()) return errorOnly("module spec required")
        if (!(spec == "." || spec == ".." || spec.startsWith("./") || spec.startsWith("../"))) {
            return errorOnly("only relative module paths are allowed: $spec")
        }
        if (spec.any { it.code == 92 } || spec.any { it.code == 0 }) return errorOnly("invalid module path: $spec")
        if (from.any { it.code == 92 } || from.startsWith("/") || from.split('/').any { it == ".." }) {
            return errorOnly("invalid module origin: $from")
        }
        val baseDir = from.substringBeforeLast('/', "")
        val parts = mutableListOf<String>()
        if (baseDir.isNotEmpty()) {
            baseDir.split('/').filter { it.isNotEmpty() && it != "." }.forEach { parts.add(it) }
        }
        for (segment in spec.split('/')) {
            when (segment) {
                "", "." -> {}
                ".." -> if (parts.isEmpty()) {
                    return errorOnly("module path escapes plugin directory: $spec")
                } else {
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts.add(segment)
            }
        }
        val target = parts.joinToString("/")
        val candidates = mutableListOf<File>()
        if (target.isNotEmpty()) candidates.add(File(pluginDir, target))
        if (!target.endsWith(".js") && !target.endsWith(".json")) {
            if (target.isNotEmpty()) {
                candidates.add(File(pluginDir, "$target.js"))
                candidates.add(File(pluginDir, "$target.json"))
            } else {
                candidates.add(File(pluginDir, "index.js"))
                candidates.add(File(pluginDir, "index.json"))
            }
        }
        candidates.add(File(pluginDir, if (target.isEmpty()) "index.js" else "$target/index.js"))
        val root = pluginDir.canonicalFile
        for (candidate in candidates) {
            if (!isInside(root, candidate) || !candidate.isFile) continue
            val resolved = candidate.canonicalFile
            if (!resolved.path.startsWith(root.path + File.separator)) continue
            if (!resolved.name.endsWith(".js") && !resolved.name.endsWith(".json")) continue
            val id = resolved.relativeTo(root).path.replace(File.separatorChar, '/')
            val type = if (resolved.name.endsWith(".json")) "json" else "js"
            return buildJsonObject {
                put("ok", true)
                put("id", id)
                put("type", type)
            }.toString()
        }
        return errorOnly("module not found: $spec (from $from)")
    }

    private fun moduleRead(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad module request")
        val id = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: return errorOnly("module id required")
        if (id.isEmpty() || id.startsWith("/") || id.any { it.code == 92 } || id.any { it.code == 0 } ||
            id.split('/').any { it.isEmpty() || it == ".." }
        ) {
            return errorOnly("invalid module id: $id")
        }
        val file = File(pluginDir, id)
        if (!isInside(pluginDir, file) || !file.isFile) return errorOnly("module not found: $id")
        if (file.length() > MAX_PLUGIN_MODULE_BYTES) return errorOnly("module too large: $id")
        val root = pluginDir.canonicalFile
        if (!file.canonicalFile.path.startsWith(root.path + File.separator)) {
            return errorOnly("module path escapes plugin directory: $id")
        }
        if (id.endsWith(".json")) {
            val value = runCatching { json.parseToJsonElement(file.readText()) }.getOrElse { err ->
                return errorOnly("invalid JSON module $id: ${err.message ?: err}")
            }
            return buildJsonObject {
                put("ok", true)
                put("type", "json")
                put("id", id)
                put("value", value)
            }.toString()
        }
        if (id.endsWith(".js")) {
            return buildJsonObject {
                put("ok", true)
                put("type", "js")
                put("id", id)
                put("code", file.readText())
            }.toString()
        }
        return errorOnly("unsupported module type: $id")
    }

    private fun hasPermission(name: String): Boolean = name in manifest.permissions

    private companion object {
        private val SHIM_JS = """
            var __rikka_tools = {};
            var __rikka_events = {};
            var __rikka_transformers = { input: [], output: [] };
            var __rikka_fetch_resolvers = {};
            var __rikka_streams = {};
            var __rikka_sockets = {};
            var __rikka_interceptors = [];
            var __rikka_timers = {};
            var __rikka_timer_repeat = {};
            var __rikka_event_counts = {};
            var __rikka_modules = {};
            var __rikka_module_ids = {};
            var __rikka_seq = 0;

            function __rikka_client_error(where, e) {
              __host_call("client_error", JSON.stringify({ where: where, error: String(e && e.message || e) }));
            }

            var rikka = {
              registerTool: function (def) {
                if (!def || !def.name) throw new Error("registerTool: name required");
                __rikka_tools[def.name] = def;
                var meta = { name: def.name, description: def.description || "", parameters: def.parameters || null };
                var r = JSON.parse(__host_call("register_tool", JSON.stringify(meta)));
                if (r && r.ok === false) throw new Error("registerTool: " + (r.error || "failed"));
                return def.name;
              },
              addSystemPromptSection: function (section) {
                var content = section && section.content;
                if (typeof content !== "string" || !content.trim()) return;
                var priority = (section && typeof section.priority === "number") ? Math.floor(section.priority) : 100;
                __host_call("register_prompt", JSON.stringify({ id: (section && section.id) || "main", content: content, priority: priority }));
              },
              on: function (event, handler) {
                if (typeof event !== "string" || !event) throw new Error("on: event required");
                if (typeof handler !== "function") throw new Error("on: handler must be a function");
                var r = JSON.parse(__host_call("register_event", JSON.stringify({ event: event })));
                if (r && r.ok === false) throw new Error("on: " + (r.error || "failed"));
                var id = "e" + (++__rikka_seq);
                __rikka_events[id] = { event: event, fn: handler };
                __rikka_event_counts[event] = (__rikka_event_counts[event] || 0) + 1;
                return id;
              },
              off: function (a, b) {
                var events = {};
                var removed = 0;
                if (typeof b === "function") {
                  for (var k in __rikka_events) {
                    var h = __rikka_events[k];
                    if (h && h.event === a && h.fn === b) {
                      events[h.event] = true;
                      delete __rikka_events[k];
                      removed++;
                    }
                  }
                } else if (a !== undefined && a !== null) {
                  var h2 = __rikka_events[String(a)];
                  if (h2) {
                    events[h2.event] = true;
                    delete __rikka_events[String(a)];
                    removed++;
                  }
                }
                for (var ev in events) {
                  __rikka_event_counts[ev] = (__rikka_event_counts[ev] || 0) - 1;
                  if (__rikka_event_counts[ev] <= 0) {
                    delete __rikka_event_counts[ev];
                    __host_call("unregister_event", JSON.stringify({ event: ev }));
                  }
                }
                return removed > 0;
              },
              addInputTransformer: function (fn) {
                if (typeof fn !== "function") throw new Error("addInputTransformer: function required");
                var r = JSON.parse(__host_call("register_transformer", JSON.stringify({ kind: "input" })));
                if (r && r.ok === false) throw new Error("addInputTransformer: " + (r.error || "failed"));
                __rikka_transformers.input.push(fn);
                return true;
              },
              addOutputTransformer: function (fn) {
                if (typeof fn !== "function") throw new Error("addOutputTransformer: function required");
                var r = JSON.parse(__host_call("register_transformer", JSON.stringify({ kind: "output" })));
                if (r && r.ok === false) throw new Error("addOutputTransformer: " + (r.error || "failed"));
                __rikka_transformers.output.push(fn);
                return true;
              },
              addUserMessageInterceptor: function (fn) {
                if (typeof fn !== "function") throw new Error("addUserMessageInterceptor: function required");
                var r = JSON.parse(__host_call("register_interceptor", "{}"));
                if (r && r.ok === false) throw new Error("addUserMessageInterceptor: " + (r.error || "failed"));
                __rikka_interceptors.push(fn);
                return true;
              },
              log: function (a, b) {
                var msg = (b === undefined) ? String(a) : (String(a) + ": " + String(b));
                __host_call("log", JSON.stringify({ msg: msg }));
              },
              fetch: function (req) {
                return new Promise(function (resolve, reject) {
                  var r;
                  try { r = JSON.parse(__host_call("http_fetch", JSON.stringify(req || {}))); }
                  catch (e) { reject(e); return; }
                  if (r && r.error) { reject(new Error(r.error)); return; }
                  if (!r || !r.async) { reject(new Error("fetch: bad host response")); return; }
                  __rikka_fetch_resolvers[r.id] = { resolve: resolve, reject: reject };
                });
              },
              fetchStream: function (req, handlers) {
                var h = handlers || {};
                var r;
                try { r = JSON.parse(__host_call("http_stream_start", JSON.stringify(req || {}))); }
                catch (e) { throw new Error("fetchStream: " + String(e && e.message || e)); }
                if (r && r.error) throw new Error("fetchStream: " + r.error);
                if (!r || !r.id) throw new Error("fetchStream: bad host response");
                var id = r.id;
                var handle = {
                  id: id,
                  cancel: function () {
                    if (!__rikka_streams[id]) return false;
                    delete __rikka_streams[id];
                    __host_call("http_stream_cancel", JSON.stringify({ id: id }));
                    return true;
                  }
                };
                __rikka_streams[id] = { handlers: h, handle: handle };
                return handle;
              },
              ws: {
                connect: function (req) {
                  var handlers = req || {};
                  var r;
                  try {
                    r = JSON.parse(__host_call("ws_open", JSON.stringify({
                      url: handlers.url || "",
                      headers: handlers.headers || null
                    })));
                  } catch (e) { throw new Error("ws.connect: " + String(e && e.message || e)); }
                  if (r && r.error) throw new Error("ws.connect: " + r.error);
                  if (!r || !r.id) throw new Error("ws.connect: bad host response");
                  var id = r.id;
                  var handle = {
                    id: id,
                    send: function (data, binary) {
                      var res = JSON.parse(__host_call("ws_send", JSON.stringify({
                        id: id,
                        data: String(data),
                        binary: !!binary
                      })));
                      if (res && res.error) throw new Error("ws.send: " + res.error);
                      return true;
                    },
                    close: function (code, reason) {
                      __host_call("ws_close", JSON.stringify({
                        id: id,
                        code: (typeof code === "number" ? code : 1000),
                        reason: (reason === undefined || reason === null) ? "" : String(reason)
                      }));
                      return true;
                    }
                  };
                  __rikka_sockets[id] = { handlers: handlers, handle: handle };
                  return handle;
                }
              },
              storage: {
                get: function (key) {
                  var r = JSON.parse(__host_call("storage_get", JSON.stringify({ key: String(key) })));
                  if (r && r.error) throw new Error("storage.get: " + r.error);
                  return (r && r.value !== undefined) ? r.value : null;
                },
                set: function (key, value) {
                  var v = (value === undefined) ? null : value;
                  var r = JSON.parse(__host_call("storage_set", JSON.stringify({ key: String(key), value: v })));
                  if (r && r.error) throw new Error("storage.set: " + r.error);
                  return true;
                },
                remove: function (key) {
                  var r = JSON.parse(__host_call("storage_remove", JSON.stringify({ key: String(key) })));
                  if (r && r.error) throw new Error("storage.remove: " + r.error);
                  return true;
                }
              },
              settings: {
                get: function (key, fallback) {
                  var r = JSON.parse(__host_call("settings_get", JSON.stringify({ key: String(key) })));
                  if (r && r.error) throw new Error("settings.get: " + r.error);
                  if (r && r.found) return r.value;
                  return arguments.length > 1 ? fallback : null;
                },
                all: function () {
                  var r = JSON.parse(__host_call("settings_get", JSON.stringify({})));
                  if (r && r.error) throw new Error("settings.all: " + r.error);
                  return (r && r.values) ? r.values : {};
                }
              },
              notify: function (req) {
                if (typeof req === "string") req = { text: req };
                var r = JSON.parse(__host_call("notify", JSON.stringify(req || {})));
                if (r && r.error) throw new Error("notify: " + r.error);
                return true;
              },
              injectMessage: function (req) {
                if (typeof req === "string") req = { text: req };
                var r = JSON.parse(__host_call("inject_message", JSON.stringify(req || {})));
                if (r && r.error) throw new Error("injectMessage: " + r.error);
                return true;
              },
              readAttachment: function (ref) {
                return new Promise(function (resolve, reject) {
                  var r;
                  try { r = JSON.parse(__host_call("read_attachment", JSON.stringify({ url: String(ref) }))); }
                  catch (e) { reject(e); return; }
                  if (r && r.error) { reject(new Error(r.error)); return; }
                  if (!r || !r.async) { reject(new Error("readAttachment: bad host response")); return; }
                  __rikka_fetch_resolvers[r.id] = { resolve: resolve, reject: reject };
                });
              },
              files: {
                save: function (req) {
                  var r = JSON.parse(__host_call("files_save", JSON.stringify(req || {})));
                  if (r && r.error) throw new Error("files.save: " + r.error);
                  return r;
                },
                begin: function (req) {
                  var r = JSON.parse(__host_call("files_begin", JSON.stringify(req || {})));
                  if (r && r.error) throw new Error("files.begin: " + r.error);
                  var id = r.id;
                  return {
                    id: id,
                    fileName: r.fileName,
                    mime: r.mime,
                    appendBase64: function (data) {
                      var x = JSON.parse(__host_call("files_append", JSON.stringify({ id: id, base64: String(data) })));
                      if (x && x.error) throw new Error("files.appendBase64: " + x.error);
                      return x.size;
                    },
                    appendText: function (text) {
                      var x = JSON.parse(__host_call("files_append", JSON.stringify({ id: id, text: String(text) })));
                      if (x && x.error) throw new Error("files.appendText: " + x.error);
                      return x.size;
                    },
                    finish: function () {
                      var x = JSON.parse(__host_call("files_finish", JSON.stringify({ id: id })));
                      if (x && x.error) throw new Error("files.finish: " + x.error);
                      return x;
                    },
                    cancel: function () {
                      var x = JSON.parse(__host_call("files_cancel", JSON.stringify({ id: id })));
                      if (x && x.error) throw new Error("files.cancel: " + x.error);
                      return !!(x && x.cancelled);
                    }
                  };
                },
                list: function () {
                  return __rikka_async_request("files_list", {}, "files.list");
                },
                read: function (id) {
                  return __rikka_async_request("files_read", {
                    id: (id === undefined || id === null) ? "" : String(id)
                  }, "files.read");
                }
              },
              session: {
                current: function () {
                  return __rikka_async_request("session_current", {}, "session.current");
                },
                get: function (conversationId) {
                  return __rikka_async_request("session_get", {
                    conversationId: (conversationId === undefined || conversationId === null) ? null : String(conversationId)
                  }, "session.get");
                },
                messages: function (options) {
                  var req = {};
                  if (typeof options === "string") {
                    req.conversationId = options;
                  } else if (options && typeof options === "object") {
                    if (options.conversationId !== undefined && options.conversationId !== null) req.conversationId = String(options.conversationId);
                    if (options.offset !== undefined) req.offset = options.offset;
                    if (options.limit !== undefined) req.limit = options.limit;
                  }
                  return __rikka_async_request("session_messages", req, "session.messages");
                },
                message: function (messageId, conversationId) {
                  var req;
                  if (messageId && typeof messageId === "object") {
                    req = {
                      messageId: messageId.messageId === undefined || messageId.messageId === null ? "" : String(messageId.messageId),
                      conversationId: (messageId.conversationId === undefined || messageId.conversationId === null) ? null : String(messageId.conversationId)
                    };
                  } else {
                    req = {
                      messageId: (messageId === undefined || messageId === null) ? "" : String(messageId),
                      conversationId: (conversationId === undefined || conversationId === null) ? null : String(conversationId)
                    };
                  }
                  return __rikka_async_request("session_message", req, "session.message");
                }
              },
              ai: {
                listProviders: function () {
                  return __rikka_async_request("ai_list_providers", {}, "ai.listProviders");
                },
                listModels: function (providerId) {
                  return __rikka_async_request("ai_list_models", {
                    providerId: (providerId === undefined || providerId === null) ? null : String(providerId)
                  }, "ai.listModels");
                },
                chat: function (req) {
                  if (typeof req === "string") req = { messages: [{ role: "user", content: req }] };
                  return __rikka_async_request("ai_chat", req || {}, "ai.chat");
                }
              },
              assistants: {
                list: function () {
                  return __rikka_async_request("assistant_list", {}, "assistants.list");
                },
                current: function () {
                  return __rikka_async_request("assistant_current", {}, "assistants.current");
                },
                get: function (assistantId) {
                  return __rikka_async_request("assistant_get", {
                    assistantId: (assistantId === undefined || assistantId === null) ? null : String(assistantId)
                  }, "assistants.get");
                }
              }
            };

            function __rikka_require(from, spec) {
              var specText = String(spec);
              var cacheKey = from + "\n" + specText;
              var id = __rikka_module_ids[cacheKey];
              if (!id) {
                var resolved = JSON.parse(__host_call("module_resolve", JSON.stringify({ from: from, spec: specText })));
                if (!resolved || resolved.error || !resolved.id) {
                  throw new Error("Cannot find module " + JSON.stringify(specText) + " from " + JSON.stringify(from) + ": " + ((resolved && resolved.error) || "resolve failed"));
                }
                id = resolved.id;
                __rikka_module_ids[cacheKey] = id;
              }
              var cached = __rikka_modules[id];
              if (cached) return cached.exports;
              var loaded = JSON.parse(__host_call("module_read", JSON.stringify({ id: id })));
              if (!loaded || loaded.error || !loaded.type) {
                delete __rikka_module_ids[cacheKey];
                throw new Error("Cannot load module " + JSON.stringify(id) + ": " + ((loaded && loaded.error) || "read failed"));
              }
              var module = { exports: {}, id: id };
              __rikka_modules[id] = module;
              try {
                if (loaded.type === "json") {
                  module.exports = loaded.value;
                } else {
                  var dir = id.lastIndexOf("/") > 0 ? id.slice(0, id.lastIndexOf("/")) : ".";
                  var fn = new Function("exports", "module", "require", "__filename", "__dirname", loaded.code + "\n//# sourceURL=plugin:///" + id);
                  fn.call(module.exports, module.exports, module, function (s) { return __rikka_require(id, s); }, id, dir);
                }
              } catch (e) {
                delete __rikka_modules[id];
                throw e;
              }
              return module.exports;
            }

            function __rikka_run_entry(id, fn) {
              var module = { exports: {}, id: id };
              __rikka_modules[id] = module;
              var dir = id.lastIndexOf("/") > 0 ? id.slice(0, id.lastIndexOf("/")) : ".";
              try {
                fn.call(module.exports, module.exports, module, function (s) { return __rikka_require(id, s); }, id, dir);
              } catch (e) {
                delete __rikka_modules[id];
                throw e;
              }
              return module.exports;
            }

            function __rikka_tool_done(id, ok, parts, err) {
              var payload;
              try {
                payload = JSON.stringify({
                  id: id,
                  ok: ok,
                  parts: ok ? (parts === undefined ? null : parts) : null,
                  error: ok ? null : String(err && err.message || err)
                });
              } catch (e) {
                payload = JSON.stringify({ id: id, ok: false, error: "serialize tool result failed: " + String(e && e.message || e) });
              }
              __host_call("tool_result", payload);
            }

            function __rikka_call_tool(name, argsJson, ctxJson, callId) {
              var def = __rikka_tools[name];
              if (!def) return JSON.stringify({ ok: false, error: "unknown tool: " + name });
              try {
                var args = JSON.parse(argsJson);
                var ctx = {};
                if (ctxJson) { try { ctx = JSON.parse(ctxJson) || {}; } catch (e) { ctx = {}; } }
                var result = def.execute(args, ctx);
                if (result && typeof result.then === "function") {
                  Promise.resolve(result).then(
                    function (parts) { __rikka_tool_done(callId, true, parts, null); },
                    function (err) { __rikka_tool_done(callId, false, null, err); }
                  );
                  return JSON.stringify({ ok: true, pending: true });
                }
                return JSON.stringify({ ok: true, parts: result === undefined ? null : result });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            }

            function __rikka_emit(event, payloadJson) {
              var payload = null;
              if (payloadJson) {
                try { payload = JSON.parse(payloadJson); } catch (e) { payload = null; }
              }
              for (var id in __rikka_events) {
                var h = __rikka_events[id];
                if (!h || h.event !== event) continue;
                try { h.fn(payload); } catch (e) { __rikka_client_error("event:" + event, e); }
              }
            }

            function __rikka_apply_transformers(kind, messagesJson, ctxJson) {
              var fns = __rikka_transformers[kind] || [];
              if (!fns.length) return JSON.stringify({ ok: true, value: JSON.parse(messagesJson) });
              try {
                var messages = JSON.parse(messagesJson);
                var ctx = ctxJson ? JSON.parse(ctxJson) : {};
                for (var i = 0; i < fns.length; i++) {
                  var out = fns[i](messages, ctx);
                  if (!Array.isArray(out)) throw new Error("transformer must return messages array");
                  messages = out;
                }
                return JSON.stringify({ ok: true, value: messages });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            }

            function __rikka_async_request(method, payload, label) {
              return new Promise(function (resolve, reject) {
                var r;
                try { r = JSON.parse(__host_call(method, JSON.stringify(payload || {}))); }
                catch (e) { reject(e); return; }
                if (r && r.error) { reject(new Error((label || "request") + ": " + r.error)); return; }
                if (!r || !r.async) { reject(new Error((label || "request") + ": bad host response")); return; }
                __rikka_fetch_resolvers[r.id] = { resolve: resolve, reject: reject };
              });
            }

            function __rikka_resolve(id, ok, payload) {
              var r = __rikka_fetch_resolvers[id];
              if (!r) return;
              delete __rikka_fetch_resolvers[id];
              if (ok) {
                var value = null;
                if (payload !== null && payload !== undefined && payload !== "") {
                  try { value = JSON.parse(payload); } catch (e) { value = payload; }
                }
                r.resolve(value);
              } else {
                r.reject(new Error(String(payload || "fetch failed")));
              }
            }

            globalThis.setTimeout = function (fn, delay) {
              if (typeof fn !== "function") throw new Error("setTimeout: callback required");
              var ms = Number(delay);
              if (!isFinite(ms) || ms < 0) ms = 0;
              var id = "t" + (++__rikka_seq);
              __rikka_timers[id] = fn;
              __rikka_timer_repeat[id] = 0;
              var r = JSON.parse(__host_call("timer_set", JSON.stringify({ id: id, delayMs: Math.floor(ms), repeat: false })));
              if (r && r.ok === false) { delete __rikka_timers[id]; delete __rikka_timer_repeat[id]; throw new Error("setTimeout: " + (r.error || "failed")); }
              return id;
            };

            globalThis.setInterval = function (fn, delay) {
              if (typeof fn !== "function") throw new Error("setInterval: callback required");
              var ms = Number(delay);
              if (!isFinite(ms) || ms < 0) ms = 0;
              var id = "t" + (++__rikka_seq);
              __rikka_timers[id] = fn;
              __rikka_timer_repeat[id] = 1;
              var r = JSON.parse(__host_call("timer_set", JSON.stringify({ id: id, delayMs: Math.floor(ms), repeat: true })));
              if (r && r.ok === false) { delete __rikka_timers[id]; delete __rikka_timer_repeat[id]; throw new Error("setInterval: " + (r.error || "failed")); }
              return id;
            };

            function __rikka_stream_open(id, infoJson) {
              var s = __rikka_streams[id];
              if (!s) return;
              var fn = s.handlers && s.handlers.onOpen;
              if (typeof fn !== "function") return;
              try { fn(JSON.parse(infoJson)); } catch (e) { __rikka_client_error("stream.onOpen", e); }
            }

            function __rikka_stream_chunk(id, chunk) {
              var s = __rikka_streams[id];
              if (!s) return;
              var fn = s.handlers && s.handlers.onChunk;
              if (typeof fn !== "function") return;
              try { fn(chunk); } catch (e) { __rikka_client_error("stream.onChunk", e); }
            }

            function __rikka_stream_end(id) {
              var s = __rikka_streams[id];
              if (!s) return;
              delete __rikka_streams[id];
              var fn = s.handlers && s.handlers.onEnd;
              if (typeof fn !== "function") return;
              try { fn(); } catch (e) { __rikka_client_error("stream.onEnd", e); }
            }

            function __rikka_stream_error(id, message) {
              var s = __rikka_streams[id];
              if (!s) return;
              delete __rikka_streams[id];
              var fn = s.handlers && s.handlers.onError;
              if (typeof fn !== "function") return;
              try { fn(new Error(String(message || "fetchStream failed"))); } catch (e) { __rikka_client_error("stream.onError", e); }
            }

            function __rikka_ws_open(id) {
              var s = __rikka_sockets[id];
              if (!s) return;
              var fn = s.handlers && s.handlers.onOpen;
              if (typeof fn !== "function") return;
              try { fn(); } catch (e) { __rikka_client_error("ws.onOpen", e); }
            }

            function __rikka_ws_message(id, data, binary) {
              var s = __rikka_sockets[id];
              if (!s) return;
              var fn = s.handlers && s.handlers.onMessage;
              if (typeof fn !== "function") return;
              try { fn(data, !!binary); } catch (e) { __rikka_client_error("ws.onMessage", e); }
            }

            function __rikka_ws_close(id, code, reason) {
              var s = __rikka_sockets[id];
              if (!s) return;
              delete __rikka_sockets[id];
              var fn = s.handlers && s.handlers.onClose;
              if (typeof fn !== "function") return;
              try { fn(code, reason); } catch (e) { __rikka_client_error("ws.onClose", e); }
            }

            function __rikka_ws_error(id, message) {
              var s = __rikka_sockets[id];
              if (!s) return;
              delete __rikka_sockets[id];
              var fn = s.handlers && s.handlers.onError;
              if (typeof fn === "function") {
                try { fn(new Error(String(message || "websocket failed"))); } catch (e) { __rikka_client_error("ws.onError", e); }
              } else {
                var onClose = s.handlers && s.handlers.onClose;
                if (typeof onClose === "function") {
                  try { onClose(1006, String(message || "")); } catch (e) { __rikka_client_error("ws.onClose", e); }
                }
              }
            }

            function __rikka_intercept_message(payloadJson) {
              try {
                var payload = JSON.parse(payloadJson || "{}");
                var handled = false;
                for (var i = 0; i < __rikka_interceptors.length; i++) {
                  try {
                    var r = __rikka_interceptors[i](payload);
                    if (r === true || (r && r.handled === true)) handled = true;
                  } catch (e) { __rikka_client_error("interceptor", e); }
                }
                return JSON.stringify({ ok: true, handled: handled });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            }

            globalThis.clearTimeout = function (id) { __rikka_clear_timer(id); };
            globalThis.clearInterval = function (id) { __rikka_clear_timer(id); };

            function __rikka_clear_timer(id) {
              var k = String(id);
              delete __rikka_timers[k];
              delete __rikka_timer_repeat[k];
              __host_call("timer_clear", JSON.stringify({ id: k }));
            }

            function __rikka_fire_timer(id) {
              var fn = __rikka_timers[id];
              if (!fn) return;
              if (!__rikka_timer_repeat[id]) {
                delete __rikka_timers[id];
                delete __rikka_timer_repeat[id];
              }
              try { fn(); } catch (e) { __rikka_client_error("timer", e); }
            }
        """.trimIndent()
    }

    override fun updateSettings(values: JsonObject) {
        settingsService.update(values)
    }

    private fun settingsGet(payload: String): String {
        if (!hasPermission("settings")) return errorOnly("permission denied: settings")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad settings request")
        val key = obj["key"]?.jsonPrimitive?.contentOrNull
        if (key == null) return buildJsonObject { put("values", settingsService.all()) }.toString()
        if (key.length > 256) return errorOnly("invalid settings key")
        val value = settingsService.get(key)
        return buildJsonObject {
            put("found", value != null)
            if (value != null) put("value", value) else put("value", JsonNull)
        }.toString()
    }

    private fun storageGet(payload: String): String {
        if (!hasPermission("storage")) return errorOnly("permission denied: storage")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad storage request")
        val key = obj["key"]?.jsonPrimitive?.contentOrNull ?: return errorOnly("storage key required")
        return try {
            buildJsonObject { put("value", storageService.get(key) ?: JsonNull) }.toString()
        } catch (t: Throwable) {
            errorOnly(t.message ?: "storage get failed")
        }
    }

    private fun storageSet(payload: String): String {
        if (!hasPermission("storage")) return errorOnly("permission denied: storage")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad storage request")
        val key = obj["key"]?.jsonPrimitive?.contentOrNull ?: return errorOnly("storage key required")
        val value = obj["value"] ?: JsonNull
        return try {
            storageService.set(key, value)
            okJson()
        } catch (t: Throwable) {
            errorOnly(t.message ?: "storage set failed")
        }
    }

    private fun storageRemove(payload: String): String {
        if (!hasPermission("storage")) return errorOnly("permission denied: storage")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad storage request")
        val key = obj["key"]?.jsonPrimitive?.contentOrNull ?: return errorOnly("storage key required")
        return try {
            storageService.remove(key)
            okJson()
        } catch (t: Throwable) {
            errorOnly(t.message ?: "storage remove failed")
        }
    }

    /** ws:// / wss:// → http:// / https://，便于走 OkHttp 的 HttpUrl 解析与权限比较。 */
    private fun canonicalizeWsUrl(text: String): String? {
        val t = text.trim()
        return when {
            t.startsWith("ws://", ignoreCase = true) -> "http://" + t.substring(5)
            t.startsWith("wss://", ignoreCase = true) -> "https://" + t.substring(6)
            else -> null
        }
    }

    private fun hasWsPermission(urlText: String): Boolean {
        val target = canonicalizeWsUrl(urlText)?.toHttpUrlOrNull() ?: return false
        return manifest.permissions.any { perm ->
            if (!perm.startsWith("ws:")) return@any false
            val allowed = canonicalizeWsUrl(perm.removePrefix("ws:"))?.toHttpUrlOrNull() ?: return@any false
            if (allowed.scheme != target.scheme || allowed.host != target.host || allowed.port != target.port) {
                return@any false
            }
            val prefix = allowed.encodedPath
            prefix == "/" || target.encodedPath == prefix || target.encodedPath.startsWith(prefix.trimEnd('/') + "/")
        }
    }

    private fun handleWsOpen(payload: String): String {
        if (closed) return errorJson("plugin closed")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad ws request")
        val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return errorJson("ws url required")
        if (canonicalizeWsUrl(url) == null) return errorJson("ws: url must start with ws:// or wss://")
        if (!hasWsPermission(url)) return errorJson("permission denied: declare ws:<origin> in plugin.json")
        val requestBuilder = Request.Builder().url(url)
        val headers = obj["headers"] as? JsonObject
        if (headers != null) {
            if (headers.size > 32) return errorJson("ws: too many headers")
            for ((name, value) in headers) {
                val text = (value as? JsonPrimitive)?.contentOrNull ?: continue
                val headerResult = runCatching { requestBuilder.header(name, text) }
                if (headerResult.isFailure) return errorJson("ws: invalid header $name")
            }
        }
        val id = "w${wsSeq.incrementAndGet()}"
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                postToPlugin("__rikka_ws_open(${JsonPrimitive(id)})")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                postToPlugin("__rikka_ws_message(${JsonPrimitive(id)}, ${JsonPrimitive(text)}, false)")
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                postToPlugin("__rikka_ws_message(${JsonPrimitive(id)}, ${JsonPrimitive(bytes.utf8())}, true)")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                sockets.remove(id, webSocket)
                postToPlugin("__rikka_ws_close(${JsonPrimitive(id)}, $code, ${JsonPrimitive(reason)})")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                sockets.remove(id, webSocket)
                val message = t.message ?: t.toString()
                Log.w(TAG, "plugin ${manifest.id} ws failed: $message")
                postToPlugin("__rikka_ws_error(${JsonPrimitive(id)}, ${JsonPrimitive(message)})")
            }
        }
        val socket = try {
            WS_CLIENT.newWebSocket(requestBuilder.build(), listener)
        } catch (t: Throwable) {
            return errorJson("ws: ${t.message ?: "connect failed"}")
        }
        sockets[id] = socket
        return buildJsonObject {
            put("ok", true)
            put("id", id)
        }.toString()
    }

    private fun handleWsSend(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad ws send request")
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return errorJson("ws send: id required")
        val socket = sockets[id] ?: return errorJson("ws send: not connected")
        val data = obj["data"]?.jsonPrimitive?.contentOrNull ?: ""
        val binary = obj["binary"]?.jsonPrimitive?.booleanOrNull ?: false
        val accepted = if (binary) {
            socket.send(data.toByteArray(Charsets.UTF_8).toByteString())
        } else {
            socket.send(data)
        }
        return if (accepted) okJson() else errorJson("ws send: queue full or closed")
    }

    private fun handleWsClose(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad ws close request")
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return errorJson("ws close: id required")
        val socket = sockets[id] ?: return okJson()
        val code = (obj["code"]?.jsonPrimitive?.intOrNull ?: 1000).coerceIn(1000, 4999)
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull ?: ""
        socket.close(code, reason)
        return okJson()
    }

    private fun handleNotify(payload: String): String {
        if (!hasPermission("notify")) return errorJson("permission denied: notify")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad notify request")
        val text = (obj["text"] as? JsonPrimitive)?.contentOrNull
        if (text.isNullOrBlank()) return errorJson("text is required")
        val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val rawConversationId = obj["conversationId"]
        val conversationId = when {
            rawConversationId == null || rawConversationId is JsonNull -> activeCallContext?.conversationId
            rawConversationId is JsonPrimitive && rawConversationId.isString ->
                runCatching { Uuid.parse(rawConversationId.content) }.getOrElse { return errorJson("invalid conversationId") }
            else -> return errorJson("invalid conversationId")
        }
        val err = hostBridge.notify(
            PluginNotifyRequest(manifest.id, title, text, conversationId)
        )
        return if (err == null) okJson() else errorJson(err)
    }

    private fun handleInjectMessage(payload: String): String {
        if (!hasPermission("message")) return errorJson("permission denied: message")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad injectMessage request")
        val partsArr = obj["parts"] as? JsonArray
        val parts: List<UIMessagePart> = if (partsArr != null) {
            parsePluginParts(partsArr)
        } else {
            val text = (obj["text"] as? JsonPrimitive)?.contentOrNull
            if (text.isNullOrBlank()) return errorJson("text or parts is required")
            listOf(UIMessagePart.Text(text))
        }
        if (parts.isEmpty()) return errorJson("parts is empty")
        val role = (obj["role"] as? JsonPrimitive)?.contentOrNull ?: "user"
        if (role != "user" && role != "system" && role != "assistant") {
            return errorJson("role must be user, system or assistant")
        }
        val rawConversationId = obj["conversationId"]
        val conversationId = when {
            rawConversationId == null || rawConversationId is JsonNull -> activeCallContext?.conversationId
            rawConversationId is JsonPrimitive && rawConversationId.isString ->
                runCatching { Uuid.parse(rawConversationId.content) }.getOrElse { return errorJson("invalid conversationId") }
            else -> return errorJson("invalid conversationId")
        } ?: return errorJson("conversationId required outside tool/event context")
        val persist = obj["persist"]?.let { (it as? JsonPrimitive)?.booleanOrNull ?: return errorJson("invalid persist") } ?: true
        val modelVisible = obj["modelVisible"]?.let { (it as? JsonPrimitive)?.booleanOrNull ?: return errorJson("invalid modelVisible") } ?: true
        val trigger = obj["trigger"]?.let { (it as? JsonPrimitive)?.booleanOrNull ?: return errorJson("invalid trigger") } ?: true
        val err = hostBridge.injectMessage(
            PluginInjectMessageRequest(
                pluginId = manifest.id,
                conversationId = conversationId,
                parts = parts,
                role = role,
                persist = persist,
                modelVisible = modelVisible,
                trigger = trigger,
            )
        )
        return if (err == null) okJson() else errorJson(err)
    }

    private fun handleFileSave(payload: String): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        return try {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                ?: throw IllegalArgumentException("bad files.save request")
            val name = (pluginStringField(obj, "name") ?: pluginStringField(obj, "fileName"))
                ?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("name is required")
            val mime = pluginStringField(obj, "mime")?.takeIf { it.isNotBlank() }
            val text = pluginStringField(obj, "text")
            val base64 = pluginStringField(obj, "base64")
            if ((text == null) == (base64 == null)) {
                throw IllegalArgumentException("text or base64 is required (mutually exclusive)")
            }
            savedFileJson(fileService.save(name, mime, text, base64)).toString()
        } catch (t: Throwable) {
            errorJson(t.message ?: "files.save failed")
        }
    }

    private fun handleFileBegin(payload: String): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        return try {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                ?: throw IllegalArgumentException("bad files.begin request")
            val name = (pluginStringField(obj, "name") ?: pluginStringField(obj, "fileName"))
                ?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("name is required")
            val mime = pluginStringField(obj, "mime")?.takeIf { it.isNotBlank() }
            val writer = fileService.begin(name, mime)
            buildJsonObject {
                put("ok", true)
                put("id", writer.id)
                put("fileName", writer.fileName)
                put("mime", writer.mime)
            }.toString()
        } catch (t: Throwable) {
            errorJson(t.message ?: "files.begin failed")
        }
    }

    private fun handleFileAppend(payload: String): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        return try {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                ?: throw IllegalArgumentException("bad files.append request")
            val id = pluginStringField(obj, "id")?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("id is required")
            val text = pluginStringField(obj, "text")
            val base64 = pluginStringField(obj, "base64")
            if ((text == null) == (base64 == null)) {
                throw IllegalArgumentException("text or base64 is required (mutually exclusive)")
            }
            val size = if (text != null) {
                fileService.appendText(id, text)
            } else {
                fileService.appendBase64(id, base64!!)
            }
            buildJsonObject {
                put("ok", true)
                put("size", size)
            }.toString()
        } catch (t: Throwable) {
            errorJson(t.message ?: "files.append failed")
        }
    }

    private fun handleFileFinish(payload: String): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        return try {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                ?: throw IllegalArgumentException("bad files.finish request")
            val id = pluginStringField(obj, "id")?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("id is required")
            savedFileJson(fileService.finish(id)).toString()
        } catch (t: Throwable) {
            errorJson(t.message ?: "files.finish failed")
        }
    }

    private fun handleFileCancel(payload: String): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        return try {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                ?: throw IllegalArgumentException("bad files.cancel request")
            val id = pluginStringField(obj, "id")?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("id is required")
            buildJsonObject {
                put("ok", true)
                put("cancelled", fileService.cancel(id))
            }.toString()
        } catch (t: Throwable) {
            errorJson(t.message ?: "files.cancel failed")
        }
    }

    private fun handleFileList(): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        return launchJsonRequest("fl", fileSeq) {
            val files = fileService.list()
            buildJsonObject {
                put("files", buildJsonArray {
                    files.forEach { add(savedFileJson(it)) }
                })
            }.toString()
        }
    }

    private fun handleFileRead(payload: String): String {
        if (!hasPermission("files")) return errorJson("permission denied: files")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad files.read request")
        val id = try {
            pluginStringField(obj, "id")?.takeIf { it.isNotBlank() }
                ?: return errorJson("id is required")
        } catch (t: Throwable) {
            return errorJson(t.message ?: "bad files.read request")
        }
        return launchJsonRequest("fr", fileSeq) {
            val data = fileService.read(id, 12L * 1024 * 1024)
            buildJsonObject {
                put("type", "document")
                put("id", data.file.id)
                put("url", data.file.url)
                put("fileName", data.file.fileName)
                put("mime", data.file.mime)
                put("size", data.file.size)
                put("base64", data.base64)
            }.toString()
        }
    }

    private fun pluginStringField(obj: JsonObject, key: String): String? {
        val v = obj[key] ?: return null
        if (v is JsonNull) return null
        if (v !is JsonPrimitive || !v.isString) throw IllegalArgumentException("$key must be a string")
        return v.content
    }

    private fun savedFileJson(meta: PluginSavedFileMeta): JsonObject = buildJsonObject {
        put("type", "document")
        put("url", meta.url)
        put("fileName", meta.fileName)
        put("mime", meta.mime)
        put("size", meta.size)
        put("id", meta.id)
    }

    private fun handleReadAttachment(payload: String): String {
        if (!hasPermission("media")) return errorJson("permission denied: media")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad readAttachment request")
        val url = (obj["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return errorJson("url is required")
        val id = "a" + attachmentSeq.incrementAndGet()
        val callContext = activeCallContext
        networkScope.launch {
            val result = runCatching { readPluginAttachment(context, url) }
            if (closed) return@launch
            val data = result.getOrNull()
            if (data != null) {
                val info = buildJsonObject {
                    put("mime", data.mime)
                    put("size", data.size)
                    put("base64", data.base64)
                }.toString()
                postToPlugin("__rikka_resolve(${JsonPrimitive(id)}, true, ${JsonPrimitive(info)})", callContext)
            } else {
                val message = result.exceptionOrNull()?.message ?: "read attachment failed"
                postToPlugin("__rikka_resolve(${JsonPrimitive(id)}, false, ${JsonPrimitive(message)})", callContext)
            }
        }
        return buildJsonObject {
            put("ok", true)
            put("async", true)
            put("id", id)
        }.toString()
    }

    private fun handleSessionCurrent(payload: String): String {
        if (!hasPermission("session")) return errorJson("permission denied: session")
        val cid = activeCallContext?.conversationId
            ?: return errorJson("conversationId required outside tool/event context")
        return launchSessionRequest { sessionServiceProvider().summaryJson(cid) }
    }

    private fun handleSessionGet(payload: String): String {
        if (!hasPermission("session")) return errorJson("permission denied: session")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad session request")
        val cid = resolveSessionConversationId(obj)
            ?: return errorJson(sessionConversationError(obj))
        return launchSessionRequest { sessionServiceProvider().summaryJson(cid) }
    }

    private fun handleSessionMessages(payload: String): String {
        if (!hasPermission("session")) return errorJson("permission denied: session")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad session request")
        val cid = resolveSessionConversationId(obj)
            ?: return errorJson(sessionConversationError(obj))
        val offset = (obj["offset"] as? JsonPrimitive)?.intOrNull ?: 0
        val limit = (obj["limit"] as? JsonPrimitive)?.intOrNull ?: 50
        return launchSessionRequest { sessionServiceProvider().messagesJson(cid, offset, limit) }
    }

    private fun handleSessionMessage(payload: String): String {
        if (!hasPermission("session")) return errorJson("permission denied: session")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad session request")
        val cid = resolveSessionConversationId(obj)
            ?: return errorJson(sessionConversationError(obj))
        val rawMessageId = (obj["messageId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return errorJson("messageId is required")
        val messageId = runCatching { Uuid.parse(rawMessageId) }.getOrNull()
            ?: return errorJson("invalid messageId")
        return launchSessionRequest { sessionServiceProvider().messageJson(cid, messageId) }
    }

    private fun resolveSessionConversationId(obj: JsonObject): Uuid? {
        val raw = obj["conversationId"]
        return when {
            raw == null || raw is JsonNull -> activeCallContext?.conversationId
            raw is JsonPrimitive && raw.isString -> runCatching { Uuid.parse(raw.content) }.getOrNull()
            else -> null
        }
    }

    private fun sessionConversationError(obj: JsonObject): String {
        val raw = obj["conversationId"]
        return if (raw == null || raw is JsonNull) {
            "conversationId required outside tool/event context"
        } else {
            "invalid conversationId"
        }
    }

    private fun launchSessionRequest(work: suspend () -> String): String =
        launchJsonRequest("s", sessionSeq, work)

    private fun launchJsonRequest(prefix: String, seq: AtomicLong, work: suspend () -> String): String {
        val id = prefix + seq.incrementAndGet()
        val callContext = activeCallContext
        networkScope.launch {
            val result = runCatching { work() }
            if (closed) return@launch
            result.fold(
                onSuccess = { payload ->
                    postToPlugin("__rikka_resolve(${JsonPrimitive(id)}, true, ${JsonPrimitive(payload)})", callContext)
                },
                onFailure = { err ->
                    val message = err.message ?: "request failed"
                    postToPlugin("__rikka_resolve(${JsonPrimitive(id)}, false, ${JsonPrimitive(message)})", callContext)
                }
            )
        }
        return buildJsonObject {
            put("ok", true)
            put("async", true)
            put("id", id)
        }.toString()
    }

    private fun handleAiListProviders(payload: String): String {
        if (!hasPermission("ai")) return errorJson("permission denied: ai")
        return launchJsonRequest("i", aiSeq) { aiServiceProvider().listProvidersJson() }
    }

    private fun handleAiListModels(payload: String): String {
        if (!hasPermission("ai")) return errorJson("permission denied: ai")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad ai request")
        val raw = obj["providerId"]
        val providerId = when {
            raw == null || raw is JsonNull -> null
            raw is JsonPrimitive && raw.isString -> raw.content
            else -> return errorJson("providerId must be a string")
        }
        return launchJsonRequest("i", aiSeq) { aiServiceProvider().listModelsJson(providerId) }
    }

    private fun handleAiChat(payload: String): String {
        if (!hasPermission("ai")) return errorJson("permission denied: ai")
        val callContext = activeCallContext
        return launchJsonRequest("i", aiSeq) { aiServiceProvider().chatJson(payload, callContext) }
    }

    private fun handleAssistantList(payload: String): String {
        if (!hasPermission("assistants")) return errorJson("permission denied: assistants")
        return launchJsonRequest("as", assistantSeq) { aiServiceProvider().listAssistantsJson() }
    }

    private fun handleAssistantCurrent(payload: String): String {
        if (!hasPermission("assistants")) return errorJson("permission denied: assistants")
        val callContext = activeCallContext
        return launchJsonRequest("as", assistantSeq) { aiServiceProvider().currentAssistantJson(callContext) }
    }

    private fun handleAssistantGet(payload: String): String {
        if (!hasPermission("assistants")) return errorJson("permission denied: assistants")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorJson("bad assistant request")
        val raw = obj["assistantId"]
        val assistantId = when {
            raw == null || raw is JsonNull -> null
            raw is JsonPrimitive && raw.isString -> raw.content
            else -> return errorJson("assistantId must be a string")
        }
        val callContext = activeCallContext
        return launchJsonRequest("as", assistantSeq) {
            aiServiceProvider().getAssistantJson(assistantId, callContext)
        }
    }

    private fun handleHttpFetch(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad fetch request")
        val spec = try {
            parsePluginHttpRequest(manifest, obj)
        } catch (t: Throwable) {
            return errorOnly(t.message ?: "fetch: bad request")
        }
        val id = "f${fetchSeq.incrementAndGet()}"
        val callContext = activeCallContext
        networkScope.launch {
            val result = runCatching {
                withTimeout(spec.timeoutMs.toLong()) {
                    executePluginHttp(manifest, spec)
                }
            }
            if (closed) return@launch
            val info = result.getOrNull()
            val err = result.exceptionOrNull()
            if (info != null) {
                postToPlugin("__rikka_resolve(${JsonPrimitive(id)}, true, ${JsonPrimitive(info.toString())})", callContext)
                Log.i(TAG, "plugin ${manifest.id} fetch ${spec.method} ${spec.url.host}${spec.url.encodedPath} -> ${info["status"]}")
            } else {
                val message = when (err) {
                    is TimeoutCancellationException -> "timeout after ${spec.timeoutMs}ms"
                    else -> err?.message ?: "fetch failed"
                }
                postToPlugin("__rikka_resolve(${JsonPrimitive(id)}, false, ${JsonPrimitive(message)})", callContext)
                Log.w(TAG, "plugin ${manifest.id} fetch ${spec.method} ${spec.url.host}${spec.url.encodedPath} failed: $message")
            }
        }
        return buildJsonObject {
            put("async", true)
            put("id", id)
        }.toString()
    }

    private fun handleHttpStreamStart(payload: String): String {
        if (closed) return errorOnly("plugin closed")
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad fetchStream request")
        val spec = try {
            parsePluginHttpRequest(manifest, obj)
        } catch (t: Throwable) {
            return errorOnly(t.message ?: "fetchStream: bad request")
        }
        val id = "s${streamSeq.incrementAndGet()}"
        val job = networkScope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]
            try {
                streamPluginHttp(manifest, spec) { event ->
                    if (closed) throw CancellationException("plugin closed")
                    val script = when (event) {
                        is PluginHttpStreamEvent.Open -> {
                            val info = buildJsonObject {
                                put("status", event.status)
                                put("url", event.url)
                                put("redirects", event.redirects)
                                put("headers", JsonObject(event.headers.mapValues { JsonPrimitive(it.value) }))
                            }.toString()
                            "__rikka_stream_open(${JsonPrimitive(id)}, ${JsonPrimitive(info)})"
                        }
                        is PluginHttpStreamEvent.Chunk ->
                            "__rikka_stream_chunk(${JsonPrimitive(id)}, ${JsonPrimitive(event.data)})"
                        PluginHttpStreamEvent.End -> "__rikka_stream_end(${JsonPrimitive(id)})"
                    }
                    postStreamScript(script)
                }
                Log.i(TAG, "plugin ${manifest.id} fetchStream ${spec.method} ${spec.url.host}${spec.url.encodedPath} done")
            } catch (e: TimeoutCancellationException) {
                if (!closed && streamJobs[id] === thisJob) {
                    val message = "timeout after ${spec.timeoutMs}ms waiting for response headers"
                    Log.w(TAG, "plugin ${manifest.id} fetchStream ${spec.method} ${spec.url.host}${spec.url.encodedPath} failed: $message")
                    postStreamScript("__rikka_stream_error(${JsonPrimitive(id)}, ${JsonPrimitive(message)})")
                }
            } catch (e: CancellationException) {
                // 主动取消或插件关闭，不再回调
            } catch (t: Throwable) {
                if (!closed && streamJobs[id] === thisJob) {
                    val message = t.message ?: "fetchStream failed"
                    Log.w(TAG, "plugin ${manifest.id} fetchStream ${spec.method} ${spec.url.host}${spec.url.encodedPath} failed: $message")
                    postStreamScript("__rikka_stream_error(${JsonPrimitive(id)}, ${JsonPrimitive(message)})")
                }
            } finally {
                if (thisJob != null) streamJobs.remove(id, thisJob)
            }
        }
        streamJobs[id] = job
        job.start()
        return buildJsonObject {
            put("ok", true)
            put("id", id)
        }.toString()
    }

    private fun handleHttpStreamCancel(payload: String): String {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            ?: return errorOnly("bad fetchStream cancel request")
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return errorOnly("fetchStream cancel: id required")
        val job = streamJobs.remove(id)
        job?.cancel()
        return buildJsonObject {
            put("ok", true)
            put("cancelled", job != null)
        }.toString()
    }

    private suspend fun postStreamScript(script: String) {
        withContext(dispatcher) {
            if (closed) return@withContext
            val c = ctx ?: return@withContext
            runCatching { c.evaluate(script) }.onFailure {
                Log.w(TAG, "plugin ${manifest.id} stream callback failed: ${it.message}")
            }
        }
    }

    private fun postToPlugin(script: String, callContext: PluginCallContext? = null) {
        if (closed) return
        runCatching {
            executor.execute {
                if (closed) return@execute
                val c = ctx ?: return@execute
                val prevContext = activeCallContext
                activeCallContext = callContext
                try {
                    runCatching { c.evaluate(script) }.onFailure {
                        Log.w(TAG, "plugin ${manifest.id} callback failed: ${it.message}")
                    }
                } finally {
                    activeCallContext = prevContext
                }
            }
        }.onFailure {
            Log.w(TAG, "plugin ${manifest.id} post failed: ${it.message}")
        }
    }

    override fun handlesEvent(event: String): Boolean = event in registeredEvents

    override fun postEvent(event: String, payloadJson: String) {
        if (event !in registeredEvents) return
        val payload = runCatching { json.parseToJsonElement(payloadJson).jsonObject }.getOrNull()
        val cid = (payload?.get("conversationId") as? JsonPrimitive)?.contentOrNull
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        val aid = (payload?.get("assistantId") as? JsonPrimitive)?.contentOrNull
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        val eventContext = if (cid != null || aid != null) PluginCallContext(cid, aid) else null
        postToPlugin("__rikka_emit(${JsonPrimitive(event)}, ${JsonPrimitive(payloadJson)})", eventContext)
    }

    override suspend fun interceptUserMessage(payloadJson: String): Boolean {
        if (lastError != null || closed) return false
        val raw = withTimeoutOrNull(INTERCEPT_TIMEOUT_MS) {
            withContext(dispatcher) {
                if (closed) return@withContext null
                val c = ctx ?: return@withContext null
                val payload = runCatching { json.parseToJsonElement(payloadJson).jsonObject }.getOrNull()
                val cid = (payload?.get("conversationId") as? JsonPrimitive)?.contentOrNull
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                val aid = (payload?.get("assistantId") as? JsonPrimitive)?.contentOrNull
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                val prevContext = activeCallContext
                if (cid != null || aid != null) activeCallContext = PluginCallContext(cid, aid)
                try {
                    c.evaluate("__rikka_intercept_message(${JsonPrimitive(payloadJson)})") as? String
                } finally {
                    activeCallContext = prevContext
                }
            }
        }
        if (raw == null) {
            Log.w(TAG, "plugin ${manifest.id} interceptor timed out")
            return false
        }
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return false
        return obj["handled"]?.jsonPrimitive?.booleanOrNull == true
    }

    override fun buildTools(context: PluginCallContext?): List<Tool> {
        if (lastError != null) return emptyList()
        return toolMetas.map { meta ->
            Tool(
                name = "plugin__${manifest.id}__${meta.name}",
                description = meta.description,
                parameters = { meta.parameters?.let(::toInputSchema) },
                needsApproval = { false },
                execute = { args -> callTool(meta.name, args.toString(), context) },
            )
        }
    }

    override fun promptSections(): List<PluginPromptEntry> = promptEntries

    private fun toInputSchema(schema: JsonObject): InputSchema {
        val props = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = (schema["required"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.takeIf { it.isNotEmpty() }
        return InputSchema.Obj(properties = props, required = required)
    }

    suspend fun callTool(name: String, argsJson: String, context: PluginCallContext? = null): List<UIMessagePart> = withContext(dispatcher) {
        val c = ctx
        if (closed || c == null) {
            return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id} is not running"))
        }
        val ctxJson = context?.let {
            buildJsonObject {
                it.conversationId?.let { cid -> put("conversationId", cid.toString()) }
                it.assistantId?.let { aid -> put("assistantId", aid.toString()) }
            }.toString()
        } ?: "{}"
        val callId = "tc${toolCallSeq.incrementAndGet()}"
        val waiting = CompletableDeferred<String>()
        pendingToolCalls[callId] = waiting
        try {
            val call = "__rikka_call_tool(${JsonPrimitive(name)}, ${JsonPrimitive(argsJson)}, ${JsonPrimitive(ctxJson)}, ${JsonPrimitive(callId)})"
            val initial: String? = try {
                val prevContext = activeCallContext
                activeCallContext = context
                try {
                    c.evaluate(call) as? String
                } finally {
                    activeCallContext = prevContext
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "plugin ${manifest.id} tool $name threw: ${t.message}")
                return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id} error: ${t.message ?: t}"))
            }
            val pending = runCatching {
                json.parseToJsonElement(initial.orEmpty()).jsonObject["pending"]?.jsonPrimitive?.booleanOrNull == true
            }.getOrDefault(false)
            val raw: String? = if (pending) {
                val completed = withTimeoutOrNull(ASYNC_TOOL_TIMEOUT_MS) { waiting.await() }
                if (completed == null) {
                    Log.w(TAG, "plugin ${manifest.id} tool $name async timed out after ${ASYNC_TOOL_TIMEOUT_MS}ms")
                    return@withContext listOf(
                        UIMessagePart.Text("plugin ${manifest.id}: tool $name timed out after ${ASYNC_TOOL_TIMEOUT_MS / 1000}s")
                    )
                }
                completed
            } else {
                initial
            }
            parseToolResult(raw)
        } finally {
            pendingToolCalls.remove(callId)
        }
    }

    override suspend fun transformMessages(
        kind: String,
        messages: List<UIMessage>,
        tctx: TransformerContext,
    ): List<UIMessage> {
        if (lastError != null) return messages
        val count = if (kind == "input") inputTransformerCount else outputTransformerCount
        if (count <= 0) return messages
        val encoded = runCatching {
            JsonInstant.encodeToString(ListSerializer(UIMessage.serializer()), messages)
        }.getOrElse {
            Log.w(TAG, "plugin ${manifest.id} transformer $kind encode failed: ${it.message}")
            return messages
        }
        val ctxJson = buildJsonObject {
            put("assistantId", tctx.assistant.id.toString())
            put("assistantName", tctx.assistant.name)
            put("conversationId", tctx.conversationId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
            put("modelId", tctx.model.id.toString())
            put("generationType", tctx.generationType.name)
        }.toString()
        val raw = withTimeoutOrNull(TRANSFORMER_TIMEOUT_MS) {
            withContext(dispatcher) {
                if (closed) null else runCatching {
                    val c = ctx ?: return@runCatching null
                    val prevContext = activeCallContext
                    activeCallContext = PluginCallContext(tctx.conversationId, tctx.assistant.id)
                    try {
                        c.evaluate(
                            "__rikka_apply_transformers(${JsonPrimitive(kind)}, ${JsonPrimitive(encoded)}, ${JsonPrimitive(ctxJson)})"
                        ) as? String
                    } finally {
                        activeCallContext = prevContext
                    }
                }.getOrElse {
                    Log.w(TAG, "plugin ${manifest.id} transformer $kind failed: ${it.message}")
                    null
                }
            }
        }
        if (raw == null) {
            Log.w(TAG, "plugin ${manifest.id} transformer $kind timed out or returned nothing")
            return messages
        }
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        if (obj == null || obj["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            val err = obj?.get("error")?.jsonPrimitive?.contentOrNull ?: "bad result"
            Log.w(TAG, "plugin ${manifest.id} transformer $kind rejected: $err")
            return messages
        }
        val value = obj["value"] ?: return messages
        return runCatching {
            JsonInstant.decodeFromString(ListSerializer(UIMessage.serializer()), value.toString())
        }.getOrElse {
            Log.w(TAG, "plugin ${manifest.id} transformer $kind decode failed: ${it.message}")
            messages
        }
    }

    private fun parseToolResult(raw: String?): List<UIMessagePart> {
        if (raw.isNullOrBlank()) {
            return listOf(UIMessagePart.Text("plugin ${manifest.id}: empty result"))
        }
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return listOf(UIMessagePart.Text("plugin ${manifest.id}: bad result"))
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val err = obj["error"]?.jsonPrimitive?.contentOrNull ?: "failed"
            return listOf(UIMessagePart.Text("plugin ${manifest.id}: $err"))
        }
        val parts = obj["parts"] as? JsonArray
            ?: return listOf(UIMessagePart.Text(obj["value"]?.jsonPrimitive?.contentOrNull ?: "ok"))
        val out = parsePluginParts(parts)
        return out.ifEmpty { listOf(UIMessagePart.Text("plugin ${manifest.id}: empty parts")) }
    }

    /** 解析插件 part 数组：text/image/document/video/audio；其他类型丢弃。 */
    private fun parsePluginParts(parts: JsonArray): List<UIMessagePart> = parts.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val type = o["type"]?.jsonPrimitive?.contentOrNull
        when (type) {
            "text" -> o["text"]?.jsonPrimitive?.contentOrNull?.let { UIMessagePart.Text(it) }
            "image" -> mediaUrlFromPart(o, "image/png")?.let { UIMessagePart.Image(url = it) }
            "video" -> mediaUrlFromPart(o, "video/mp4")?.let {
                UIMessagePart.Video(url = it, metadata = partMetadata(o))
            }
            "audio" -> mediaUrlFromPart(o, "audio/mpeg")?.let {
                UIMessagePart.Audio(url = it, metadata = partMetadata(o))
            }
            "document" -> {
                val url = o["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (url != null) {
                    val fileName = o["fileName"]?.jsonPrimitive?.contentOrNull
                        ?: o["name"]?.jsonPrimitive?.contentOrNull ?: "file"
                    val mime = o["mime"]?.jsonPrimitive?.contentOrNull
                        ?: o["mimeType"]?.jsonPrimitive?.contentOrNull ?: "text/plain"
                    UIMessagePart.Document(url = url, fileName = fileName, mime = mime)
                } else null
            }
            else -> null
        }
    }

    /** 媒体 part 的 metadata（如 headers）；插件可在 part JSON 里给 metadata 对象。 */
    private fun partMetadata(o: JsonObject): JsonObject? = o["metadata"] as? JsonObject

    /** 配插件 part JSON 里的 url 或 data+mimeType 转成 UIMessagePart 用的 url（data URL）。 */
    private fun mediaUrlFromPart(o: JsonObject, defaultMime: String = "application/octet-stream"): String? {
        val url = o["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (url != null) return url
        val data = o["data"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        if (data.length > MAX_TOOL_IMAGE_BASE64_CHARS) return null
        val mime = o["mimeType"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: defaultMime
        return "data:$mime;base64,$data"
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
        pendingToolCalls.values.forEach { runCatching { it.complete(errorJson("plugin closed")) } }
        pendingToolCalls.clear()
        runCatching { fileService.close() }
        timerFutures.values.forEach { runCatching { it.cancel(false) } }
        timerFutures.clear()
        sockets.values.forEach { runCatching { it.close(1000, "plugin closed") } }
        sockets.clear()
        streamJobs.values.forEach { runCatching { it.cancel() } }
        streamJobs.clear()
        networkScope.cancel()
        val finished = withTimeoutOrNull(3000) {
            withContext(dispatcher) {
                runCatching { ctx?.destroy() }
                ctx = null
            }
            true
        }
        if (finished == null) {
            Log.w(TAG, "plugin ${manifest.id} close timed out (JS thread busy)")
        }
        runCatching { dispatcher.close() }
        runCatching { executor.shutdownNow() }
    }
}
