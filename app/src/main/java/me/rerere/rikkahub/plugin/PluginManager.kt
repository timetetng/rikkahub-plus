package me.rerere.rikkahub.plugin

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "PluginManager"

/**
 * 插件层 v0：启动时扫描 filesDir/plugins/<dir>/plugin.json，逐个加载。
 * 所有成功加载的插件默认启用（UI 开关/热重载后续加）。
 */
class PluginManager(private val context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimes = ConcurrentHashMap<String, JsPluginRuntime>()

    private val pluginsDir: File get() = File(context.filesDir, "plugins")

    fun initAsync() {
        scope.launch {
            runCatching { loadAll() }
                .onFailure { Log.w(TAG, "plugins load failed: ${it.message}") }
        }
    }

    private suspend fun loadAll() {
        val dir = pluginsDir
        if (!dir.isDirectory) return
        val pluginDirs = dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return
        for (pdir in pluginDirs) {
            val manifestFile = File(pdir, "plugin.json")
            if (!manifestFile.isFile) continue
            val manifest = runCatching {
                json.decodeFromString(PluginManifest.serializer(), manifestFile.readText())
            }.getOrElse {
                Log.w(TAG, "invalid manifest in ${pdir.name}: ${it.message}")
                continue
            }
            if (!PluginValidation.validId(manifest.id)) {
                Log.w(TAG, "invalid plugin id: ${manifest.id}")
                continue
            }
            if (manifest.apiVersion != 1) {
                Log.w(TAG, "unsupported apiVersion ${manifest.apiVersion} for ${manifest.id}")
                continue
            }
            if (runtimes.containsKey(manifest.id)) {
                Log.w(TAG, "duplicate plugin id skipped: ${manifest.id}")
                continue
            }
            val runtime = JsPluginRuntime(manifest, pdir, json)
            runtime.start()
            if (runtime.lastError != null) {
                Log.w(TAG, "plugin ${manifest.id} load error: ${runtime.lastError}")
            }
            runtimes[manifest.id] = runtime
        }
        Log.i(TAG, "plugins loaded: ${reports()}")
    }

    fun tools(): List<Tool> = runtimes.values.flatMap { it.buildTools() }

    fun promptSections(): List<String> = runtimes.values.flatMap { it.promptSections() }

    fun reports(): List<String> = runtimes.values.map { "${it.manifest.id}: ${it.lastError ?: "ok"}" }

    suspend fun executeTool(pluginId: String, toolName: String, args: JsonElement): List<UIMessagePart> {
        val rt = runtimes[pluginId]
            ?: return listOf(UIMessagePart.Text("plugin $pluginId not loaded"))
        return rt.callTool(toolName, args.toString())
    }

    suspend fun close() {
        runtimes.values.forEach { it.close() }
        runtimes.clear()
    }
}
