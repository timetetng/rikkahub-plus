package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant

/**
 * 把已落库助手的 `totalStepsLimit = 256` 改成 96，与新的默认值对齐。
 *
 * 只改恰好等于 256 的值；用户手动调过的其他数值原样保留。
 * JSON 解析失败时返回原串，不做任何修改。
 */
class PreferenceStoreV4Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val version = currentData[SettingsStore.VERSION]
        return version == null || version < 4
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        prefs[SettingsStore.ASSISTANTS] = migrateAssistantStepsLimit(
            prefs[SettingsStore.ASSISTANTS] ?: "[]",
        )
        prefs[SettingsStore.VERSION] = 4
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

internal fun migrateAssistantStepsLimit(assistantsJson: String): String {
    return runCatching {
        val root = JsonInstant.parseToJsonElement(assistantsJson) as? JsonArray
            ?: return@runCatching assistantsJson
        val migrated = JsonArray(
            root.map { element ->
                val obj = element as? JsonObject ?: return@map element
                val limit = (obj["totalStepsLimit"] as? JsonPrimitive)?.intOrNull
                if (limit != 256) return@map element
                JsonObject(obj + ("totalStepsLimit" to JsonPrimitive(96)))
            }
        )
        JsonInstant.encodeToString(migrated)
    }.getOrElse { assistantsJson }
}
