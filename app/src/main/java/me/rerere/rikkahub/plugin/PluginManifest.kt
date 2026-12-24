package me.rerere.rikkahub.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

@Serializable
data class PluginSettingOption(
    val value: String,
    val label: String = "",
)

@Serializable
data class PluginSettingField(
    val key: String,
    val label: String = "",
    val type: String = "string",
    val description: String = "",
    val default: String? = null,
    val options: List<PluginSettingOption> = emptyList(),
)

@Serializable
data class PluginUiPage(
    val id: String,
    val title: String = "",
    val entry: String,
)

@Serializable
data class PluginToolCard(
    val tool: String,
    val entry: String,
)

@Serializable
data class PluginUiSpec(
    val pages: List<PluginUiPage> = emptyList(),
    val toolCards: List<PluginToolCard> = emptyList(),
    /** 设置页入口：引用 pages 里的 page id。 */
    val settingsEntries: List<String> = emptyList(),
    /** 输入框工具行快捷按钮：引用 pages 里的 page id。 */
    val inputActions: List<String> = emptyList(),
)

@Serializable
data class PluginManifest(
    val id: String,
    val name: String = "",
    val version: String = "",
    val apiVersion: Int = 1,
    val description: String = "",
    val main: String = "index.js",
    val permissions: List<String> = emptyList(),
    val settings: List<PluginSettingField> = emptyList(),
    val ui: PluginUiSpec = PluginUiSpec(),
    // Kotlin/dex 插件：entry 非空时按 dex 加载，不再要求 main 脚本
    val entry: String = "",
    val dex: String = "",
)

internal object PluginValidation {
    private val ID_RE = Regex("^[a-z0-9_-]{1,32}$")
    private val TOOL_RE = Regex("^[a-zA-Z0-9_-]{1,48}$")
    private val SETTING_KEY_RE = Regex("^[a-zA-Z0-9_-]{1,48}$")
    private val CLASS_RE = Regex("^[a-zA-Z_$][a-zA-Z0-9_$.]*$")
    private val UI_PAGE_ID_RE = Regex("^[a-zA-Z0-9_-]{1,32}$")
    private val UI_ENTRY_RE = Regex("^ui/[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*$")
    val SETTING_TYPES = setOf("string", "boolean", "number", "select", "model")
    val DEX_CANDIDATES = listOf("plugin.dex", "plugin.jar", "plugin.apk")

    fun validId(id: String): Boolean = ID_RE.matches(id)
    fun validToolName(name: String): Boolean = TOOL_RE.matches(name)
    fun validSettingKey(key: String): Boolean = SETTING_KEY_RE.matches(key)
    fun validClassName(name: String): Boolean = CLASS_RE.matches(name)

    fun validateSettings(fields: List<PluginSettingField>): String? {
        val seen = mutableSetOf<String>()
        for (field in fields) {
            if (!validSettingKey(field.key)) return "settings 字段 key 非法: ${field.key}"
            if (!seen.add(field.key)) return "settings 字段重复: ${field.key}"
            if (field.type !in SETTING_TYPES) return "settings 字段类型不支持: ${field.type}"
            if (field.type == "select" && field.options.isEmpty()) return "settings select 缺少 options: ${field.key}"
        }
        return null
    }

    private fun validateUiEntry(entry: String): String? {
        val value = entry.trim()
        if (value.isEmpty()) return "ui entry 为空"
        if (!value.startsWith("ui/") || !UI_ENTRY_RE.matches(value)) return "ui entry 非法（必须是 ui/ 下的相对路径）: $entry"
        if (!value.endsWith(".html", ignoreCase = true)) return "ui entry 必须是 .html: $entry"
        return null
    }

    fun validateUi(ui: PluginUiSpec): String? {
        val pageIds = mutableSetOf<String>()
        for (page in ui.pages) {
            if (!UI_PAGE_ID_RE.matches(page.id)) return "ui page id 非法: ${page.id}"
            if (!pageIds.add(page.id)) return "ui page id 重复: ${page.id}"
            validateUiEntry(page.entry)?.let { return it }
        }
        val cardTools = mutableSetOf<String>()
        for (card in ui.toolCards) {
            if (!validToolName(card.tool)) return "ui toolCard tool 名非法: ${card.tool}"
            if (!cardTools.add(card.tool)) return "ui toolCard tool 重复: ${card.tool}"
            validateUiEntry(card.entry)?.let { return it }
        }
        validateUiRefs("settingsEntries", ui.settingsEntries, pageIds)?.let { return it }
        validateUiRefs("inputActions", ui.inputActions, pageIds)?.let { return it }
        return null
    }

    private fun validateUiRefs(label: String, refs: List<String>, pageIds: Set<String>): String? {
        val seen = mutableSetOf<String>()
        for (ref in refs) {
            if (!UI_PAGE_ID_RE.matches(ref)) return "ui.$label page id 非法: $ref"
            if (!seen.add(ref)) return "ui.$label 重复: $ref"
            if (ref !in pageIds) return "ui.$label 引用了不存在的 page: $ref"
        }
        return null
    }
}

internal fun PluginSettingField.defaultValue(): JsonElement = when (type) {
    "boolean" -> JsonPrimitive(default?.toBooleanStrictOrNull() ?: false)
    "number" -> JsonPrimitive(default?.toDoubleOrNull() ?: 0.0)
    "select" -> JsonPrimitive(default ?: options.firstOrNull()?.value ?: "")
    else -> JsonPrimitive(default ?: "")
}

internal fun PluginSettingField.normalizeValue(value: JsonElement?): JsonElement? {
    if (value == null) return null
    return when (type) {
        "boolean" -> JsonPrimitive(value.toString().toBooleanStrictOrNull() ?: return null)
        "number" -> JsonPrimitive(value.toString().toDoubleOrNull() ?: return null)
        "select" -> {
            val text = (value as? JsonPrimitive)?.content ?: return null
            if (options.isNotEmpty() && options.none { it.value == text }) return null
            JsonPrimitive(text)
        }
        else -> JsonPrimitive((value as? JsonPrimitive)?.content ?: return null)
    }
}
