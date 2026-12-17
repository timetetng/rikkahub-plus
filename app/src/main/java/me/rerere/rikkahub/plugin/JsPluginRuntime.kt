package me.rerere.rikkahub.plugin

import android.util.Log
import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.concurrent.Executors

private const val TAG = "JsPluginRuntime"
private const val PLUGIN_MEMORY_LIMIT_BYTES = 64 * 1024 * 1024

internal data class PluginToolMeta(
    val name: String,
    val description: String,
    val parameters: JsonObject?,
)

/**
 * 一个插件的 JS 运行时：专属单线程 + 一个 QuickJSContext。
 * QuickJSContext 只能在其创建线程上调用（wrapper 的 checkSameThread 约束）。
 */
class JsPluginRuntime(
    val manifest: PluginManifest,
    private val pluginDir: File,
    private val json: Json,
) {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "plugin-${manifest.id}") }
    private val dispatcher = executor.asCoroutineDispatcher()
    private var ctx: QuickJSContext? = null

    private val lock = Any()
    private val toolRegs = mutableListOf<PluginToolMeta>()
    private val promptRegs = mutableListOf<String>()

    @Volatile
    private var toolMetas: List<PluginToolMeta> = emptyList()

    @Volatile
    private var promptTexts: List<String> = emptyList()

    @Volatile
    var lastError: String? = null
        private set

    suspend fun start() = withContext(dispatcher) {
        try {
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
            c.evaluate(SHIM_JS)
            c.evaluate(code)
            lastError = null
        } catch (t: Throwable) {
            lastError = t.message ?: t.toString()
            Log.w(TAG, "plugin ${manifest.id} start failed: $lastError")
        }
        synchronized(lock) {
            toolMetas = toolRegs.toList()
            promptTexts = promptRegs.toList()
        }
        Log.i(TAG, "plugin ${manifest.id} loaded: tools=${toolMetas.size} prompts=${promptTexts.size} err=$lastError")
    }

    private fun isInside(root: File, file: File): Boolean = runCatching {
        file.canonicalFile.path.startsWith(root.canonicalFile.path + File.separator)
    }.getOrDefault(false)

    /** 只能从插件线程（evaluate 期间）调用。 */
    private fun hostCall(method: String, payload: String): String = when (method) {
        "register_tool" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val name = obj?.get("name")?.jsonPrimitive?.contentOrNull
            if (name.isNullOrBlank() || !PluginValidation.validToolName(name)) {
                buildJsonObject {
                    put("ok", false)
                    put("error", "invalid tool name")
                }.toString()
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
                buildJsonObject { put("ok", true) }.toString()
            }
        }

        "register_prompt" -> {
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
            val content = obj?.get("content")?.jsonPrimitive?.contentOrNull
            if (!content.isNullOrBlank()) {
                synchronized(lock) { promptRegs.add(content) }
            }
            buildJsonObject { put("ok", true) }.toString()
        }

        "log" -> {
            val msg = runCatching {
                json.parseToJsonElement(payload).jsonObject["msg"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            Log.i(TAG, "[${manifest.id}] $msg")
            "null"
        }

        else -> buildJsonObject {
            put("ok", false)
            put("error", "unknown host method: $method")
        }.toString()
    }

    fun buildTools(): List<Tool> {
        if (lastError != null) return emptyList()
        return toolMetas.map { meta ->
            Tool(
                name = "plugin__${manifest.id}__${meta.name}",
                description = meta.description,
                parameters = { meta.parameters?.let(::toInputSchema) },
                needsApproval = { false },
                execute = { args -> callTool(meta.name, args.toString()) },
            )
        }
    }

    fun promptSections(): List<String> = promptTexts

    private fun toInputSchema(schema: JsonObject): InputSchema {
        val props = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = (schema["required"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.takeIf { it.isNotEmpty() }
        return InputSchema.Obj(properties = props, required = required)
    }

    suspend fun callTool(name: String, argsJson: String): List<UIMessagePart> = withContext(dispatcher) {
        val c = ctx
        if (c == null) {
            return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id} is not running"))
        }
        val call = "__rikka_call_tool(${JsonPrimitive(name)}, ${JsonPrimitive(argsJson)})"
        val raw: String? = try {
            c.evaluate(call) as? String
        } catch (t: Throwable) {
            Log.w(TAG, "plugin ${manifest.id} tool $name threw: ${t.message}")
            return@withContext listOf(UIMessagePart.Text("plugin ${manifest.id} error: ${t.message ?: t}"))
        }
        parseToolResult(raw)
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
        val out = parts.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val type = o["type"]?.jsonPrimitive?.contentOrNull
            when (type) {
                "text" -> o["text"]?.jsonPrimitive?.contentOrNull?.let { UIMessagePart.Text(it) }
                else -> null
            }
        }
        return out.ifEmpty { listOf(UIMessagePart.Text("plugin ${manifest.id}: empty parts")) }
    }

    suspend fun close() {
        withContext(dispatcher) {
            runCatching { ctx?.destroy() }
            ctx = null
        }
        runCatching { dispatcher.close() }
        runCatching { executor.shutdownNow() }
    }

    companion object {
        private val SHIM_JS = """
            var __rikka_tools = {};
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
                __host_call("register_prompt", JSON.stringify({ id: (section && section.id) || "main", content: content }));
              },
              log: function (msg) { __host_call("log", JSON.stringify({ msg: String(msg) })); }
            };
            function __rikka_call_tool(name, argsJson) {
              var def = __rikka_tools[name];
              if (!def) return JSON.stringify({ ok: false, error: "unknown tool: " + name });
              try {
                var args = JSON.parse(argsJson);
                var parts = def.execute(args);
                return JSON.stringify({ ok: true, parts: parts === undefined ? null : parts });
              } catch (e) {
                return JSON.stringify({ ok: false, error: String(e && e.message || e) });
              }
            }
        """.trimIndent()
    }
}
