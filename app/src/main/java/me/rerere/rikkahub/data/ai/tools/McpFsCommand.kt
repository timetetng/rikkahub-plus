package me.rerere.rikkahub.data.ai.tools

/**
 * 从 env_exec 的 shell 命令里认出 mcpfs 调用，供 UI 展示「正在调哪个 server 的哪个工具」。
 *
 * 只做识别，不做执行：mcpfs 工具本身就是命令行程序，模型直接用 env_exec 跑即可。
 */
sealed interface McpFsCommand {
    /** 调用/查看某个具体工具。server 为 null 表示走合并视图 /mnt/mcp/tools 且没带 server 前缀。 */
    data class Call(
        val server: String?,
        val tool: String,
        val describe: Boolean,
    ) : McpFsCommand

    /** /mnt/mcp/search <query>：按名字和描述搜工具。 */
    data class Search(val query: String) : McpFsCommand

    /** 浏览挂载目录本身（ls /mnt/mcp、ls /mnt/mcp/tools 等）。 */
    data class ListMount(val path: String) : McpFsCommand

    /** systemctl ... mcpfs：挂载服务运维。 */
    data class Service(val action: String) : McpFsCommand

    companion object {
        private const val MOUNT_ROOT = "/mnt/mcp"

        private val SERVER_TOOL = Regex(
            """(?:^|[\s'"=])${Regex.escape(MOUNT_ROOT)}/([A-Za-z0-9_.\-]+)/tools/([A-Za-z0-9_.\-]+)"""
        )
        private val MERGED_TOOL = Regex(
            """(?:^|[\s'"=])${Regex.escape(MOUNT_ROOT)}/tools/([A-Za-z0-9_.\-:]+)"""
        )
        private val RELATIVE_TOOL = Regex("""(?:^|[\s;&|])\./tools/([A-Za-z0-9_.\-:]+)""")
        private val SEARCH_CALL = Regex("""${Regex.escape(MOUNT_ROOT)}/search\b([^|;&\n]*)""")
        private val SERVICE_CALL = Regex("""systemctl\s+(start|stop|restart|status|disable|enable)\s+mcpfs\b""")
        private val LIST_CALL = Regex("""\b(?:ls|find|tree)\b[^|;&\n]*${Regex.escape(MOUNT_ROOT)}([^\s|;&]*)?""")

        fun parse(command: String?): McpFsCommand? {
            val cmd = command?.trim().orEmpty()
            if (cmd.isEmpty()) return null

            SERVICE_CALL.find(cmd)?.let { return Service(it.groupValues[1]) }

            if (!cmd.contains(MOUNT_ROOT) && !cmd.contains("./tools/")) return null

            SEARCH_CALL.find(cmd)?.let { m ->
                val query = m.groupValues[1]
                    .trim()
                    .trim('\'', '"')
                    .substringBefore('\n')
                    .trim()
                return Search(query)
            }

            SERVER_TOOL.find(cmd)?.let { m ->
                return Call(
                    server = m.groupValues[1],
                    tool = m.groupValues[2],
                    describe = cmd.contains("--help"),
                )
            }

            MERGED_TOOL.find(cmd)?.let { m ->
                val raw = m.groupValues[1]
                val server = raw.substringBefore(':', "").ifBlank { null }
                val tool = if (server != null) raw.substringAfter(':') else raw
                return Call(server = server, tool = tool, describe = cmd.contains("--help"))
            }

            if (cmd.contains(MOUNT_ROOT) || cmd.contains("cd /mnt/mcp")) {
                RELATIVE_TOOL.find(cmd)?.let { m ->
                    val raw = m.groupValues[1]
                    val server = raw.substringBefore(':', "").ifBlank { null }
                    if (server != null) {
                        return Call(server, raw.substringAfter(':'), cmd.contains("--help"))
                    }
                }
            }

            LIST_CALL.find(cmd)?.let { m ->
                val suffix = m.groupValues.getOrNull(1).orEmpty()
                return ListMount(MOUNT_ROOT + suffix)
            }

            return null
        }
    }
}
