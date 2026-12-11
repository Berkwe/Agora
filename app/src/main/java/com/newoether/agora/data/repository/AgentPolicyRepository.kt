package com.newoether.agora.data.repository

import com.newoether.agora.data.DEFAULT_SUBAGENT_MCP_ENABLED
import com.newoether.agora.data.agentPermissionProfile
import com.newoether.agora.data.buildMainAgentMcpPolicy
import com.newoether.agora.data.buildSubagentMcpPolicy
import com.newoether.agora.data.mcpResourceSubscriptions
import com.newoether.agora.data.mcpServerPolicies
import com.newoether.agora.data.mcpToolPolicies
import com.newoether.agora.data.saveAgentPermissionProfile
import com.newoether.agora.data.saveMcpResourceSubscriptions
import com.newoether.agora.data.saveMcpServerPolicies
import com.newoether.agora.data.saveMcpToolPolicies
import com.newoether.agora.data.saveSubagentMcpEnabled
import com.newoether.agora.data.saveSubagentMcpServerPolicies
import com.newoether.agora.data.saveSubagentMcpToolPolicies
import com.newoether.agora.data.saveSubagentPermissionProfile
import com.newoether.agora.data.saveSubagentThinkingLevel
import com.newoether.agora.data.subagentMcpEnabled
import com.newoether.agora.data.subagentMcpServerPolicies
import com.newoether.agora.data.subagentMcpToolPolicies
import com.newoether.agora.data.subagentPermissionProfile
import com.newoether.agora.data.subagentThinkingLevel
import com.newoether.agora.mcp.McpResourceSubscriptionConfig
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.McpPolicyAction
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Hot-published policy repository attached to [SettingsRepository] for:
 * - Agent / subagent permission profiles (`READ_ONLY`, `ASK_ON_WRITE`, `FULL_ACCESS`)
 * - Subagent default thinking level
 * - Subagent MCP toggle (default OFF) + server/tool-level `ALLOW` / `ASK` / `DENY` policies
 * - MCP resource notification subscriptions
 */
class AgentPolicyRepository internal constructor(
    private val repo: SettingsRepository,
) {
    val agentPermissionProfile: StateFlow<AgentPermissionProfile> =
        repo.publication.hot(repo.settingsManager.agentPermissionProfile, AgentPermissionProfile.DEFAULT)

    val subagentPermissionProfile: StateFlow<AgentPermissionProfile> =
        repo.publication.hot(repo.settingsManager.subagentPermissionProfile, AgentPermissionProfile.DEFAULT)

    val subagentThinkingLevel: StateFlow<String?> =
        repo.publication.hot(repo.settingsManager.subagentThinkingLevel, null)

    val subagentMcpEnabled: StateFlow<Boolean> =
        repo.publication.hot(repo.settingsManager.subagentMcpEnabled, DEFAULT_SUBAGENT_MCP_ENABLED)

    val mcpServerPolicies: StateFlow<Map<String, McpPolicyAction>> =
        repo.publication.hot(repo.settingsManager.mcpServerPolicies, emptyMap())

    val mcpToolPolicies: StateFlow<Map<String, McpPolicyAction>> =
        repo.publication.hot(repo.settingsManager.mcpToolPolicies, emptyMap())

    val subagentMcpServerPolicies: StateFlow<Map<String, McpPolicyAction>> =
        repo.publication.hot(repo.settingsManager.subagentMcpServerPolicies, emptyMap())

    val subagentMcpToolPolicies: StateFlow<Map<String, McpPolicyAction>> =
        repo.publication.hot(repo.settingsManager.subagentMcpToolPolicies, emptyMap())

    val mcpResourceSubscriptions: StateFlow<List<McpResourceSubscriptionConfig>> =
        repo.publication.hot(repo.settingsManager.mcpResourceSubscriptions, emptyList())

    fun effectiveMainMcpPolicy(): AgentMcpPolicy = buildMainAgentMcpPolicy(
        mcpToolsEnabled = repo.mcpToolsEnabled.value,
        serverPolicies = mcpServerPolicies.value,
        toolPolicies = mcpToolPolicies.value,
    )

    fun effectiveSubagentMcpPolicy(): AgentMcpPolicy = buildSubagentMcpPolicy(
        parentPolicy = effectiveMainMcpPolicy(),
        subagentMcpEnabled = subagentMcpEnabled.value,
        serverPolicies = subagentMcpServerPolicies.value,
        toolPolicies = subagentMcpToolPolicies.value,
    )

    fun effectiveSubagentPermissionProfile(): AgentPermissionProfile =
        AgentPermissionProfile.restrictByParent(
            parent = agentPermissionProfile.value,
            requested = subagentPermissionProfile.value,
        )

    fun setAgentPermissionProfile(profile: AgentPermissionProfile) = repo.scope.launch {
        repo.settingsManager.saveAgentPermissionProfile(profile)
    }

    fun setSubagentPermissionProfile(profile: AgentPermissionProfile) = repo.scope.launch {
        repo.settingsManager.saveSubagentPermissionProfile(profile)
    }

    fun setSubagentThinkingLevel(level: String?) = repo.scope.launch {
        repo.settingsManager.saveSubagentThinkingLevel(level)
    }

    fun setSubagentMcpEnabled(enabled: Boolean) = repo.scope.launch {
        repo.settingsManager.saveSubagentMcpEnabled(enabled)
    }

    fun setMcpServerPolicy(serverId: String, action: McpPolicyAction) = repo.scope.launch {
        val next = mcpServerPolicies.value.toMutableMap().apply { put(serverId, action) }
        repo.settingsManager.saveMcpServerPolicies(next)
    }

    fun setMcpToolPolicy(serverId: String, rawToolName: String, action: McpPolicyAction?) = repo.scope.launch {
        val key = AgentMcpPolicy.toolKey(serverId, rawToolName)
        val next = mcpToolPolicies.value.toMutableMap().apply {
            if (action == null) remove(key) else put(key, action)
        }
        repo.settingsManager.saveMcpToolPolicies(next)
    }

    fun setSubagentMcpServerPolicy(serverId: String, action: McpPolicyAction) = repo.scope.launch {
        val next = subagentMcpServerPolicies.value.toMutableMap().apply { put(serverId, action) }
        repo.settingsManager.saveSubagentMcpServerPolicies(next)
    }

    fun setSubagentMcpToolPolicy(serverId: String, rawToolName: String, action: McpPolicyAction?) = repo.scope.launch {
        val key = AgentMcpPolicy.toolKey(serverId, rawToolName)
        val next = subagentMcpToolPolicies.value.toMutableMap().apply {
            if (action == null) remove(key) else put(key, action)
        }
        repo.settingsManager.saveSubagentMcpToolPolicies(next)
    }

    fun upsertMcpResourceSubscription(config: McpResourceSubscriptionConfig) = repo.scope.launch {
        val normalized = config.copy(uri = config.uri.trim())
        if (normalized.uri.isBlank()) return@launch
        val next = mcpResourceSubscriptions.value
            .filterNot { it.serverId == normalized.serverId && it.uri == normalized.uri } + normalized
        repo.settingsManager.saveMcpResourceSubscriptions(next)
    }

    fun removeMcpResourceSubscription(serverId: String, uri: String) = repo.scope.launch {
        val next = mcpResourceSubscriptions.value
            .filterNot { it.serverId == serverId && it.uri == uri }
        repo.settingsManager.saveMcpResourceSubscriptions(next)
    }
}
