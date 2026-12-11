package com.newoether.agora.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.newoether.agora.mcp.McpResourceSubscriptionConfig
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.McpPolicyAction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal val AGENT_PERMISSION_PROFILE = stringPreferencesKey("agent_permission_profile")
internal val SUBAGENT_PERMISSION_PROFILE = stringPreferencesKey("subagent_permission_profile")
internal val SUBAGENT_THINKING_LEVEL = stringPreferencesKey("subagent_thinking_level")
internal val SUBAGENT_MCP_ENABLED = booleanPreferencesKey("subagent_mcp_enabled")
internal val MCP_SERVER_POLICIES_JSON = stringPreferencesKey("mcp_server_policies_json")
internal val MCP_TOOL_POLICIES_JSON = stringPreferencesKey("mcp_tool_policies_json")
internal val SUBAGENT_MCP_SERVER_POLICIES_JSON = stringPreferencesKey("subagent_mcp_server_policies_json")
internal val SUBAGENT_MCP_TOOL_POLICIES_JSON = stringPreferencesKey("subagent_mcp_tool_policies_json")
internal val MCP_RESOURCE_SUBSCRIPTIONS_JSON = stringPreferencesKey("mcp_resource_subscriptions_json")

internal const val DEFAULT_SUBAGENT_MCP_ENABLED = false

private val policyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private fun decodePolicyMap(raw: String?): Map<String, McpPolicyAction> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching { policyJson.decodeFromString<Map<String, McpPolicyAction>>(raw) }
        .getOrDefault(emptyMap())
}

private fun decodeSubscriptions(raw: String?): List<McpResourceSubscriptionConfig> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching { policyJson.decodeFromString<List<McpResourceSubscriptionConfig>>(raw) }
        .getOrDefault(emptyList())
}

val SettingsManager.agentPermissionProfile: Flow<AgentPermissionProfile>
    get() = context.dataStore.data.map { AgentPermissionProfile.fromWire(it[AGENT_PERMISSION_PROFILE]) }

val SettingsManager.subagentPermissionProfile: Flow<AgentPermissionProfile>
    get() = context.dataStore.data.map { AgentPermissionProfile.fromWire(it[SUBAGENT_PERMISSION_PROFILE]) }

val SettingsManager.subagentThinkingLevel: Flow<String?>
    get() = context.dataStore.data.map { it[SUBAGENT_THINKING_LEVEL]?.takeIf(String::isNotBlank) }

val SettingsManager.subagentMcpEnabled: Flow<Boolean>
    get() = context.dataStore.data.map { it[SUBAGENT_MCP_ENABLED] ?: DEFAULT_SUBAGENT_MCP_ENABLED }

val SettingsManager.mcpServerPolicies: Flow<Map<String, McpPolicyAction>>
    get() = context.dataStore.data.map { decodePolicyMap(it[MCP_SERVER_POLICIES_JSON]) }

val SettingsManager.mcpToolPolicies: Flow<Map<String, McpPolicyAction>>
    get() = context.dataStore.data.map { decodePolicyMap(it[MCP_TOOL_POLICIES_JSON]) }

val SettingsManager.subagentMcpServerPolicies: Flow<Map<String, McpPolicyAction>>
    get() = context.dataStore.data.map { decodePolicyMap(it[SUBAGENT_MCP_SERVER_POLICIES_JSON]) }

val SettingsManager.subagentMcpToolPolicies: Flow<Map<String, McpPolicyAction>>
    get() = context.dataStore.data.map { decodePolicyMap(it[SUBAGENT_MCP_TOOL_POLICIES_JSON]) }

val SettingsManager.mcpResourceSubscriptions: Flow<List<McpResourceSubscriptionConfig>>
    get() = context.dataStore.data.map { decodeSubscriptions(it[MCP_RESOURCE_SUBSCRIPTIONS_JSON]) }

suspend fun SettingsManager.saveAgentPermissionProfile(profile: AgentPermissionProfile) {
    context.dataStore.edit { it[AGENT_PERMISSION_PROFILE] = profile.wireValue }
}

suspend fun SettingsManager.saveSubagentPermissionProfile(profile: AgentPermissionProfile) {
    context.dataStore.edit { it[SUBAGENT_PERMISSION_PROFILE] = profile.wireValue }
}

suspend fun SettingsManager.saveSubagentThinkingLevel(level: String?) {
    context.dataStore.edit { prefs ->
        if (level.isNullOrBlank()) prefs.remove(SUBAGENT_THINKING_LEVEL)
        else prefs[SUBAGENT_THINKING_LEVEL] = level.trim()
    }
}

suspend fun SettingsManager.saveSubagentMcpEnabled(enabled: Boolean) {
    context.dataStore.edit { it[SUBAGENT_MCP_ENABLED] = enabled }
}

suspend fun SettingsManager.saveMcpServerPolicies(policies: Map<String, McpPolicyAction>) {
    context.dataStore.edit { it[MCP_SERVER_POLICIES_JSON] = policyJson.encodeToString(policies) }
}

suspend fun SettingsManager.saveMcpToolPolicies(policies: Map<String, McpPolicyAction>) {
    context.dataStore.edit { it[MCP_TOOL_POLICIES_JSON] = policyJson.encodeToString(policies) }
}

suspend fun SettingsManager.saveSubagentMcpServerPolicies(policies: Map<String, McpPolicyAction>) {
    context.dataStore.edit { it[SUBAGENT_MCP_SERVER_POLICIES_JSON] = policyJson.encodeToString(policies) }
}

suspend fun SettingsManager.saveSubagentMcpToolPolicies(policies: Map<String, McpPolicyAction>) {
    context.dataStore.edit { it[SUBAGENT_MCP_TOOL_POLICIES_JSON] = policyJson.encodeToString(policies) }
}

suspend fun SettingsManager.saveMcpResourceSubscriptions(configs: List<McpResourceSubscriptionConfig>) {
    context.dataStore.edit { it[MCP_RESOURCE_SUBSCRIPTIONS_JSON] = policyJson.encodeToString(configs) }
}

fun buildMainAgentMcpPolicy(
    mcpToolsEnabled: Boolean,
    serverPolicies: Map<String, McpPolicyAction>,
    toolPolicies: Map<String, McpPolicyAction>,
): AgentMcpPolicy = AgentMcpPolicy(
    enabled = mcpToolsEnabled,
    defaultAction = McpPolicyAction.ALLOW,
    serverPolicies = serverPolicies,
    toolPolicies = toolPolicies,
)

fun buildSubagentMcpPolicy(
    parentPolicy: AgentMcpPolicy,
    subagentMcpEnabled: Boolean,
    serverPolicies: Map<String, McpPolicyAction>,
    toolPolicies: Map<String, McpPolicyAction>,
): AgentMcpPolicy = AgentMcpPolicy.restrictByParent(
    parent = parentPolicy,
    requested = AgentMcpPolicy(
        enabled = subagentMcpEnabled,
        defaultAction = McpPolicyAction.ALLOW,
        serverPolicies = serverPolicies,
        toolPolicies = toolPolicies,
    ),
)
