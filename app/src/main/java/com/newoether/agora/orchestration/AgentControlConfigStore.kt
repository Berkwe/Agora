package com.newoether.agora.orchestration

import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import java.util.concurrent.ConcurrentHashMap

enum class AgentCommPolicyMode {
    ALL,
    SAME_GROUP_ONLY,
    PARENT_ONLY,
    NONE;

    companion object {
        fun fromWire(raw: String?): AgentCommPolicyMode? = when (raw?.trim()?.lowercase()) {
            "all" -> ALL
            "same_group_only", "same_group", "group_only" -> SAME_GROUP_ONLY
            "parent_only", "parent", "root_only" -> PARENT_ONLY
            "none", "isolated" -> NONE
            else -> null
        }
    }
}

data class AgentCommPolicy(
    val mode: AgentCommPolicyMode = AgentCommPolicyMode.ALL,
    val allowedPeers: Set<String> = emptySet(),
    val blockedPeers: Set<String> = emptySet(),
)

/**
 * Per-agent runtime configuration controlled by the root/parent agent.
 *
 * Allows root agents to govern each subagent's model, thinking level, permission profile,
 * disabled tool groups, MCP access policy, and inter-agent communication policy
 * (always bounded by parent privilege ceilings), plus tracks configDirty and last error metadata.
 */
data class AgentControlOverride(
    val modelId: String? = null,
    val thinkingLevel: String? = null,
    val permissionProfile: AgentPermissionProfile? = null,
    val disabledToolGroups: Set<String>? = null,
    val mcpAccessPolicy: AgentMcpPolicy? = null,
    val commPolicy: AgentCommPolicy? = null,
    val configDirty: Boolean = false,
    val lastErrorText: String? = null,
    val lastErrorCode: String? = null,
    val resultArtifactKey: String? = null,
    val customSystemPrompt: String? = null,
    val clearCustomSystemPrompt: Boolean = false,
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

    fun recordError(agentId: String, errorText: String?, errorCode: String? = null) {
        if (errorText.isNullOrBlank() && errorCode.isNullOrBlank()) return
        update(agentId) { it.copy(lastErrorText = errorText, lastErrorCode = errorCode) }
    }

    fun clearError(agentId: String) {
        overrides.computeIfPresent(agentId) { _, existing ->
            existing.copy(lastErrorText = null, lastErrorCode = null)
        }
    }

    fun clearConfigDirty(agentId: String) {
        overrides.computeIfPresent(agentId) { _, existing ->
            if (existing.configDirty) existing.copy(configDirty = false) else existing
        }
    }

    fun remove(agentId: String) {
        overrides.remove(agentId)
    }

    fun clear() {
        overrides.clear()
    }

    companion object {
        fun resolveCustomSystemPrompt(existing: String?, override: AgentControlOverride): String? = when {
            override.clearCustomSystemPrompt -> null
            override.customSystemPrompt != null -> override.customSystemPrompt
            else -> existing
        }
    }
}
