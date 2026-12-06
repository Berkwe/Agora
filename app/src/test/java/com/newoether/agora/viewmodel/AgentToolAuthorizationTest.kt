package com.newoether.agora.viewmodel

import com.newoether.agora.data.AgentMcpGrant
import com.newoether.agora.data.AgentToolCeiling
import com.newoether.agora.data.AgentToolDecision
import com.newoether.agora.data.AgentToolMode
import com.newoether.agora.data.AgentToolPermissions
import com.newoether.agora.data.AgentToolProfile
import com.newoether.agora.data.McpToolOverride
import com.newoether.agora.data.McpToolScope
import com.newoether.agora.data.decodeAgentToolPermissions
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AgentToolAuthorizationTest {
    @Test fun `read only cannot be overridden to run shell grep or remote tools`() {
        val ceiling = AgentToolPermissions(parent = AgentToolProfile(
            mode = AgentToolMode.READ_ONLY,
            toolOverrides = mapOf("execute_shell_command" to AgentToolDecision.ALLOW),
        )).ceiling(false)
        assertEquals(AgentToolDecision.DENY, ceiling.decision("shell_exec"))
        assertEquals(AgentToolDecision.DENY, ceiling.decision("file_grep"))
        assertEquals(AgentToolDecision.ALLOW, ceiling.decision("file_read"))
        assertEquals(AgentToolDecision.DENY, ceiling.decision("mcp_call_tool", McpToolScope("server", "read")))
    }

    @Test fun `child exceptions cannot loosen parent or widen exact scopes`() {
        val read = McpToolScope("server", "read")
        val write = McpToolScope("server", "write")
        val settings = AgentToolPermissions(
            parent = AgentToolProfile(mcpOverrides = listOf(McpToolOverride(write, AgentToolDecision.DENY))),
            subagent = AgentToolProfile(mcpOverrides = listOf(McpToolOverride(write, AgentToolDecision.ALLOW))),
            subagentMcpServerIds = setOf("server"),
        )
        val ceiling = settings.ceiling(true).intersect(AgentToolCeiling(mcpScopes = listOf(
            AgentMcpGrant(setOf(read), emptySet()),
        )))
        assertEquals(AgentToolDecision.ALLOW, ceiling.decision("mcp_call_tool", read))
        assertEquals(AgentToolDecision.DENY, ceiling.decision("mcp_call_tool", write))
        assertEquals(AgentToolDecision.DENY, ceiling.decision("mcp_call_tool", read.copy(serverId = "other")))
        assertEquals(AgentToolDecision.DENY, settings.ceiling(true).decision("mcp_call_tool", write))
        assertFalse(AgentToolPermissions().ceiling(true).hasMcpScope())
        assertFalse(ceiling.intersect(AgentToolCeiling(mcpScopes = listOf(
            AgentMcpGrant(setOf(write), emptySet()),
        ))).includesMcpServer("server"))
    }

    @Test fun `exact override can allow a change but wrapper allow cannot approve MCP wholesale`() {
        val exact = McpToolScope("a", "write")
        val profile = AgentToolProfile(
            mode = AgentToolMode.CONFIRM_CHANGES,
            toolOverrides = mapOf("mcp_call_tool" to AgentToolDecision.ALLOW, "todo_update" to AgentToolDecision.ALLOW),
            mcpOverrides = listOf(McpToolOverride(exact, AgentToolDecision.ALLOW)),
        )
        val ceiling = AgentToolPermissions(parent = profile).ceiling(false)
        assertEquals(AgentToolDecision.ALLOW, ceiling.decision("todo_update"))
        assertEquals(AgentToolDecision.ALLOW, ceiling.decision("mcp_call_tool", exact))
        assertEquals(AgentToolDecision.ASK, ceiling.decision("mcp_call_tool", exact.copy(toolName = "another")))
        assertFalse(GenerationContext(agentToolCeiling = ceiling).allowsHostedTool("provider_code_execution"))
    }

    @Test fun `approval absent or revoked never authorizes mutation`() = runTest {
        var ceiling = AgentToolPermissions(parent = AgentToolProfile(AgentToolMode.CONFIRM_CHANGES)).ceiling(false)
        val context = GenerationContext(conversationId = "owner")
        assertEquals(AgentToolDecision.DENY, authorizeAgentTool(context, "todo_update", "todo_update", "{}", { ceiling }, null))
        assertEquals(AgentToolDecision.DENY, authorizeAgentTool(context, "todo_update", "todo_update", "{}", { ceiling },
            { label, arguments, owner ->
                assertEquals(listOf("todo_update", "{}", "owner"), listOf(label, arguments, owner))
                ceiling = AgentToolCeiling(denyAll = true)
                true
            },
        ))
    }

    @Test fun `missing settings keep legacy full while invalid settings cannot decode as full`() {
        val legacy = decodeAgentToolPermissions(null)
        assertEquals(AgentToolMode.FULL, legacy.parent.mode)
        assertFalse(legacy.ceiling(true).hasMcpScope())
        val settings = legacy.copy(subagentMcpScope = setOf(McpToolScope("server", "tool")))
        val encoded = Json.encodeToString(AgentToolPermissions.serializer(), settings)
        assertEquals(settings, decodeAgentToolPermissions(encoded))
        assertTrue(runCatching { decodeAgentToolPermissions("""{"parent":{"mode":"unknown"}}""") }.isFailure)
    }
}
