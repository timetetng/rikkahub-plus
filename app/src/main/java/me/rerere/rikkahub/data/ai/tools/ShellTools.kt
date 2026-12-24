package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.ProcessExec

/**
 * Shell 执行工具 — execute_command
 * 在 Android 沙箱中执行 shell 命令，返回 stdout、stderr 和退出码。
 * 注意：权限仅限于 App 自身的 sandbox 目录。
 */
fun createShellTools(): List<Tool> {
    return listOf(
        Tool(
            name = "execute_command",
            description = """
                Execute a shell command on the Android device. Use file_read/write/list/copy/move for file operations.
                DO NOT use for reading/writing/listing files — use the file_* tools instead.
                Returns stdout, stderr, and exit code as a JSON object.
                Commands run in the app's sandbox — no root, no system-wide access.
                Use for: logcat, device info, grep, zip.
                Avoid: interactive commands (they will hang), long-running commands (30s timeout).
            """.trimIndent().replace("\n", " "),
            needsApproval = { false },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("command", buildJsonObject {
                            put("type", "string")
                            put("description", "Shell command to execute (e.g., 'logcat -d | grep Error', 'ls -la', 'df -h')")
                        })
                    },
                    required = listOf("command"),
                )
            },
            execute = { args ->
                val command = args.jsonObject["command"]?.jsonPrimitive?.content
                    ?: error("command parameter is required")
                val res = ProcessExec.runSplit(arrayOf("sh", "-c", command), null, 30L)
                if (res.timedOut) error("Command timed out after 30 seconds")
                val payload = buildJsonObject {
                    put("stdout", kotlinx.serialization.json.JsonPrimitive(res.stdout))
                    put("stderr", kotlinx.serialization.json.JsonPrimitive(res.stderr))
                    put("exit_code", kotlinx.serialization.json.JsonPrimitive(res.exitCode))
                }
                listOf(UIMessagePart.Text(payload.toString()))
            },
        )
    )
}
