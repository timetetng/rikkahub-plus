package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.data.ai.tools.McpFsCommand
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock

/**
 * env_exec 的渲染：认出 mcpfs 命令时，标题显示「server · tool」，
 * 摘要显示输出首部；普通命令退回命令行预览。
 */
object EnvExecToolUI : ToolUIRenderer {
    private const val TITLE_MAX_CHARS = 60
    private const val SUMMARY_MAX_LINES = 8

    override val toolName: String = "env_exec"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Tools

    private fun commandOf(context: ToolUIContext): String =
        context.arguments.getStringContent("command").orEmpty()

    private fun invocationOf(context: ToolUIContext): McpFsCommand? =
        McpFsCommand.parse(commandOf(context))

    @Composable
    override fun title(context: ToolUIContext): String {
        val command = commandOf(context)
        val invocation = remember(command) { McpFsCommand.parse(command) }
        if (invocation != null) return mcpTitle(invocation)

        val preview = command.lineSequence().firstOrNull()?.trim().orEmpty()
        if (preview.isEmpty()) return "env_exec"
        val truncated = if (preview.length > TITLE_MAX_CHARS) preview.take(TITLE_MAX_CHARS) + "…" else preview
        return "env · $truncated"
    }

    private fun mcpTitle(invocation: McpFsCommand): String {
        return when (invocation) {
            is McpFsCommand.Call -> {
                val prefix = invocation.server?.let { "$it · " }.orEmpty()
                if (invocation.describe) "mcp ${prefix}查看 ${invocation.tool} 用法"
                else "mcp $prefix${invocation.tool}"
            }
            is McpFsCommand.Search ->
                "mcp 搜索 · ${invocation.query.ifBlank { "工具" }}"
            is McpFsCommand.ListMount ->
                "mcp 目录 · ${invocation.path.removePrefix("/mnt/mcp").ifBlank { "/" }}"
            is McpFsCommand.Service ->
                "mcp 服务 · ${invocation.action}"
        }
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        invocationOf(context) != null && context.content != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val content = context.content ?: return
        val label = remember(context.arguments) {
            invocationOf(context)?.let { mcpTitle(it) }.orEmpty()
        }
        val output = remember(content) {
            listOf(
                content.getStringContent("stdout").orEmpty(),
                content.getStringContent("stderr").orEmpty(),
            ).filter { it.isNotBlank() }.joinToString("\n").trim()
        }
        val exitCode = content.getStringContent("exit_code")

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (exitCode != null) {
                    Text(
                        text = "exit $exitCode",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (exitCode == "0") MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (output.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = output.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = SUMMARY_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val invocation = remember(context.arguments) { invocationOf(context) }
        if (invocation == null) {
            DefaultToolPreview(context = context)
            return
        }
        val command = commandOf(context)
        val content = context.content
        val stdout = content.getStringContent("stdout").orEmpty()
        val stderr = content.getStringContent("stderr").orEmpty()
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = mcpTitle(invocation),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            HighlightCodeBlock(
                code = command,
                language = "bash",
                modifier = Modifier.fillMaxWidth(),
            )
            if (stdout.isNotBlank()) {
                Text(text = "stdout", style = MaterialTheme.typography.labelMedium)
                HighlightCodeBlock(
                    code = stdout,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (stderr.isNotBlank()) {
                Text(
                    text = "stderr",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = stderr,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
