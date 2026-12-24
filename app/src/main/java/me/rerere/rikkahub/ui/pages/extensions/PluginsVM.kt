package me.rerere.rikkahub.ui.pages.extensions

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.plugin.PluginInfo
import me.rerere.rikkahub.plugin.PluginManager

data class PluginSettingsDialogState(
    val plugin: PluginInfo,
    val values: Map<String, JsonElement>,
)

class PluginsVM(
    private val pluginManager: PluginManager,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    val plugins = pluginManager.plugins
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _settingsState = MutableStateFlow<PluginSettingsDialogState?>(null)
    val settingsState = _settingsState.asStateFlow()
    private var settingsLoading = false

    fun openSettings(plugin: PluginInfo) {
        if (settingsLoading) return
        settingsLoading = true
        viewModelScope.launch {
            val values = runCatching {
                withContext(Dispatchers.IO) { pluginManager.readSettings(plugin) }
            }.getOrDefault(emptyMap())
            settingsLoading = false
            _settingsState.value = PluginSettingsDialogState(plugin, values)
        }
    }

    fun closeSettings() {
        _settingsState.value = null
    }

    fun saveSettings(
        plugin: PluginInfo,
        values: Map<String, JsonElement>,
        onResult: (Boolean, String) -> Unit,
    ) = launchOp(onResult) {
        val error = pluginManager.saveSettings(plugin, values)
        if (error != null) error(error)
        "插件设置已保存"
    }

    private fun launchOp(
        onResult: (Boolean, String) -> Unit,
        block: suspend () -> String,
    ) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            _busy.value = false
            withContext(Dispatchers.Main) {
                result.fold(
                    onSuccess = { onResult(true, it) },
                    onFailure = { onResult(false, it.message ?: "操作失败") },
                )
            }
        }
    }

    fun reloadAll(onResult: (Boolean, String) -> Unit) = launchOp(onResult) {
        pluginManager.reloadAll()
        "插件已重载"
    }

    fun importZip(uri: Uri, context: Context, onResult: (Boolean, String) -> Unit) = launchOp(onResult) {
        "已导入: " + pluginManager.importZip(uri, context.contentResolver)
    }

    fun importFolder(uri: Uri, context: Context, onResult: (Boolean, String) -> Unit) = launchOp(onResult) {
        "已导入: " + pluginManager.importFolder(uri, context.contentResolver)
    }

    fun importFromGitHub(url: String, onResult: (Boolean, String) -> Unit) = launchOp(onResult) {
        val token = settingsStore.settingsFlow.value.githubToken
        "已导入: " + pluginManager.importFromGitHub(url, token)
    }

    fun deletePlugin(plugin: PluginInfo, onResult: (Boolean, String) -> Unit) = launchOp(onResult) {
        val error = pluginManager.delete(plugin.dirName)
        if (error != null) error(error)
        val current = settingsStore.settingsFlow.value
        val updated = current.copy(
            assistants = current.assistants.map { a ->
                if (plugin.id in a.enabledPlugins) a.copy(enabledPlugins = a.enabledPlugins - plugin.id)
                else a
            }
        )
        if (updated != current) settingsStore.update(updated)
        "已卸载: ${plugin.name}"
    }
}
