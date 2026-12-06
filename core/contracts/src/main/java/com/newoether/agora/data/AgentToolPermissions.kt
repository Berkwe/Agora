package com.newoether.agora.data

import com.newoether.agora.tool.BuiltInToolNames
import kotlinx.serialization.Serializable

@Serializable
enum class AgentToolMode { READ_ONLY, CONFIRM_CHANGES, FULL }

/** Ordered least to most restrictive so intersections can never upgrade an action. */
@Serializable
enum class AgentToolDecision { ALLOW, ASK, DENY }

@Serializable
data class McpToolScope(val serverId: String, val toolName: String)

@Serializable
data class McpToolOverride(val scope: McpToolScope, val decision: AgentToolDecision)

@Serializable
data class AgentToolProfile(
    val mode: AgentToolMode = AgentToolMode.FULL,
    val toolOverrides: Map<String, AgentToolDecision> = emptyMap(),
    val mcpOverrides: List<McpToolOverride> = emptyList(),
) {
    internal fun decision(name: String, target: McpToolScope?): AgentToolDecision {
        val read = target == null && name in READ_TOOLS
        // An override never opens a capability explicitly excluded by Read Only. In particular,
        // remote MCP execution cannot be classified as read-only using server-provided hints.
        if (mode == AgentToolMode.READ_ONLY && !read) return AgentToolDecision.DENY
        val overrides = toolOverrides.asSequence()
            .filter { BuiltInToolNames.canonical(it.key) == name }.map { it.value }
        val explicit = if (target == null) overrides.maxOrNull() else {
            val targetOverride = mcpOverrides.asSequence().filter { it.scope == target }.map { it.decision }.maxOrNull()
            val targetDefault = if (mode == AgentToolMode.CONFIRM_CHANGES) AgentToolDecision.ASK else AgentToolDecision.ALLOW
            maxOf(overrides.maxOrNull() ?: AgentToolDecision.ALLOW, targetOverride ?: targetDefault)
        }
        return explicit ?: if (mode == AgentToolMode.CONFIRM_CHANGES && !read) {
            AgentToolDecision.ASK
        } else AgentToolDecision.ALLOW
    }

    private companion object {
        // No name-pattern inference, arbitrary shell, job wait, remote annotations, or delegation
        // waits (which can acknowledge a completion). Unknown tools are treated as changes.
        val READ_TOOLS = setOf(
            "memory_list", "memory_read", "active_memory_read", "skill_list", "skill_read",
            "todo_read", "conversation_search", "conversation_list", "conversation_read",
            "web_search", "web_fetch", "task_list", "agent_list",
            "file_read", "file_glob", "file_view_image",
            "mcp_list_servers", "mcp_search_tools", "provider_google_search", "provider_openai_web_search",
        )
    }
}

/** Device-local user settings; server grants intentionally cover all tools on that exact server. */
@Serializable
data class AgentToolPermissions(
    val parent: AgentToolProfile = AgentToolProfile(),
    val subagent: AgentToolProfile = AgentToolProfile(),
    val subagentMcpScope: Set<McpToolScope> = emptySet(),
    val subagentMcpServerIds: Set<String> = emptySet(),
) {
    fun ceiling(isChild: Boolean): AgentToolCeiling = AgentToolCeiling(
        profiles = if (isChild) listOf(parent, subagent) else listOf(parent),
        mcpScopes = if (isChild) listOf(AgentMcpGrant(subagentMcpScope, subagentMcpServerIds)) else emptyList(),
    )
}

@Serializable
data class AgentMcpGrant(val tools: Set<McpToolScope>, val servers: Set<String>) {
    fun allows(target: McpToolScope) = target.serverId in servers || target in tools
}

/** Composable Run ceilings; every member must permit the action (including queued parents). */
@Serializable
data class AgentToolCeiling(
    val profiles: List<AgentToolProfile> = emptyList(),
    val mcpScopes: List<AgentMcpGrant> = emptyList(),
    val denyAll: Boolean = false,
) {
    fun intersect(other: AgentToolCeiling) = AgentToolCeiling(
        (profiles + other.profiles).distinct(), (mcpScopes + other.mcpScopes).distinct(), denyAll || other.denyAll,
    )

    fun decision(name: String, target: McpToolScope? = null): AgentToolDecision {
        val canonical = BuiltInToolNames.canonical(name)
        if (denyAll || (target != null && mcpScopes.any { !it.allows(target) })) return AgentToolDecision.DENY
        if (canonical == "mcp_call_tool" && target == null) {
            // Definition eligibility only. Actual invocation must carry an exact resolved target.
            if (profiles.any { it.mode == AgentToolMode.READ_ONLY } || !hasMcpScope()) return AgentToolDecision.DENY
        }
        return profiles.maxOfOrNull { it.decision(canonical, target) } ?: AgentToolDecision.ALLOW
    }

    fun includesMcpServer(serverId: String): Boolean = !denyAll && (
        mcpScopes.all { serverId in it.servers } || mcpScopes.any { grant ->
            grant.tools.any { target -> target.serverId == serverId && mcpScopes.all { it.allows(target) } }
        }
    )

    fun includesMcpTool(target: McpToolScope): Boolean =
        !denyAll && mcpScopes.all { it.allows(target) } &&
            (mcpScopes.isEmpty() || decision("mcp_call_tool", target) != AgentToolDecision.DENY)

    fun hasMcpScope(): Boolean {
        if (denyAll) return false
        if (mcpScopes.isEmpty()) return true
        val first = mcpScopes.first()
        return first.servers.any { id -> mcpScopes.all { id in it.servers } } ||
            mcpScopes.any { grant -> grant.tools.any { target -> mcpScopes.all { it.allows(target) } } }
    }
}
