package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpFsCommandTest {

    @Test
    fun parsesAbsoluteToolCall() {
        val cmd = "/mnt/mcp/github/tools/search_repositories --query 'mcpfs' --perPage 2"
        assertEquals(
            McpFsCommand.Call(server = "github", tool = "search_repositories", describe = false),
            McpFsCommand.parse(cmd),
        )
    }

    @Test
    fun parsesDescribe() {
        val cmd = "/mnt/mcp/github/tools/issue_read --help"
        val parsed = McpFsCommand.parse(cmd) as McpFsCommand.Call
        assertEquals("github", parsed.server)
        assertEquals("issue_read", parsed.tool)
        assertTrue(parsed.describe)
    }

    @Test
    fun parsesPipedJsonCall() {
        val cmd = "printf '%s' '{\"query\":\"mcpfs\"}' | /mnt/mcp/github/tools/search_repositories"
        val parsed = McpFsCommand.parse(cmd) as McpFsCommand.Call
        assertEquals("github", parsed.server)
        assertEquals("search_repositories", parsed.tool)
    }

    @Test
    fun parsesMergedToolWithServerPrefix() {
        val parsed = McpFsCommand.parse("/mnt/mcp/tools/github:issue_read --method get") as McpFsCommand.Call
        assertEquals("github", parsed.server)
        assertEquals("issue_read", parsed.tool)
    }

    @Test
    fun parsesSearch() {
        val parsed = McpFsCommand.parse("/mnt/mcp/search repository") as McpFsCommand.Search
        assertEquals("repository", parsed.query)
    }

    @Test
    fun parsesListMount() {
        val parsed = McpFsCommand.parse("ls -la /mnt/mcp") as McpFsCommand.ListMount
        assertEquals("/mnt/mcp", parsed.path)
    }

    @Test
    fun parsesServiceAction() {
        val parsed = McpFsCommand.parse("systemctl restart mcpfs") as McpFsCommand.Service
        assertEquals("restart", parsed.action)
    }

    @Test
    fun ignoresUnrelatedCommand() {
        assertNull(McpFsCommand.parse("git status"))
        assertNull(McpFsCommand.parse("ls /root"))
        assertNull(McpFsCommand.parse(""))
    }
}
