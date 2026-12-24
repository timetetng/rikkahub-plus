package me.rerere.rikkahub.ui.pages.extensions

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Github
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.plugin.PluginInfo
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.plugin.PluginPageLinks
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun PluginsPage() {
    val vm = koinViewModel<PluginsVM>()
    val plugins by vm.plugins.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val settingsState by vm.settingsState.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    var showImportSheet by rememberSaveable { mutableStateOf(false) }
    var showGitHubDialog by rememberSaveable { mutableStateOf(false) }
    var githubUrl by rememberSaveable { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<PluginInfo?>(null) }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importZip(it, context) { _, msg -> toaster.show(msg) } }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            try {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: Exception) {
                // 部分文件系统不支持持久化权限，忽略
            }
            vm.importFolder(it, context) { _, msg -> toaster.show(msg) }
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.plugins_page_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
                actions = {
                    IconButton(
                        onClick = { vm.reloadAll { _, msg -> toaster.show(msg) } },
                        enabled = !busy,
                    ) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.plugins_page_reload_all))
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showImportSheet = true },
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            ) {
                Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.plugins_page_import))
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (plugins.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            HugeIcons.Puzzle,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.plugins_page_empty_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.plugins_page_empty_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(plugins, key = { it.dirName }) { plugin ->
                PluginCard(
                    plugin = plugin,
                    busy = busy,
                    onReload = { vm.reloadAll { _, msg -> toaster.show(msg) } },
                    onDelete = { deleteTarget = plugin },
                    onSettings = { vm.openSettings(plugin) },
                )
            }
        }
    }

    if (showImportSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showImportSheet = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.plugins_page_import_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 16.dp),
                )
                ImportOption(
                    icon = HugeIcons.FileImport,
                    title = stringResource(R.string.plugins_page_import_zip),
                    description = stringResource(R.string.plugins_page_import_zip_desc),
                ) {
                    showImportSheet = false
                    zipPicker.launch(arrayOf("*/*"))
                }
                ImportOption(
                    icon = HugeIcons.Folder01,
                    title = stringResource(R.string.plugins_page_import_folder),
                    description = stringResource(R.string.plugins_page_import_folder_desc),
                ) {
                    showImportSheet = false
                    folderPicker.launch(null)
                }
                ImportOption(
                    icon = HugeIcons.Github,
                    title = stringResource(R.string.plugins_page_import_github),
                    description = stringResource(R.string.plugins_page_import_github_desc),
                ) {
                    showImportSheet = false
                    showGitHubDialog = true
                }
            }
        }
    }

    if (showGitHubDialog) {
        AlertDialog(
            onDismissRequest = { showGitHubDialog = false },
            title = { Text(stringResource(R.string.plugins_page_import_github)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.plugins_page_import_github_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.size(12.dp))
                    OutlinedTextField(
                        value = githubUrl,
                        onValueChange = { githubUrl = it },
                        placeholder = { Text(stringResource(R.string.plugins_page_github_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && githubUrl.isNotBlank(),
                    onClick = {
                        val url = githubUrl.trim()
                        showGitHubDialog = false
                        githubUrl = ""
                        vm.importFromGitHub(url) { _, msg -> toaster.show(msg) }
                    },
                ) {
                    Text(stringResource(R.string.plugins_page_import_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showGitHubDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.plugins_page_delete_title),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            deleteTarget?.let { vm.deletePlugin(it) { _, msg -> toaster.show(msg) } }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
    ) {
        Text(stringResource(R.string.plugins_page_delete_message, deleteTarget?.name ?: ""))
    }

    settingsState?.let { state ->
        PluginSettingsSheet(
            state = state,
            busy = busy,
            onDismiss = { vm.closeSettings() },
            onSave = { values ->
                vm.saveSettings(state.plugin, values) { ok, msg ->
                    toaster.show(msg)
                    if (ok) vm.closeSettings()
                }
            },
        )
    }
}

@Composable
private fun ImportOption(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PluginCard(
    plugin: PluginInfo,
    busy: Boolean,
    onReload: () -> Unit,
    onDelete: () -> Unit,
    onSettings: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                HugeIcons.Puzzle,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = if (plugin.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = plugin.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                    )
                    if (plugin.version.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "v${plugin.version}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = "${plugin.id} · ${stringResource(R.string.plugins_page_counts, plugin.toolCount, plugin.promptCount)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (plugin.description.isNotBlank()) {
                    Text(
                        text = plugin.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }
                if (plugin.error != null) {
                    Text(
                        text = stringResource(R.string.plugins_page_load_error, plugin.error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 3,
                    )
                }
                if (plugin.loaded && plugin.error == null && plugin.ui.pages.isNotEmpty()) {
                    PluginPageLinks(
                        plugins = listOf(plugin),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            if (plugin.settings.isNotEmpty()) {
                IconButton(onClick = onSettings, enabled = !busy) {
                    Icon(
                        HugeIcons.Settings03,
                        contentDescription = stringResource(R.string.plugins_page_settings),
                    )
                }
            }
            IconButton(onClick = onReload, enabled = !busy) {
                Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.plugins_page_reload))
            }
            IconButton(onClick = onDelete, enabled = !busy) {
                Icon(
                    HugeIcons.Delete01,
                    contentDescription = stringResource(R.string.plugins_page_uninstall),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun PluginSettingsSheet(
    state: PluginSettingsDialogState,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (Map<String, JsonElement>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val strings = remember { mutableStateMapOf<String, String>() }
    val bools = remember { mutableStateMapOf<String, Boolean>() }
    val settingsStore: SettingsStore = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val chatModels = remember(settings.providers) {
        settings.providers
            .filter { it.enabled }
            .flatMap { provider ->
                provider.models
                    .filter { it.type == ModelType.CHAT }
                    .map { model -> provider to model }
            }
    }

    LaunchedEffect(state) {
        strings.clear()
        bools.clear()
        state.plugin.settings.forEach { field ->
            val value = state.values[field.key]
            val primitive = value as? JsonPrimitive
            when (field.type) {
                "boolean" -> bools[field.key] = primitive?.booleanOrNull ?: false
                "number" -> strings[field.key] = primitive?.contentOrNull ?: "0"
                else -> strings[field.key] = primitive?.contentOrNull ?: ""
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.plugins_page_settings_for, state.plugin.name),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            state.plugin.settings.forEach { field ->
                val label = field.label.ifBlank { field.key }
                when (field.type) {
                    "boolean" -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(label, style = MaterialTheme.typography.bodyLarge)
                                if (field.description.isNotBlank()) {
                                    Text(
                                        field.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Switch(
                                checked = bools[field.key] ?: false,
                                onCheckedChange = { bools[field.key] = it },
                                enabled = !busy,
                            )
                        }
                    }
                    "select" -> {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                            if (field.description.isNotBlank()) {
                                Text(
                                    field.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            field.options.forEach { option ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !busy) { strings[field.key] = option.value },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = strings[field.key] == option.value,
                                        onClick = { strings[field.key] = option.value },
                                        enabled = !busy,
                                    )
                                    Text(option.label.ifBlank { option.value })
                                }
                            }
                        }
                    }
                    "model" -> {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                            if (field.description.isNotBlank()) {
                                Text(
                                    field.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !busy) { strings[field.key] = "" },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = strings[field.key].isNullOrBlank(),
                                    onClick = { strings[field.key] = "" },
                                    enabled = !busy,
                                )
                                Text("默认（当前会话模型）")
                            }
                            chatModels.forEach { (provider, model) ->
                                val value = model.id.toString()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !busy) { strings[field.key] = value },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = strings[field.key] == value,
                                        onClick = { strings[field.key] = value },
                                        enabled = !busy,
                                    )
                                    Text(
                                        text = "${model.displayName.ifBlank { model.modelId }} · ${provider.name}",
                                        maxLines = 2,
                                    )
                                }
                            }
                            if (chatModels.isEmpty()) {
                                Text(
                                    text = "当前没有可用的聊天模型",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    else -> {
                        OutlinedTextField(
                            value = strings[field.key] ?: "",
                            onValueChange = { strings[field.key] = it },
                            label = { Text(label) },
                            supportingText = if (field.description.isNotBlank()) {
                                { Text(field.description) }
                            } else null,
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = {
                        val values = state.plugin.settings.associate { field ->
                            val value: JsonElement = when (field.type) {
                                "boolean" -> JsonPrimitive(bools[field.key] ?: false)
                                "number" -> {
                                    val text = strings[field.key] ?: ""
                                    val number = text.toDoubleOrNull()
                                    if (number != null) JsonPrimitive(number) else JsonPrimitive(text)
                                }
                                else -> JsonPrimitive(strings[field.key] ?: "")
                            }
                            field.key to value
                        }
                        onSave(values)
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.plugins_page_settings_save))
                }
            }
        }
    }
}
