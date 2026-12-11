package com.newoether.agora.orchestration

import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-agent runtime configuration controlled by the root/parent agent.
 *
 * Allows root agents to govern each subagent's model, thinking level, permission profile,
 * disabled tool groups, and MCP access policy (always bounded by parent privilege ceilings).
 */
data class AgentControlOverride(
    val modelId: String? = null,
    val thinkingLevel: String? = null,
    val permissionProfile: AgentPermissionProfile? = null,
    val disabledToolGroups: Set<String>? = null,
    val mcpAccessPolicy: AgentMcpPolicy? = null,
)

class AgentControlConfigStore {
    private val overrides = ConcurrentHashMap<String, AgentControlOverride>()

    fun get(agentId: String): AgentControlOverride? = overrides[agentId]

    fun set(agentId: String, override: AgentControlOverride) {
        overrides[agentId] = override
    }

    fun update(agentId: String, transform: (AgentControlOverride) -> AgentControlOverride): AgentControlOverride =
        overrides.compute(agentId) { _, existing ->
            transform(existing ?: AgentControlOverride())
        }!!

    fun remove(agentId: String) {
        overrides.remove(agentId)
    }

    fun clear() {
        overrides.clear()
    }
}
