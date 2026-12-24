package me.rerere.rikkahub.plugin

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * 插件设置（plugin-data/<id>/settings.json + manifest 默认值）。
 * JS 与 Kotlin/dex 运行时共用；调用方负责检查 manifest 的 settings 权限。
 */
internal class PluginSettingsService(
    private val manifest: PluginManifest,
    private val dataDir: File,
    private val json: Json,
    private val tag: String,
) {
    private val lock = Any()
    private var values: JsonObject = JsonObject(emptyMap())

    fun load() {
        val file = File(dataDir, "settings.json")
        val saved = if (file.isFile) {
            runCatching { json.parseToJsonElement(file.readText()).jsonObject }
                .onFailure { Log.w(tag, "plugin ${manifest.id} settings load failed: ${it.message}") }
                .getOrNull()
        } else null
        val merged = LinkedHashMap<String, JsonElement>()
        for (field in manifest.settings) {
            val savedValue = saved?.get(field.key)?.let { field.normalizeValue(it) }
            merged[field.key] = savedValue ?: field.defaultValue()
        }
        synchronized(lock) { values = JsonObject(merged) }
    }

    fun update(values: JsonObject) {
        val merged = LinkedHashMap<String, JsonElement>()
        for (field in manifest.settings) {
            val value = values[field.key]?.let { field.normalizeValue(it) }
            merged[field.key] = value ?: field.defaultValue()
        }
        synchronized(lock) { this.values = JsonObject(merged) }
    }

    fun get(key: String): JsonElement? = synchronized(lock) { values[key] }

    fun all(): JsonObject = synchronized(lock) { values }
}
