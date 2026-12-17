package me.rerere.rikkahub.plugin

import kotlinx.serialization.Serializable

@Serializable
data class PluginManifest(
    val id: String,
    val name: String = "",
    val version: String = "",
    val apiVersion: Int = 1,
    val description: String = "",
    val main: String = "index.js",
    val permissions: List<String> = emptyList(),
)

internal object PluginValidation {
    private val ID_RE = Regex("^[a-z0-9_-]{1,32}$")
    private val TOOL_RE = Regex("^[a-zA-Z0-9_-]{1,48}$")

    fun validId(id: String): Boolean = ID_RE.matches(id)
    fun validToolName(name: String): Boolean = TOOL_RE.matches(name)
}
