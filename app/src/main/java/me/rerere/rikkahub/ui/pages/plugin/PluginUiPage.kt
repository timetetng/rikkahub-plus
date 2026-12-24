package me.rerere.rikkahub.ui.pages.plugin

import android.graphics.Color as AndroidColor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.plugin.PluginManager
import me.rerere.rikkahub.plugin.PluginUiBridge
import me.rerere.rikkahub.plugin.isPluginUiUrl
import me.rerere.rikkahub.plugin.openPluginExternalUrl
import me.rerere.rikkahub.plugin.pluginUiUrl
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.plugin.rememberPluginUiTheme
import me.rerere.rikkahub.ui.components.webview.WebContent
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewState
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginUiPage(pluginId: String, pageId: String = "") {
    val manager = koinInject<PluginManager>()
    val plugins by manager.plugins.collectAsStateWithLifecycle()
    val plugin = plugins.firstOrNull { it.id == pluginId && it.loaded && it.error == null }
    val page = plugin?.ui?.pages?.let { pages ->
        if (pageId.isBlank()) pages.firstOrNull() else pages.firstOrNull { it.id == pageId } ?: pages.firstOrNull()
    }

    if (plugin == null || page == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("插件页面") },
                    navigationIcon = { BackButton() },
                )
            },
        ) { padding ->
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "插件或页面不存在（可能已卸载或重载）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    val context = LocalContext.current
    val theme = rememberPluginUiTheme()
    val stateHolder = remember(plugin.id, page.id, page.entry) {
        arrayOfNulls<WebViewState>(1)
    }
    val bridge = remember(plugin.id, page.id, page.entry, theme, manager) {
        PluginUiBridge(
            context = context.applicationContext,
            pluginManager = manager,
            pluginId = plugin.id,
            pageId = page.id,
            theme = theme,
            evaluateJs = { script -> stateHolder[0]?.evaluateJavascript(script) },
        )
    }
    val state = remember(plugin.id, page.id, page.entry, bridge) {
        WebViewState(
            initialContent = WebContent.Url(pluginUiUrl(plugin.id, page.entry)),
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
    BackHandler(enabled = state.canGoBack) { state.goBack() }
    val title = state.pageTitle
        ?.takeIf { it.isNotBlank() && !it.contains("plugin.rikkahub.local") }
        ?: page.title.ifBlank { plugin.name }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = { state.reload() }) {
                        Icon(HugeIcons.Refresh01, contentDescription = "刷新")
                    }
                },
            )
        },
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        WebView(
            state = state,
            modifier = Modifier.fillMaxSize().padding(padding),
            onCreated = { it.setBackgroundColor(AndroidColor.TRANSPARENT) },
        )
    }
}
