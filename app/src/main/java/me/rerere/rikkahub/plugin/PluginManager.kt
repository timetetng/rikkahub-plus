package me.rerere.rikkahub.plugin

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.plugin.api.PluginFileRead
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlin.uuid.Uuid

private const val TAG = "PluginManager"
private const val MAX_IMPORT_FILE_BYTES = 8 * 1024 * 1024
private const val MAX_IMPORT_FILES = 500
private val BUNDLED_PLUGINS = listOf("runtime_lab")

data class PluginInfo(
    val dirName: String,
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val loaded: Boolean,
    val error: String?,
    val toolCount: Int,
    val promptCount: Int,
    val settings: List<PluginSettingField> = emptyList(),
    val ui: PluginUiSpec = PluginUiSpec(),
)

private data class PromptSortItem(
    val pluginId: String,
    val priority: Int,
    val order: Int,
    val content: String,
)

/**
 * 插件层管理：扫描 files/plugins/<dir>/plugin.json + main 脚本，逐插件加载。
 * 插件按助手启用（Assistant.enabledPlugins），tools/promptSections/transformers/events 只返回启用插件贡献的内容。
 */
class PluginManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val hostBridge: PluginHostBridge,
    private val sessionServiceProvider: () -> PluginSessionService,
    private val aiServiceProvider: () -> PluginAiService,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimes = ConcurrentHashMap<String, PluginRuntime>()
    private val mutex = Mutex()
    private val _plugins = MutableStateFlow<List<PluginInfo>>(emptyList())
    val plugins: StateFlow<List<PluginInfo>> = _plugins.asStateFlow()

    // 至少被一个助手启用的插件集合；定时器只在插件至少被一个助手启用时触发。
    private val _enabledAnywhere = MutableStateFlow<Set<String>>(emptySet())

    init {
        scope.launch {
            runCatching {
                settingsStore.settingsFlow
                    .map { settings -> settings.assistants.flatMap { it.enabledPlugins }.toSet() }
                    .distinctUntilChanged()
                    .collect { _enabledAnywhere.value = it }
            }.onFailure {
                Log.w(TAG, "plugin enabled state collect failed: ${it.message}")
            }
        }
    }

    private val pluginsDir: File get() = File(context.filesDir, "plugins")

    /**
     * 首次启动时把 APK 内置示例插件释放到 plugins 目录。只做一次，不自动启用；
     * 已存在的同名目录不覆盖，用户删除后也不会自动补回。
     */
    private fun ensureBundledPlugins() {
        val marker = File(context.filesDir, ".bundled-plugins-v1")
        if (marker.exists()) return
        val root = pluginsDir
        if (!root.exists()) root.mkdirs()
        for (name in BUNDLED_PLUGINS) {
            val target = File(root, name)
            if (target.exists()) continue
            val staging = File(root, ".tmp-bundled-$name")
            staging.deleteRecursively()
            copyAssetDir("plugins/$name", staging)
            if (staging.exists() && !staging.renameTo(target)) {
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }
        }
        runCatching { marker.writeText("ok") }
        Log.i(TAG, "bundled plugins seeded: $BUNDLED_PLUGINS")
    }

    private fun copyAssetDir(assetPath: String, target: File) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            target.mkdirs()
            for (child in children) {
                copyAssetDir("$assetPath/$child", File(target, child))
            }
        }
    }

    fun initAsync() {
        scope.launch {
            runCatching { ensureBundledPlugins() }
                .onFailure { Log.w(TAG, "bundled plugins seed failed: ${it.message}") }
            runCatching { reloadAll() }
                .onFailure { Log.w(TAG, "plugins load failed: ${it.message}") }
            runCatching {
                val settings = settingsStore.settingsFlowRaw.first()
                _enabledAnywhere.value = settings.assistants.flatMap { it.enabledPlugins }.toSet()
            }.onFailure {
                Log.w(TAG, "plugin enabled state seed failed: ${it.message}")
            }
            emitGlobalEvent("app.start")
        }
    }

    suspend fun reloadAll() = mutex.withLock {
        scanLocked()
    }

    private suspend fun scanLocked() {
        val old = runtimes.values.toList()
        runtimes.clear()
        old.forEach { rt -> runCatching { rt.close() } }
        val dirs = pluginsDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            .orEmpty()
        val seenIds = mutableSetOf<String>()
        val infos = mutableListOf<PluginInfo>()
        for (pdir in dirs) {
            infos += loadDirLocked(pdir, seenIds)
        }
        _plugins.value = infos
        Log.i(TAG, "plugins loaded: ${infos.map { "${it.id}:${it.error ?: "ok"}" }}")
    }

    private suspend fun loadDirLocked(pdir: File, seenIds: MutableSet<String>): PluginInfo {
        val manifestFile = File(pdir, "plugin.json")
        if (!manifestFile.isFile) {
            return errorInfo(pdir.name, pdir.name, "缺少 plugin.json")
        }
        val manifest = runCatching {
            json.decodeFromString(PluginManifest.serializer(), manifestFile.readText())
        }.getOrElse {
            return errorInfo(pdir.name, pdir.name, "plugin.json 无效: ${it.message}")
        }
        val displayName = manifest.name.ifBlank { manifest.id.ifBlank { pdir.name } }
        fun fail(error: String) = PluginInfo(
            dirName = pdir.name,
            id = manifest.id.ifBlank { pdir.name },
            name = displayName,
            version = manifest.version,
            description = manifest.description,
            loaded = false,
            error = error,
            toolCount = 0,
            promptCount = 0,
            settings = manifest.settings,
            ui = manifest.ui,
        )
        if (!PluginValidation.validId(manifest.id)) return fail("插件 id 非法: ${manifest.id}")
        if (manifest.apiVersion != 1) return fail("不支持的 apiVersion: ${manifest.apiVersion}")
        PluginValidation.validateSettings(manifest.settings)?.let { return fail(it) }
        PluginValidation.validateUi(manifest.ui)?.let { return fail(it) }
        validateUiFiles(pdir, manifest.ui)?.let { return fail(it) }
        if (!seenIds.add(manifest.id)) return fail("重复的插件 id: ${manifest.id}")
        val runtime: PluginRuntime = if (manifest.entry.isNotBlank()) {
            DexPluginRuntime(
                manifest = manifest,
                context = context,
                pluginDir = pdir,
                cacheDir = context.cacheDir,
                dataDir = File(context.filesDir, "plugin-data/${manifest.id}"),
                json = json,
                isActive = { manifest.id in _enabledAnywhere.value },
                hostBridge = hostBridge,
                sessionServiceProvider = sessionServiceProvider,
                aiServiceProvider = aiServiceProvider,
            )
        } else {
            JsPluginRuntime(
                manifest = manifest,
                context = context,
                pluginDir = pdir,
                dataDir = File(context.filesDir, "plugin-data/${manifest.id}"),
                json = json,
                isActive = { manifest.id in _enabledAnywhere.value },
                hostBridge = hostBridge,
                sessionServiceProvider = sessionServiceProvider,
                aiServiceProvider = aiServiceProvider,
            )
        }
        runtime.start()
        val err = runtime.lastError
        val toolCount = runtime.toolCount
        val promptCount = runtime.promptCount
        if (err == null) {
            runtimes[manifest.id] = runtime
        } else {
            runCatching { runtime.close() }
        }
        return PluginInfo(
            dirName = pdir.name,
            id = manifest.id,
            name = displayName,
            version = manifest.version,
            description = manifest.description,
            loaded = err == null,
            error = err,
            toolCount = if (err == null) toolCount else 0,
            promptCount = if (err == null) promptCount else 0,
            settings = manifest.settings,
            ui = manifest.ui,
        )
    }

    private fun validateUiFiles(pluginDir: File, ui: PluginUiSpec): String? {
        val uiRoot = File(pluginDir, "ui").canonicalFile
        for (entry in ui.pages.map { it.entry } + ui.toolCards.map { it.entry }) {
            val file = File(pluginDir, entry.trim()).canonicalFile
            if (!file.path.startsWith(uiRoot.path + File.separator)) {
                return "ui entry 超出 ui 目录: $entry"
            }
            if (!file.isFile) return "ui entry 文件不存在: $entry"
        }
        return null
    }

    private fun errorInfo(dirName: String, id: String, error: String) = PluginInfo(
        dirName = dirName,
        id = id,
        name = id,
        version = "",
        description = "",
        loaded = false,
        error = error,
        toolCount = 0,
        promptCount = 0,
    )

    fun readSettings(plugin: PluginInfo): Map<String, JsonElement> {
        if (plugin.settings.isEmpty()) return emptyMap()
        val file = File(context.filesDir, "plugin-data/${plugin.id}/settings.json")
        val saved = if (file.isFile) {
            runCatching { json.parseToJsonElement(file.readText()).jsonObject }
                .onFailure { Log.w(TAG, "plugin ${plugin.id} settings read failed: ${it.message}") }
                .getOrNull()
        } else null
        return plugin.settings.associate { field ->
            field.key to (saved?.get(field.key)?.let { field.normalizeValue(it) } ?: field.defaultValue())
        }
    }

    fun saveSettings(plugin: PluginInfo, values: Map<String, JsonElement>): String? {
        if (plugin.settings.isEmpty()) return "该插件没有配置项"
        val normalized = LinkedHashMap<String, JsonElement>()
        for (field in plugin.settings) {
            val value = values[field.key]?.let { field.normalizeValue(it) }
                ?: return "配置值无效: ${field.key}"
            normalized[field.key] = value
        }
        val dir = File(context.filesDir, "plugin-data/${plugin.id}")
        if (!dir.exists() && !dir.mkdirs()) return "无法创建插件数据目录"
        val file = File(dir, "settings.json")
        val tmp = File(dir, ".settings.tmp")
        runCatching {
            tmp.writeText(JsonObject(normalized).toString())
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }.onFailure { err ->
            tmp.delete()
            return "保存失败: ${err.message}"
        }
        runtimes[plugin.id]?.updateSettings(JsonObject(normalized))
        return null
    }

    fun uiManifest(pluginId: String): PluginManifest? = runtimes[pluginId]?.manifest

    private fun uiRuntime(pluginId: String): PluginRuntime =
        runtimes[pluginId] ?: error("plugin not loaded: $pluginId")

    private fun requireUiPermission(runtime: PluginRuntime, permission: String) {
        if (permission !in runtime.manifest.permissions) error("permission denied: $permission")
    }

    fun readUiStorage(pluginId: String, key: String): JsonElement? {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "storage")
        return runtime.readStorageValue(key)
    }

    fun writeUiStorage(pluginId: String, key: String, value: JsonElement) {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "storage")
        runtime.writeStorageValue(key, value)
    }

    fun removeUiStorage(pluginId: String, key: String) {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "storage")
        runtime.removeStorageValue(key)
    }

    fun readUiSettings(pluginId: String): Map<String, JsonElement> {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "settings")
        val info = _plugins.value.firstOrNull { it.id == pluginId } ?: error("plugin info not found: $pluginId")
        return readSettings(info)
    }

    fun notifyUi(pluginId: String, title: String?, text: String): String? {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "notify")
        return hostBridge.notify(PluginNotifyRequest(pluginId, title, text, null))
    }

    /** UI 页面异步 fetch：复用 manifest 的 http:<origin> 权限、重定向校验与限额。 */
    internal suspend fun uiFetch(pluginId: String, args: JsonObject): String {
        val runtime = uiRuntime(pluginId)
        val spec = parsePluginHttpRequest(runtime.manifest, args)
        return executePluginHttp(runtime.manifest, spec).toString()
    }

    internal fun uiSaveFile(pluginId: String, name: String, mime: String?, text: String?, base64: String?): PluginSavedFileMeta {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "files")
        if (name.isBlank()) throw IllegalArgumentException("name is required")
        if ((text == null) == (base64 == null)) {
            throw IllegalArgumentException("text or base64 is required (mutually exclusive)")
        }
        return PluginFileService(context, pluginId).save(name, mime, text, base64)
    }

    internal fun uiListFiles(pluginId: String): List<PluginSavedFileMeta> {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "files")
        return PluginFileService(context, pluginId).list()
    }

    internal fun uiReadFile(pluginId: String, id: String): PluginFileRead {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "files")
        return PluginFileService(context, pluginId).read(id)
    }

    internal fun requireUiMediaPermission(pluginId: String) {
        val runtime = uiRuntime(pluginId)
        requireUiPermission(runtime, "media")
    }

    fun tools(
        enabledPluginIds: Set<String>,
        conversationId: Uuid? = null,
        assistantId: Uuid? = null,
    ): List<Tool> {
        if (enabledPluginIds.isEmpty()) return emptyList()
        val callContext = PluginCallContext(conversationId, assistantId)
        return runtimes.values
            .filter { it.manifest.id in enabledPluginIds && it.lastError == null }
            .flatMap { it.buildTools(callContext) }
    }

    fun promptSections(enabledPluginIds: Set<String>): List<String> {
        if (enabledPluginIds.isEmpty()) return emptyList()
        return runtimes.values
            .filter { it.manifest.id in enabledPluginIds && it.lastError == null }
            .flatMap { rt ->
                rt.promptSections().mapIndexed { index, entry ->
                    PromptSortItem(rt.manifest.id, entry.priority, index, entry.content)
                }
            }
            .sortedWith(compareByDescending<PromptSortItem> { it.priority }.thenBy { it.pluginId }.thenBy { it.order })
            .map { it.content }
    }

    fun inputTransformers(enabledPluginIds: Set<String>): List<InputMessageTransformer> {
        if (enabledPluginIds.isEmpty()) return emptyList()
        return runtimes.values
            .filter { it.manifest.id in enabledPluginIds && it.handlesInputTransformer }
            .sortedBy { it.manifest.id }
            .map { PluginInputTransformer(it) }
    }

    fun outputTransformers(enabledPluginIds: Set<String>): List<OutputMessageTransformer> {
        if (enabledPluginIds.isEmpty()) return emptyList()
        return runtimes.values
            .filter { it.manifest.id in enabledPluginIds && it.handlesOutputTransformer }
            .sortedBy { it.manifest.id }
            .map { PluginOutputTransformer(it) }
    }

    fun eventSink(enabledPluginIds: Set<String>): PluginEventSink = PluginEventSink { event, payload ->
        if (enabledPluginIds.isEmpty()) return@PluginEventSink
        val payloadJson = payload.toString()
        runtimes.values.forEach { runtime ->
            if (runtime.manifest.id in enabledPluginIds && runtime.lastError == null && runtime.handlesEvent(event)) {
                runtime.postEvent(event, payloadJson)
            }
        }
    }

    /**
     * app 级 / 会话级事件：发给任意助手中启用了该插件的 runtime（enabledPlugins 并集）。
     * payload 固定带 conversationId / assistantId，没有上下文时为 null。
     */
    fun emitGlobalEvent(
        event: String,
        conversationId: Uuid? = null,
        assistantId: Uuid? = null,
        extra: JsonObject = JsonObject(emptyMap()),
    ) {
        val enabled = _enabledAnywhere.value
        if (enabled.isEmpty()) return
        val payload = buildJsonObject {
            put("conversationId", conversationId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
            put("assistantId", assistantId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
            extra.forEach { (key, value) -> put(key, value) }
        }
        val payloadJson = payload.toString()
        runtimes.values.forEach { runtime ->
            if (runtime.manifest.id in enabled && runtime.lastError == null && runtime.handlesEvent(event)) {
                runtime.postEvent(event, payloadJson)
            }
        }
    }

    /**
     * 用户消息落库后、触发生成前询问启用插件是否接管这条消息（返回 true 则不触发模型回复）。
     * payload 字段与 user.message 事件一致：conversationId/assistantId/text/parts。
     */
    suspend fun interceptUserMessage(
        enabledPluginIds: Set<String>,
        conversationId: Uuid? = null,
        assistantId: Uuid? = null,
        extra: JsonObject = JsonObject(emptyMap()),
    ): Boolean {
        if (enabledPluginIds.isEmpty()) return false
        val candidates = runtimes.values
            .filter { it.manifest.id in enabledPluginIds && it.lastError == null && it.handlesUserMessageInterceptor }
            .sortedBy { it.manifest.id }
        if (candidates.isEmpty()) return false
        val payload = buildJsonObject {
            put("conversationId", conversationId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
            put("assistantId", assistantId?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
            extra.forEach { (key, value) -> put(key, value) }
        }
        val payloadJson = payload.toString()
        var handled = false
        candidates.forEach { runtime ->
            val result = runCatching { runtime.interceptUserMessage(payloadJson) }
                .onFailure { Log.w(TAG, "plugin ${runtime.manifest.id} intercept failed: ${it.message}") }
                .getOrDefault(false)
            if (result) handled = true
        }
        return handled
    }

    suspend fun delete(dirName: String): String? = mutex.withLock {
        val root = runCatching { pluginsDir.canonicalFile }.getOrNull() ?: return@withLock "无法访问插件目录"
        val dir = File(pluginsDir, dirName)
        val canonical = runCatching { dir.canonicalFile }.getOrNull() ?: return@withLock "无效的插件目录"
        if (dirName.isBlank() || !canonical.path.startsWith(root.path + File.separator)) {
            return@withLock "无效的插件目录"
        }
        val affected = runtimes.filterValues { it.dirName == dirName }
        for ((id, rt) in affected) {
            runtimes.remove(id)
            runCatching { rt.close() }
            File(context.filesDir, "plugin-data/$id").deleteRecursively()
        }
        _plugins.value.firstOrNull { it.dirName == dirName }?.let { info ->
            File(context.filesDir, "plugin-data/${info.id}").deleteRecursively()
        }
        if (dir.exists() && !dir.deleteRecursively()) return@withLock "删除失败"
        _plugins.value = _plugins.value.filterNot { it.dirName == dirName }
        null
    }

    suspend fun importZip(uri: Uri, resolver: ContentResolver): String {
        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: error("无法读取文件")
        val entries = extractZipEntries(bytes)
        return mutex.withLock { importEntriesLocked(entries) }
    }

    suspend fun importFolder(treeUri: Uri, resolver: ContentResolver): String {
        val entries = LinkedHashMap<String, ByteArray>()
        readDocumentTree(treeUri, resolver, entries, "")
        if (entries.isEmpty()) error("文件夹为空")
        return mutex.withLock { importEntriesLocked(entries) }
    }

    suspend fun importFromGitHub(repoUrl: String, token: String): String {
        val info = parseGitHubUrl(repoUrl)
            ?: error("无效的链接，支持格式：github.com/owner/repo 或 github.com/owner/repo/tree/branch/路径")
        val branch = info.branch ?: run {
            val meta = downloadText("https://api.github.com/repos/${info.owner}/${info.repo}", token)
                ?: error("无法获取仓库信息")
            JSONObject(meta).optString("default_branch").takeIf { it.isNotBlank() }
                ?: error("无法获取默认分支")
        }
        val entries = LinkedHashMap<String, ByteArray>()
        listGitHubFiles(info.owner, info.repo, branch, info.path, info.path, token, entries)
        if (entries.isEmpty()) error("仓库目录为空")
        return mutex.withLock { importEntriesLocked(entries) }
    }

    private suspend fun importEntriesLocked(entries: Map<String, ByteArray>): String {
        val sets = groupPluginSets(entries)
        if (sets.isEmpty()) error("未找到 plugin.json")
        val names = mutableListOf<String>()
        try {
            for ((_, files) in sets) {
                names += installPluginFilesLocked(files)
            }
        } finally {
            scanLocked()
        }
        return names.distinct().joinToString(", ")
    }

    private fun groupPluginSets(entries: Map<String, ByteArray>): List<Pair<String, Map<String, ByteArray>>> {
        val bases = entries.keys
            .filter { it.substringAfterLast('/') == "plugin.json" }
            .map { it.substringBeforeLast('/', "") }
            .distinct()
        val result = mutableListOf<Pair<String, Map<String, ByteArray>>>()
        for (base in bases) {
            val prefix = if (base.isEmpty()) "" else "$base/"
            val files = LinkedHashMap<String, ByteArray>()
            for ((path, bytes) in entries) {
                if (base.isNotEmpty() && !path.startsWith(prefix)) continue
                val owner = bases
                    .filter { other -> other.isEmpty() || path.startsWith("$other/") }
                    .maxByOrNull { it.length }
                if (owner != base) continue
                val rel = if (base.isEmpty()) path else path.removePrefix(prefix)
                if (rel.isNotEmpty()) files[rel] = bytes
            }
            if (files.isNotEmpty()) result += base to files
        }
        return result
    }

    private suspend fun installPluginFilesLocked(files: Map<String, ByteArray>): String {
        val manifestBytes = files["plugin.json"] ?: error("缺少 plugin.json")
        val manifestText = String(manifestBytes, Charsets.UTF_8)
        val manifest = runCatching {
            json.decodeFromString(PluginManifest.serializer(), manifestText)
        }.getOrElse {
            error("plugin.json 无效: ${it.message}")
        }
        if (!PluginValidation.validId(manifest.id)) error("插件 id 非法: ${manifest.id}")
        if (manifest.apiVersion != 1) error("不支持的 apiVersion: ${manifest.apiVersion}")
        PluginValidation.validateSettings(manifest.settings)?.let { error(it) }
        if (manifest.entry.isNotBlank()) {
            if (!PluginValidation.validClassName(manifest.entry)) error("非法 entry 类名: ${manifest.entry}")
            if (manifest.dex.isNotBlank()) {
                val dexRel = normalizeRelativePath(manifest.dex) ?: error("非法 dex 路径: ${manifest.dex}")
                if (dexRel !in files) error("缺少 dex 文件: ${manifest.dex}")
            } else if (files.keys.none { it in PluginValidation.DEX_CANDIDATES }) {
                error("缺少 dex 文件（plugin.dex / plugin.jar / plugin.apk）")
            }
        } else {
            val mainRel = normalizeRelativePath(manifest.main) ?: error("非法入口路径: ${manifest.main}")
            if (mainRel !in files) error("缺少入口脚本: ${manifest.main}")
        }

        val target = File(pluginsDir, manifest.id)
        val tmp = File(pluginsDir, ".tmp-${manifest.id}-${System.currentTimeMillis()}")
        try {
            if (!tmp.mkdirs() && !tmp.isDirectory) error("无法创建插件目录")
            val tmpRoot = tmp.canonicalFile
            for ((rel, bytes) in files) {
                val safe = normalizeRelativePath(rel) ?: error("非法路径: $rel")
                val out = File(tmp, safe)
                if (!out.canonicalFile.path.startsWith(tmpRoot.path + File.separator)) {
                    error("非法路径: $rel")
                }
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
            }
            // 同 id 的旧插件（目录名可能不同）一并清掉，避免重复 id 被跳过
            val oldDirs = _plugins.value.filter { it.id == manifest.id }.map { File(pluginsDir, it.dirName) } + target
            runtimes.remove(manifest.id)?.let { rt -> runCatching { rt.close() } }
            for (old in oldDirs) {
                if (old.exists()) old.deleteRecursively()
            }
            if (!tmp.renameTo(target)) {
                if (!tmp.copyRecursively(target, overwrite = true)) error("写入插件目录失败")
                tmp.deleteRecursively()
            }
            return manifest.name.ifBlank { manifest.id }
        } catch (t: Throwable) {
            runCatching { tmp.deleteRecursively() }
            throw t
        }
    }

    private fun normalizeRelativePath(path: String): String? {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    private fun extractZipEntries(zipBytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        val zipIn = ZipInputStream(ByteArrayInputStream(zipBytes))
        while (true) {
            val entry = zipIn.nextEntry ?: break
            try {
                if (!entry.isDirectory) {
                    val normalized = normalizeZipPath(entry.name) ?: continue
                    if (entries.size >= MAX_IMPORT_FILES) error("ZIP 文件数量过多")
                    val bytes = zipIn.readBytes()
                    if (bytes.size > MAX_IMPORT_FILE_BYTES) error("文件过大: $normalized")
                    entries[normalized] = bytes
                }
            } finally {
                zipIn.closeEntry()
            }
        }
        zipIn.close()
        return entries
    }

    private fun normalizeZipPath(path: String): String? {
        val parts = path.replace('\\', '/')
            .trimStart('/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != "__MACOSX" }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    private fun readDocumentTree(
        treeUri: Uri,
        resolver: ContentResolver,
        out: LinkedHashMap<String, ByteArray>,
        prefix: String,
    ) {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        fun walk(docId: String, dirPrefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2)
                    if (name == "__MACOSX") continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(id, "$dirPrefix$name/")
                    } else {
                        if (out.size >= MAX_IMPORT_FILES) error("文件数量过多")
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        val bytes = resolver.openInputStream(docUri)?.use { it.readBytes() } ?: continue
                        if (bytes.size > MAX_IMPORT_FILE_BYTES) error("文件过大: $name")
                        out["$dirPrefix$name"] = bytes
                    }
                }
            }
        }
        walk(rootDocId, prefix)
    }

    private data class GitHubRepoInfo(
        val owner: String,
        val repo: String,
        val branch: String?,
        val path: String,
    )

    private fun parseGitHubUrl(url: String): GitHubRepoInfo? {
        val trimmed = url.trim().let { if (it.startsWith("github.com/")) "https://$it" else it }.trimEnd('/')
        if (!trimmed.startsWith("https://github.com/") && !trimmed.startsWith("https://raw.githubusercontent.com/")) {
            return null
        }
        var normalized = trimmed
        if (normalized.startsWith("https://github.com/")) {
            normalized = normalized.replace("/blob/", "/tree/")
            val regex = Regex("""https://github\.com/([^/]+)/([^/]+?)(?:/tree/([^/]+)(/.*)?)?""")
            val match = regex.matchEntire(normalized) ?: return null
            val owner = match.groupValues[1]
            val repo = match.groupValues[2].removeSuffix(".git")
            val branch = match.groupValues[3].takeIf { it.isNotBlank() }
            val subPath = match.groupValues[4].trim('/')
            return GitHubRepoInfo(owner, repo, branch, subPath)
        }
        val regex = Regex("""https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)(/.*)?""")
        val match = regex.matchEntire(normalized) ?: return null
        val owner = match.groupValues[1]
        val repo = match.groupValues[2].removeSuffix(".git")
        val branch = match.groupValues[3].takeIf { it.isNotBlank() }
        val subPath = match.groupValues[4].trim('/')
        return GitHubRepoInfo(owner, repo, branch, subPath)
    }

    private fun listGitHubFiles(
        owner: String,
        repo: String,
        branch: String,
        dirPath: String,
        basePath: String,
        token: String,
        out: LinkedHashMap<String, ByteArray>,
    ) {
        val apiPath = dirPath.trim('/')
        val ref = URLEncoder.encode(branch, "UTF-8")
        val url = "https://api.github.com/repos/$owner/$repo/contents/$apiPath?ref=$ref"
        val text = downloadText(url, token) ?: error("读取仓库目录失败: $apiPath")
        val array = try {
            JSONArray(text)
        } catch (e: Exception) {
            error("读取仓库失败: ${e.message ?: "返回格式错误"}")
        }
        val basePrefix = basePath.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val type = item.optString("type")
            val path = item.optString("path")
            val relative = if (basePrefix.isEmpty()) path else path.removePrefix(basePrefix)
            when (type) {
                "file" -> {
                    if (out.size >= MAX_IMPORT_FILES) error("文件数量过多")
                    val downloadUrl = item.optString("download_url")
                    if (downloadUrl.isBlank()) error("缺少下载地址: $path")
                    out[relative] = downloadBytes(downloadUrl, token) ?: error("下载失败: $relative")
                }
                "dir" -> listGitHubFiles(owner, repo, branch, path, basePath, token, out)
            }
        }
    }

    private fun downloadText(url: String, token: String): String? {
        val bytes = downloadBytes(url, token) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun downloadBytes(url: String, token: String): ByteArray? {
        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("User-Agent", "Rikkahub/1.0")
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            if (token.isNotBlank()) {
                connection.setRequestProperty("Authorization", "token $token")
            }
            val code = connection.responseCode
            if (code == 200) {
                val bytes = connection.inputStream.use { it.readBytes() }
                connection.disconnect()
                return bytes
            }
            connection.disconnect()
            return null
        } catch (e: Exception) {
            return null
        }
    }
}
