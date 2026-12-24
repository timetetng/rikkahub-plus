package me.rerere.rikkahub.ui.components.plugin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.rikkahub.R
import org.koin.compose.koinInject
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.plugin.PluginInfo
import me.rerere.rikkahub.plugin.PluginManager
import me.rerere.rikkahub.plugin.PluginUiBridge
import me.rerere.rikkahub.plugin.PluginUiPage
import me.rerere.rikkahub.plugin.PluginUiTheme
import me.rerere.rikkahub.plugin.isPluginUiUrl
import me.rerere.rikkahub.plugin.openPluginExternalUrl
import me.rerere.rikkahub.plugin.pluginUiUrl
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewState
import me.rerere.rikkahub.ui.components.webview.WebContent
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.JsonInstant

data class PluginToolCardTarget(
    val pluginId: String,
    val toolName: String,
    val entry: String,
)

@Composable
fun rememberPluginUiTheme(): PluginUiTheme {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        PluginUiTheme(
            dark = scheme.surface.luminance() < 0.5f,
            surface = scheme.surface.toHex(),
            surfaceContainer = scheme.surfaceContainer.toHex(),
            surfaceContainerHigh = scheme.surfaceContainerHigh.toHex(),
            onSurface = scheme.onSurface.toHex(),
            onSurfaceVariant = scheme.onSurfaceVariant.toHex(),
            primary = scheme.primary.toHex(),
            primaryContainer = scheme.primaryContainer.toHex(),
            onPrimaryContainer = scheme.onPrimaryContainer.toHex(),
            outline = scheme.outlineVariant.toHex(),
            error = scheme.error.toHex(),
        )
    }
}

private fun Color.toHex(): String = String.format("#%06X", 0xFFFFFF and toArgb())

internal fun parsePluginToolName(toolName: String): Pair<String, String>? {
    if (!toolName.startsWith("plugin__")) return null
    val rest = toolName.removePrefix("plugin__")
    val index = rest.indexOf("__")
    if (index <= 0 || index + 2 >= rest.length) return null
    return rest.substring(0, index) to rest.substring(index + 2)
}

internal fun resolvePluginToolCardTarget(
    toolName: String,
    plugins: List<PluginInfo>,
): PluginToolCardTarget? {
    val (pluginId, tool) = parsePluginToolName(toolName) ?: return null
    val plugin = plugins.firstOrNull { it.id == pluginId && it.loaded && it.error == null } ?: return null
    val card = plugin.ui.toolCards.firstOrNull { it.tool == tool } ?: return null
    return PluginToolCardTarget(pluginId = pluginId, toolName = toolName, entry = card.entry)
}

@Composable
fun rememberPluginToolCardTarget(toolName: String): PluginToolCardTarget? {
    val manager = koinInject<PluginManager>()
    val plugins by manager.plugins.collectAsStateWithLifecycle()
    return remember(toolName, plugins) { resolvePluginToolCardTarget(toolName, plugins) }
}

internal fun buildPluginToolCardData(tool: UIMessagePart.Tool): String {
    val input = runCatching { Json.parseToJsonElement(tool.input.ifBlank { "{}" }) }
        .getOrElse { JsonPrimitive(tool.input) }
    val output = runCatching {
        Json.parseToJsonElement(
            JsonInstant.encodeToString(ListSerializer(UIMessagePart.serializer()), tool.output)
        )
    }.getOrElse { kotlinx.serialization.json.JsonArray(emptyList()) }
    return buildJsonObject {
        put("toolName", tool.toolName)
        put("toolCallId", tool.toolCallId)
        put("input", input)
        put("output", output)
    }.toString()
}

@Composable
fun PluginToolCard(
    tool: UIMessagePart.Tool,
    target: PluginToolCardTarget,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val manager = koinInject<PluginManager>()
    val theme = rememberPluginUiTheme()
    var heightDp by remember(target.pluginId, target.entry, tool.toolCallId) { mutableIntStateOf(160) }
    val toolDataJson = remember(tool.toolName, tool.toolCallId, tool.input, tool.output) {
        buildPluginToolCardData(tool)
    }
    val stateHolder = remember(target.pluginId, target.entry, tool.toolCallId) {
        arrayOfNulls<WebViewState>(1)
    }
    val bridge = remember(target.pluginId, target.entry, tool.toolCallId, toolDataJson, theme, manager) {
        PluginUiBridge(
            context = context.applicationContext,
            pluginManager = manager,
            pluginId = target.pluginId,
            toolDataJson = toolDataJson,
            theme = theme,
            onResize = { heightDp = it },
            evaluateJs = { script -> stateHolder[0]?.evaluateJavascript(script) },
        )
    }
    val state = remember(target.pluginId, target.entry, tool.toolCallId, bridge) {
        WebViewState(
            initialContent = WebContent.Url(pluginUiUrl(target.pluginId, target.entry)),
            interfaces = mapOf(PluginUiBridge.INTERFACE_NAME to bridge),
            settings = {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
            },
        ).apply {
            blockExternalRequests = true
            onNavigate = { url ->
                if (isPluginUiUrl(url)) false else {
                    openPluginExternalUrl(context.applicationContext, url)
                    true
                }
            }
        }.also { stateHolder[0] = it }
    }
    DisposableEffect(bridge) {
        onDispose { bridge.close() }
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 1.dp,
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(heightDp.dp)) {
            WebView(
                state = state,
                modifier = Modifier.fillMaxSize(),
                onCreated = { it.setBackgroundColor(android.graphics.Color.TRANSPARENT) },
            )
            if (state.isLoading) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginPageLinks(
    plugins: List<PluginInfo>,
    enabledPlugins: Set<String>? = null,
    modifier: Modifier = Modifier,
) {
    val pages = remember(plugins, enabledPlugins) {
        plugins
            .filter { it.loaded && it.error == null && (enabledPlugins == null || it.id in enabledPlugins) }
            .flatMap { plugin -> plugin.ui.pages.map { page -> plugin to page } }
    }
    if (pages.isEmpty()) return
    val navController = LocalNavController.current
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        pages.forEach { (plugin, page) ->
            AssistChip(
                onClick = { navController.navigate(Screen.PluginUi(plugin.id, page.id)) },
                label = { Text(page.title.ifBlank { plugin.name }) },
            )
        }
    }
}

@Composable
private fun rememberPluginUiSlotEntries(
    enabledPlugins: Set<String>,
    settingsSlot: Boolean,
): List<Pair<PluginInfo, PluginUiPage>> {
    val manager = koinInject<PluginManager>()
    val plugins by manager.plugins.collectAsStateWithLifecycle()
    return remember(plugins, enabledPlugins, settingsSlot) {
        plugins
            .filter { it.loaded && it.error == null && it.id in enabledPlugins }
            .flatMap { plugin ->
                val ids = if (settingsSlot) plugin.ui.settingsEntries else plugin.ui.inputActions
                plugin.ui.pages.filter { it.id in ids }.map { page -> plugin to page }
            }
    }
}

/** 设置页入口 slot：仅显示当前助手已启用插件的 ui.settingsEntries 页面。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginSettingsEntries(
    enabledPlugins: Set<String>,
    modifier: Modifier = Modifier,
) {
    val entries = rememberPluginUiSlotEntries(enabledPlugins, settingsSlot = true)
    if (entries.isEmpty()) return
    val navController = LocalNavController.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.plugins_page_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                entries.forEach { (plugin, page) ->
                    AssistChip(
                        onClick = { navController.navigate(Screen.PluginUi(plugin.id, page.id)) },
                        label = { Text(page.title.ifBlank { plugin.name }) },
                    )
                }
            }
        }
    }
}

/** 输入框工具行快捷按钮 slot：当前助手已启用插件的 ui.inputActions 页面。 */
@Composable
fun PluginInputActions(
    enabledPlugins: Set<String>,
    modifier: Modifier = Modifier,
) {
    val entries = rememberPluginUiSlotEntries(enabledPlugins, settingsSlot = false)
    val navController = LocalNavController.current
    entries.forEach { (plugin, page) ->
        Surface(
            onClick = { navController.navigate(Screen.PluginUi(plugin.id, page.id)) },
            modifier = modifier,
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Puzzle,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = page.title.ifBlank { plugin.name },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}
