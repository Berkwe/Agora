package com.newoether.agora.tool

import com.newoether.agora.api.ToolProperty
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.McpPolicyAction
import com.newoether.agora.orchestration.AgentCommPolicy
import com.newoether.agora.orchestration.AgentCommPolicyMode
import com.newoether.agora.orchestration.AgentControlOverride
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Shared JSON schema definitions and argument parsing for root-controlled subagent settings
 * (model, thinking level, permission profile, tool groups, and MCP server/tool policies).
 */
internal object AgentPolicyArgParser {
    val systemPromptProperty: Map<String, ToolProperty> = mapOf(
        "system_prompt" to ToolProperty("string", "Optional custom system prompt applied ONLY to this subagent (replaces default base system prompt for this subagent; pass empty string to clear). Requires Settings permission."),
    )

    fun controlProperties(allowSystemPrompt: Boolean = false): Map<String, ToolProperty> =
        if (allowSystemPrompt) controlProperties + systemPromptProperty else controlProperties

    val controlProperties: Map<String, ToolProperty> = mapOf(
        "thinking_level" to ToolProperty("string", "Optional thinking level when supported by the model (e.g. off, low, medium, high, max)."),
        "permission_profile" to ToolProperty("string", "Execution permission profile: read_only, ask_on_write, or full_access (cannot exceed parent)."),
        "disabled_tool_groups" to ToolProperty("array", "Optional tool groups to disable for this child (e.g. shell, web_search, mcp, memory, phone).", items = ToolProperty("string", "Tool group ID")),
        "mcp_enabled" to ToolProperty("boolean", "Allow MCP access for this child (default false; cannot exceed parent)."),
        "mcp_server_policies" to ToolProperty(
            "array",
            "Optional per-server MCP rules formatted as 'server_id=allow|ask|deny'.",
            items = ToolProperty("string", "Rule formatted as 'server_id=allow|ask|deny'."),
        ),
        "mcp_tool_policies" to ToolProperty(
            "array",
            "Optional per-tool MCP rules formatted as 'server_id::tool_name=allow|ask|deny'.",
            items = ToolProperty("string", "Rule formatted as 'server_id::tool_name=allow|ask|deny'."),
        ),
        "comm_policy" to ToolProperty("string", "Inter-agent communication ACL: all, same_group_only, parent_only, or none."),
        "allowed_peers" to ToolProperty("array", "Optional agent IDs explicitly allowed to communicate with this agent.", items = ToolProperty("string", "Agent ID")),
        "blocked_peers" to ToolProperty("array", "Optional agent IDs explicitly blocked from communicating with this agent.", items = ToolProperty("string", "Agent ID")),
    )

    fun parseControlOverride(
        args: JsonObject,
        parentCtx: GenerationContext,
        defaultMcpEnabled: Boolean = false,
        allowFullAccessForBackground: Boolean = false,
        allowCustomSystemPrompt: Boolean = false,
    ): AgentControlOverride {
        val modelId = (args["model_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
        val thinking = (args["thinking_level"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
        val requestedProfile = (args["permission_profile"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let(AgentPermissionProfile::fromWire)
        val effectiveProfile = when {
            allowFullAccessForBackground -> requestedProfile
            else -> requestedProfile?.let { AgentPermissionProfile.restrictByParent(parentCtx.permissionProfile, it) }
        }
        val resultArtifactKey = (args["result_artifact_key"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
        val hasSystemPromptArg = "system_prompt" in args
        if (hasSystemPromptArg && !allowCustomSystemPrompt) {
            throw IllegalStateException("Setting custom system prompts for subagents is disabled in Settings")
        }
        val rawSystemPrompt = if (hasSystemPromptArg) (args["system_prompt"] as? JsonPrimitive)?.takeIf { it.isString }?.content else null
        val clearCustomSystemPrompt = hasSystemPromptArg && rawSystemPrompt.isNullOrBlank()
        val customSystemPrompt = if (hasSystemPromptArg && !rawSystemPrompt.isNullOrBlank()) rawSystemPrompt.trim() else null
        val disabledGroups = (args["disabled_tool_groups"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(String::isNotBlank) }
            ?.toSet()
        val hasMcpArgs = "mcp_enabled" in args || "mcp_server_policies" in args || "mcp_tool_policies" in args
        val mcpPolicy = if (hasMcpArgs || !defaultMcpEnabled) {
            val enabled = (args["mcp_enabled"] as? JsonPrimitive)?.booleanOrNull ?: defaultMcpEnabled
            val serverMap = parsePolicyMap(args["mcp_server_policies"])
            val toolMap = parsePolicyMap(args["mcp_tool_policies"])
            val requestedPolicy = AgentMcpPolicy(
                enabled = enabled,
                defaultAction = McpPolicyAction.ALLOW,
                serverPolicies = serverMap,
                toolPolicies = toolMap,
            )
            val parentPolicy = parentCtx.mcpAccessPolicy ?: AgentMcpPolicy(enabled = parentCtx.mcpToolsEnabled)
            AgentMcpPolicy.restrictByParent(parentPolicy, requestedPolicy)
        } else null

        val hasCommArgs = "comm_policy" in args || "allowed_peers" in args || "blocked_peers" in args
        val commPolicy = if (hasCommArgs) {
            val mode = AgentCommPolicyMode.fromWire((args["comm_policy"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
                ?: AgentCommPolicyMode.ALL
            val allowed = (args["allowed_peers"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(String::isNotBlank) }
                ?.toSet().orEmpty()
            val blocked = (args["blocked_peers"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(String::isNotBlank) }
                ?.toSet().orEmpty()
            AgentCommPolicy(mode = mode, allowedPeers = allowed, blockedPeers = blocked)
        } else null

        return AgentControlOverride(
            modelId = modelId,
            thinkingLevel = thinking,
            permissionProfile = effectiveProfile,
            disabledToolGroups = disabledGroups,
            mcpAccessPolicy = mcpPolicy,
            commPolicy = commPolicy,
            resultArtifactKey = resultArtifactKey,
            customSystemPrompt = customSystemPrompt,
            clearCustomSystemPrompt = clearCustomSystemPrompt,
        )
    }

    fun applyOverrideToContext(
        base: GenerationContext,
        override: AgentControlOverride?,
    ): GenerationContext {
        if (override == null) return base
        val effectivePermission = override.permissionProfile?.let {
            AgentPermissionProfile.restrictByParent(base.permissionProfile, it)
        } ?: base.permissionProfile
        val baseMcp = base.mcpAccessPolicy ?: AgentMcpPolicy(enabled = base.mcpToolsEnabled)
        val effectiveMcp = override.mcpAccessPolicy?.let {
            AgentMcpPolicy.restrictByParent(baseMcp, it)
        } ?: base.mcpAccessPolicy
        val mergedDisabled = if (override.disabledToolGroups != null) {
            base.disabledToolGroups + override.disabledToolGroups
        } else base.disabledToolGroups
        return base.copy(
            thinkingLevelOverride = override.thinkingLevel ?: base.thinkingLevelOverride,
            permissionProfile = effectivePermission,
            disabledToolGroups = mergedDisabled,
            mcpAccessPolicy = effectiveMcp,
            mcpToolsEnabled = base.mcpToolsEnabled && (effectiveMcp?.enabled != false),
        )
    }

    private fun parsePolicyMap(element: kotlinx.serialization.json.JsonElement?): Map<String, McpPolicyAction> {
        if (element == null) return emptyMap()
        if (element is JsonArray) {
            return buildMap {
                element.forEach { item ->
                    val raw = (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                    val idx = raw.lastIndexOf('=')
                    if (idx > 0 && idx < raw.lastIndex) {
                        val key = raw.substring(0, idx).trim()
                        val action = McpPolicyAction.fromWire(raw.substring(idx + 1).trim())
                        if (key.isNotEmpty() && action != null) put(key, action)
                    }
                }
            }
        }
        val obj = when (element) {
            is JsonObject -> element
            is JsonPrimitive -> if (element.isString) {
                runCatching { kotlinx.serialization.json.Json.parseToJsonElement(element.content).jsonObject }.getOrNull()
            } else null
            else -> null
        } ?: return emptyMap()
        return buildMap {
            obj.forEach { (key, value) ->
                val action = McpPolicyAction.fromWire(runCatching { value.jsonPrimitive.content }.getOrNull())
                if (action != null) put(key, action)
            }
        }
    }
}
