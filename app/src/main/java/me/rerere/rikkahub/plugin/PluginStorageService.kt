package me.rerere.rikkahub.plugin

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonNull
import java.io.File

private const val MAX_STORAGE_VALUE_BYTES = 256 * 1024
private const val MAX_STORAGE_TOTAL_BYTES = 1024 * 1024

/**
 * 插件 KV 存储（filesDir/plugin-data/<id>/kv.json）。
 * JS 与 Kotlin/dex 运行时共用；调用方负责检查 manifest 的 storage 权限。
 */
internal class PluginStorageService(
    private val pluginId: String,
    private val dataDir: File,
    private val json: Json,
    private val tag: String,
) {
    private val lock = Any()
    private var loaded = false
    private val values = mutableMapOf<String, JsonElement>()

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val file = File(dataDir, "kv.json")
        if (!file.isFile) return
        runCatching {
            val obj = json.parseToJsonElement(file.readText()).jsonObject
            values.clear()
            obj.forEach { (key, value) -> values[key] = value }
        }.onFailure {
            Log.w(tag, "plugin $pluginId storage load failed: ${it.message}")
        }
    }

    private fun persistLocked() {
        val dir = dataDir
        if (!dir.exists() && !dir.mkdirs()) error("cannot create plugin data dir")
        val file = File(dir, "kv.json")
        val tmp = File(dir, ".kv.tmp")
        tmp.writeText(JsonObject(values.toMap()).toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun validateKey(key: String) {
        if (key.isBlank() || key.length > 256) throw IllegalArgumentException("invalid storage key")
    }

    fun get(key: String): JsonElement? {
        validateKey(key)
        return synchronized(lock) {
            loadLocked()
            values[key]
        }
    }

    fun set(key: String, value: JsonElement) {
        validateKey(key)
        val valueBytes = value.toString().toByteArray(Charsets.UTF_8).size
        if (valueBytes > MAX_STORAGE_VALUE_BYTES) throw IllegalArgumentException("storage value exceeds 256KB")
        synchronized(lock) {
            loadLocked()
            val old = values[key]
            values[key] = value
            val total = JsonObject(values.toMap()).toString().toByteArray(Charsets.UTF_8).size
            if (total > MAX_STORAGE_TOTAL_BYTES) {
                if (old == null) values.remove(key) else values[key] = old
                throw IllegalArgumentException("storage limit exceeded (1MB)")
            }
            try {
                persistLocked()
            } catch (t: Throwable) {
                if (old == null) values.remove(key) else values[key] = old
                throw IllegalStateException("storage write failed: ${t.message}")
            }
        }
    }

    fun remove(key: String) {
        validateKey(key)
        synchronized(lock) {
            loadLocked()
            val old = values.remove(key) ?: return
            try {
                persistLocked()
            } catch (t: Throwable) {
                values[key] = old
                throw IllegalStateException("storage write failed: ${t.message}")
            }
        }
    }
}
