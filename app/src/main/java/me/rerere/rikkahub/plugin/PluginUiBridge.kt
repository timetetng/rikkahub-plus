package me.rerere.rikkahub.plugin

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val PLUGIN_UI_HOST = "plugin.rikkahub.local"
internal const val PLUGIN_UI_BASE_URL = "https://$PLUGIN_UI_HOST"

internal fun pluginUiUrl(pluginId: String, entry: String): String =
    "$PLUGIN_UI_BASE_URL/$pluginId/${entry.trimStart('/')}"

internal fun isPluginUiUrl(url: String): Boolean {
    val uri = Uri.parse(url)
    return uri.scheme.equals("https", ignoreCase = true) && uri.host.equals(PLUGIN_UI_HOST, ignoreCase = true)
}

/** 在系统浏览器/邮件中打开外部链接；仅允许 http(s)/mailto。 */
internal fun openPluginExternalUrl(context: Context, url: String): Boolean {
    val uri = Uri.parse(url)
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https" && scheme != "mailto") return false
    return runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
}

data class PluginUiTheme(
    val dark: Boolean,
    val surface: String,
    val surfaceContainer: String,
    val surfaceContainerHigh: String,
    val onSurface: String,
    val onSurfaceVariant: String,
    val primary: String,
    val primaryContainer: String,
    val onPrimaryContainer: String,
    val outline: String,
    val error: String,
)

/**
 * WebView 里的 window.rikka 宿主桥；接口由 PluginUiWebView 以 [INTERFACE_NAME] 注入。
 * 同步方法直接返回 JSON 字符串；异步方法返回 {ok:true,async:true,id}，稍后经
 * evaluateJs 调用 window.__rikkaUiResolve(id, ok, payload) 兑现 Promise。
 */
class PluginUiBridge(
    context: Context,
    private val pluginManager: PluginManager,
    private val pluginId: String,
    private val pageId: String? = null,
    private val toolDataJson: String? = null,
    private val theme: PluginUiTheme,
    private val onResize: ((Int) -> Unit)? = null,
    private val evaluateJs: ((String) -> Unit)? = null,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asyncSeq = AtomicLong(0)
    private val closed = AtomicBoolean(false)

    companion object {
        const val INTERFACE_NAME = "__RikkaHost"
        private const val TAG = "PluginUi"
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { scope.cancel() }
        }
    }

    @JavascriptInterface
    fun call(method: String, argsJson: String): String = try {
        val args = runCatching { Json.parseToJsonElement(argsJson).jsonObject }
            .getOrDefault(JsonObject(emptyMap()))
        when (method) {
            "context" -> ok(buildContextJson())
            "storage.get" -> ok(pluginManager.readUiStorage(pluginId, stringArg(args, "key")) ?: JsonNull)
            "storage.set" -> {
                val key = stringArg(args, "key")
                pluginManager.writeUiStorage(pluginId, key, args["value"] ?: JsonNull)
                ok()
            }
            "storage.remove" -> {
                pluginManager.removeUiStorage(pluginId, stringArg(args, "key"))
                ok()
            }
            "settings.get" -> ok(pluginManager.readUiSettings(pluginId)[stringArg(args, "key")] ?: JsonNull)
            "settings.all" -> ok(JsonObject(pluginManager.readUiSettings(pluginId)))
            "notify" -> {
                val error = pluginManager.notifyUi(
                    pluginId = pluginId,
                    title = optionalString(args, "title"),
                    text = stringArg(args, "text"),
                )
                if (error != null) error(error) else ok()
            }
            "log" -> {
                Log.i(TAG, "[$pluginId] ${optionalString(args, "message").orEmpty()}")
                ok()
            }
            "openUrl" -> {
                val url = stringArg(args, "url")
                Handler(Looper.getMainLooper()).post { openPluginExternalUrl(appContext, url) }
                ok()
            }
            "resize" -> {
                val raw = (args["height"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                    ?: error("height must be a number")
                if (!raw.isFinite()) error("height must be finite")
                val heightDp = raw.toInt().coerceIn(60, 1400)
                Handler(Looper.getMainLooper()).post { onResize?.invoke(heightDp) }
                ok(JsonPrimitive(heightDp))
            }
            "tool.data" -> {
                val raw = toolDataJson ?: error("tool.data is only available in tool cards")
                ok(Json.parseToJsonElement(raw))
            }
            "fetch" -> launchAsync {
                pluginManager.uiFetch(pluginId, args)
            }
            "files.save" -> launchAsync {
                val name = optionalString(args, "name") ?: optionalString(args, "fileName")
                if (name.isNullOrBlank()) throw IllegalArgumentException("name is required")
                val mime = optionalString(args, "mime")?.takeIf { it.isNotBlank() }
                val text = optionalString(args, "text")
                val base64 = optionalString(args, "base64")
                if ((text == null) == (base64 == null)) {
                    throw IllegalArgumentException("text or base64 is required (mutually exclusive)")
                }
                val meta = pluginManager.uiSaveFile(pluginId, name, mime, text, base64)
                fileInfoJson(meta).toString()
            }
            "files.list" -> launchAsync {
                val files = pluginManager.uiListFiles(pluginId)
                buildJsonObject {
                    put("files", buildJsonArray {
                        files.forEach { add(fileInfoJson(it)) }
                    })
                }.toString()
            }
            "files.read" -> launchAsync {
                val id = (optionalString(args, "id") ?: optionalString(args, "fileId"))
                    ?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("id is required")
                val data = pluginManager.uiReadFile(pluginId, id)
                buildJsonObject {
                    put("id", data.file.id)
                    put("url", data.file.url)
                    put("fileName", data.file.fileName)
                    put("mime", data.file.mime)
                    put("size", data.file.size)
                    put("base64", data.base64)
                }.toString()
            }
            "attachment.read" -> launchAsync {
                pluginManager.requireUiMediaPermission(pluginId)
                val url = optionalString(args, "url")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("url is required")
                val data = readPluginAttachment(appContext, url)
                buildJsonObject {
                    put("mime", data.mime)
                    put("size", data.size)
                    put("base64", data.base64)
                }.toString()
            }
            else -> error("unknown method: $method")
        }
    } catch (t: Throwable) {
        fail(t.message ?: t.javaClass.simpleName)
    }

    private fun launchAsync(work: suspend () -> String): String {
        val evaluate = evaluateJs ?: error("async bridge unavailable")
        if (closed.get()) error("plugin UI bridge closed")
        val id = "u" + asyncSeq.incrementAndGet()
        scope.launch {
            val result = runCatching { work() }
            if (closed.get()) return@launch
            result.fold(
                onSuccess = { payload -> deliver(evaluate, id, true, payload) },
                onFailure = { err -> deliver(evaluate, id, false, err.message ?: "request failed") },
            )
        }
        return buildJsonObject {
            put("ok", true)
            put("async", true)
            put("id", id)
        }.toString()
    }

    private fun deliver(
        evaluate: (String) -> Unit,
        id: String,
        ok: Boolean,
        payload: String,
    ) {
        val script = "window.__rikkaUiResolve(${JsonPrimitive(id)}, $ok, ${JsonPrimitive(payload)});"
        Handler(Looper.getMainLooper()).post {
            if (closed.get()) return@post
            runCatching { evaluate(script) }.onFailure {
                Log.w(TAG, "[$pluginId] evaluate async result failed: ${it.message}")
            }
        }
    }

    private fun fileInfoJson(meta: PluginSavedFileMeta): JsonObject = buildJsonObject {
        put("type", "document")
        put("id", meta.id)
        put("url", meta.url)
        put("fileName", meta.fileName)
        put("mime", meta.mime)
        put("size", meta.size)
    }

    private fun buildContextJson(): JsonElement {
        val manifest = pluginManager.uiManifest(pluginId)
        val toolName = toolDataJson?.let { raw ->
            runCatching {
                (Json.parseToJsonElement(raw).jsonObject["toolName"] as? JsonPrimitive)?.contentOrNull
            }.getOrNull()
        }
        return buildJsonObject {
            put("pluginId", pluginId)
            put("name", manifest?.name?.ifBlank { manifest.id } ?: pluginId)
            put("version", manifest?.version.orEmpty())
            put("pageId", pageId.orEmpty())
            put("toolName", toolName.orEmpty())
            put("isToolCard", toolDataJson != null)
            put("theme", buildJsonObject {
                put("dark", theme.dark)
                put("surface", theme.surface)
                put("surfaceContainer", theme.surfaceContainer)
                put("surfaceContainerHigh", theme.surfaceContainerHigh)
                put("onSurface", theme.onSurface)
                put("onSurfaceVariant", theme.onSurfaceVariant)
                put("primary", theme.primary)
                put("primaryContainer", theme.primaryContainer)
                put("onPrimaryContainer", theme.onPrimaryContainer)
                put("outline", theme.outline)
                put("error", theme.error)
            })
        }
    }

    private fun stringArg(args: JsonObject, key: String): String =
        (args[key] as? JsonPrimitive)?.contentOrNull ?: error("missing $key")

    private fun optionalString(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.contentOrNull

    private fun ok(value: JsonElement = JsonNull): String = buildJsonObject {
        put("ok", true)
        put("value", value)
    }.toString()

    private fun fail(message: String): String = buildJsonObject {
        put("ok", false)
        put("error", message)
    }.toString()
}
