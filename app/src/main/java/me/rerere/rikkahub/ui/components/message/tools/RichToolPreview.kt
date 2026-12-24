package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.rikkahub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkahub.ui.components.richtext.DiffRemovedColor
import me.rerere.rikkahub.ui.components.richtext.DiffView
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.parseDiffStats
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.generateUnifiedDiff

/**
 * 详情弹窗中工具调用的结构化预览: 命令输出, 文件内容, 文本改动 diff
 *
 * 由 [buildRichPreview] 从工具名与入参/输出解析得到; 解析不出时返回 null, 调用方退回通用 JSON 预览。
 */
internal sealed interface RichPreview {
    /** shell / env_exec: 命令行 + stdout/stderr + 退出码 */
    data class Command(
        val command: String,
        val cwd: String?,
        val exitCode: String?,
        val stdout: String,
        val stderr: String,
        val note: String?,
    ) : RichPreview

    /** 文件内容: 按扩展名语法高亮展示 */
    data class Code(
        val path: String?,
        val language: String,
        val code: String,
        val meta: List<String>,
    ) : RichPreview

    /** 文本改动: 由入参的 old/new 片段生成 unified diff */
    data class Patch(
        val path: String?,
        val diff: String?,
        val meta: List<String>,
    ) : RichPreview
}

private val PREVIEW_TEXT_STYLE = TextStyle(fontSize = 11.sp, lineHeight = 15.sp)

/**
 * 未知语言的文本按内容自动识别: 识别得出就用识别结果, 否则保留 [fallback]。
 * 识别的语言同时作为代码块标题展示, 让读者知道是按什么解析的。
 */
@Composable
private fun autoLanguage(code: String, fallback: String = "plaintext"): String {
    if (fallback != "plaintext") return fallback
    val highlighter = LocalCodeHighlighter.current
    // 逐个语法打分不便宜, 放到后台算, 先按 fallback 渲染
    val detected by produceState(initialValue = fallback, code, highlighter) {
        value = withContext(Dispatchers.Default) { highlighter.detect(code) } ?: fallback
    }
    return detected
}

/** 解析工具调用对应的结构化预览, 认不出返回 null */
internal fun buildRichPreview(
    toolName: String,
    arguments: JsonElement,
    content: JsonElement?,
    output: List<UIMessagePart>,
): RichPreview? {
    val outputText = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val path = arguments.getStringContent("path") ?: content.getStringContent("path")
    return when (toolName) {
        "env_exec", "execute_command", "workspace_shell" -> commandPreview(arguments, content)

        "env_read_file" -> {
            val code = content.getStringContent("text") ?: outputText
            val isImage = content.getStringContent("image") == "true"
            if (content == null || isImage || code.isBlank()) null else RichPreview.Code(
                path = path,
                language = languageOfPath(path),
                code = code,
                meta = readMeta(content),
            )
        }

        "env_write_file" -> arguments.getStringContent("content")?.let { text ->
            RichPreview.Code(
                path = path,
                language = languageOfPath(path),
                code = text,
                meta = listOfNotNull(content.getStringContent("bytes")?.let { "$it bytes" }),
            )
        }

        "env_edit_file" -> patchPreview(path, arguments, content, outputText)

        "file" -> when (val action = arguments.getStringContent("action")) {
            "read" -> if (outputText.isBlank()) null else RichPreview.Code(
                path = path,
                language = languageOfPath(path),
                code = stripLineNumberPrefix(outputText),
                meta = readMeta(content),
            )

            "write" -> arguments.getStringContent("content")?.let { text ->
                RichPreview.Code(
                    path = path,
                    language = languageOfPath(path),
                    code = text,
                    meta = listOfNotNull(outputText.takeIf { it.isNotBlank() }),
                )
            }

            "patch" -> patchPreview(path, arguments, content, outputText)

            "list", "search", "copy", "move", "mkdir", "delete" ->
                if (outputText.isBlank()) null
                else RichPreview.Code(null, "plaintext", outputText, listOfNotNull(action?.let { "action: $it" }))

            else -> null
        }

        else -> null
    }
}

private fun commandPreview(arguments: JsonElement, content: JsonElement?): RichPreview.Command? {
    val command = arguments.getStringContent("command")?.takeIf { it.isNotBlank() } ?: return null
    val detached = content.getStringContent("status") == "detached"
    val exitCode = content.getStringContent("exit_code") ?: content.getStringContent("exitCode")
    val note = if (detached) {
        content.getStringContent("job")?.let { "已转后台运行 (job: $it)" } ?: "已转后台运行"
    } else {
        null
    }
    return RichPreview.Command(
        command = command,
        cwd = content.getStringContent("cwd") ?: arguments.getStringContent("cwd"),
        exitCode = exitCode,
        stdout = content.getStringContent("stdout").orEmpty(),
        stderr = content.getStringContent("stderr").orEmpty(),
        note = note,
    )
}

private fun readMeta(content: JsonElement?): List<String> = buildList {
    content.getStringContent("size")?.let { add("$it bytes") }
    content.getStringContent("bytes")?.let { add("$it bytes") }
    val offset = content.getStringContent("offset")
    val limit = content.getStringContent("limit")
    if (offset != null && limit != null) add("从第 $offset 行起 $limit 行")
    if (content.getStringContent("truncated")?.toBoolean() == true) add("已截断")
}

private val LINE_NUMBER_PREFIX = Regex("""^\d+\|""")

/** file 工具的 read 输出每行是 `行号|内容`, 展示时去掉行号, 交给代码块的自身行号 */
private fun stripLineNumberPrefix(text: String): String {
    if (text.isBlank()) return text
    val lines = text.lines()
    val contentLines = lines.filter { it.isNotBlank() && !it.startsWith("[") }
    if (contentLines.isEmpty() || contentLines.any { !LINE_NUMBER_PREFIX.containsMatchIn(it) }) {
        return text
    }
    return lines.joinToString("\n") { it.replaceFirst(LINE_NUMBER_PREFIX, "") }
}

private fun patchPreview(
    path: String?,
    arguments: JsonElement,
    content: JsonElement?,
    outputText: String,
): RichPreview.Patch? {
    val diff = diffOf(editsOf(arguments), path)
    val meta = buildList {
        content.getStringContent("replacements")?.let { add("$it 处替换") }
        val lines = (content as? JsonObject)?.get("lines") as? JsonArray
        if (lines != null && lines.isNotEmpty()) {
            add("行 " + lines.joinToString(", ") { it.toString() })
        }
        val before = content.getStringContent("bytes_before")
        val after = content.getStringContent("bytes_after")
        if (before != null && after != null) add("$before → $after bytes")
        if (diff == null && outputText.isNotBlank()) add(outputText)
    }
    if (diff == null && meta.isEmpty()) return null
    return RichPreview.Patch(path = path, diff = diff, meta = meta)
}

/** 从入参取 old/new 片段: 优先 edits[], 其次单条 old_string/new_string */
private fun editsOf(arguments: JsonElement): List<Pair<String, String>> {
    val obj = arguments as? JsonObject ?: return emptyList()
    val arr = obj["edits"] as? JsonArray
    if (arr != null) {
        return arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val old = textOf(o, "old_string", "oldText") ?: return@mapNotNull null
            old to (textOf(o, "new_string", "newText") ?: "")
        }
    }
    val old = textOf(obj, "old_string", "oldText") ?: return emptyList()
    return listOf(old to (textOf(obj, "new_string", "newText") ?: ""))
}

private fun textOf(obj: JsonObject, vararg keys: String): String? {
    for (key in keys) {
        val value = obj[key] as? JsonPrimitive ?: continue
        if (value.isString) return value.content
    }
    return null
}

private fun diffOf(edits: List<Pair<String, String>>, path: String?): String? {
    val target = path ?: "file"
    val blocks = edits.mapNotNull { (old, new) -> generateUnifiedDiff(old, new, target) }
    if (blocks.isEmpty()) return null
    if (blocks.size == 1) return blocks[0]
    return blocks.mapIndexed { index, block -> "# edit ${index + 1}\n$block" }.joinToString("\n")
}

/** 由文件扩展名推断语法高亮语言 */
internal fun languageOfPath(path: String?): String = when (
    path?.substringAfterLast('.', "")?.lowercase().orEmpty()
) {
    "kt", "kts" -> "kotlin"
    "java" -> "java"
    "js", "mjs", "cjs" -> "javascript"
    "ts" -> "typescript"
    "tsx" -> "tsx"
    "jsx" -> "jsx"
    "py" -> "python"
    "rb" -> "ruby"
    "go" -> "go"
    "rs" -> "rust"
    "c", "h" -> "c"
    "cpp", "cc", "cxx", "hpp", "hxx" -> "cpp"
    "cs" -> "csharp"
    "swift" -> "swift"
    "php" -> "php"
    "sh", "bash", "zsh" -> "bash"
    "json" -> "json"
    "xml" -> "xml"
    "html", "htm" -> "html"
    "css" -> "css"
    "scss" -> "scss"
    "yaml", "yml" -> "yaml"
    "toml" -> "toml"
    "md", "markdown" -> "markdown"
    "sql" -> "sql"
    "gradle" -> "groovy"
    else -> "plaintext"
}

@Composable
internal fun RichToolPreview(preview: RichPreview) {
    Column(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (preview) {
            is RichPreview.Command -> CommandBody(preview)
            is RichPreview.Code -> CodeBody(preview)
            is RichPreview.Patch -> PatchBody(preview)
        }
    }
}

@Composable
private fun PreviewSectionLabel(text: String, isError: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PreviewMeta(meta: List<String>) {
    if (meta.isEmpty()) return
    Text(
        text = meta.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun CommandBody(preview: RichPreview.Command) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "命令",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            ExitBadge(preview.exitCode)
        }
        PreviewMeta(listOfNotNull(preview.note))
        HighlightCodeBlock(
            code = if (preview.cwd.isNullOrBlank()) preview.command else "# cwd: ${preview.cwd}\n${preview.command}",
            language = "bash",
            style = PREVIEW_TEXT_STYLE,
            modifier = Modifier.fillMaxWidth(),
        )
        if (preview.stdout.isNotBlank()) {
            PreviewSectionLabel("stdout")
            HighlightCodeBlock(
                code = preview.stdout,
                language = autoLanguage(preview.stdout),
                style = PREVIEW_TEXT_STYLE,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (preview.stderr.isNotBlank()) {
            PreviewSectionLabel("stderr", isError = true)
            HighlightCodeBlock(
                code = preview.stderr,
                language = autoLanguage(preview.stderr),
                style = PREVIEW_TEXT_STYLE,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ExitBadge(exitCode: String?) {
    if (exitCode == null) return
    val ok = exitCode == "0"
    Text(
        text = "exit $exitCode",
        style = MaterialTheme.typography.labelSmall,
        color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun CodeBody(preview: RichPreview.Code) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = preview.path ?: "内容",
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        PreviewMeta(preview.meta)
        if (preview.code.isBlank()) {
            Text(
                text = "(空)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            HighlightCodeBlock(
                code = preview.code,
                language = autoLanguage(preview.code, preview.language),
                style = PREVIEW_TEXT_STYLE,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PatchBody(preview: RichPreview.Patch) {
    val diff = preview.diff
    val stats = remember(diff) { diff?.let { parseDiffStats(it) } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = preview.path ?: "diff",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (stats != null) {
                Text(
                    text = "+${stats.additions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = DiffAddedColor,
                )
                Text(
                    text = "-${stats.deletions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = DiffRemovedColor,
                )
            }
        }
        PreviewMeta(preview.meta)
        if (diff != null) {
            DiffView(diff = diff, modifier = Modifier.fillMaxWidth())
        } else {
            Text(
                text = "(没有可显示的差异)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 通用 JSON 预览: 顶层字段逐个展示, 多行字符串按字段语义选择语言渲染成代码块,
 * 其余非标量字段仍以高亮 JSON 呈现。
 */
@Composable
internal fun SmartJsonPreview(element: JsonElement) {
    val obj = element as? JsonObject
    if (obj == null) {
        HighlightCodeBlock(
            code = JsonInstantPretty.encodeToString(element),
            language = "json",
            style = PREVIEW_TEXT_STYLE,
            modifier = Modifier.fillMaxWidth(),
        )
        return
    }
    val pathHint = obj.getStringContent("path") ?: obj.getStringContent("file")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        obj.forEach { (key, value) ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            when {
                text != null && (text.contains('\n') || text.length > 120) -> {
                    PreviewSectionLabel(key)
                    val fieldLanguage = languageForField(key, pathHint)
                    HighlightCodeBlock(
                        code = text,
                        language = if (fieldLanguage == "plaintext") autoLanguage(text) else fieldLanguage,
                        style = PREVIEW_TEXT_STYLE,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                value is JsonPrimitive -> Text(
                    text = "$key: ${value.content}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                )

                else -> {
                    PreviewSectionLabel(key)
                    HighlightCodeBlock(
                        code = JsonInstantPretty.encodeToString(value),
                        language = "json",
                        style = PREVIEW_TEXT_STYLE,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

private fun languageForField(key: String, path: String?): String = when (key) {
    "command", "script", "cmd" -> "bash"
    "content", "text", "code", "old_string", "new_string", "oldText", "newText" -> languageOfPath(path)
    else -> "plaintext"
}
