package com.newoether.agora.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Access decision for an MCP server or individual MCP tool.
 *
 * Strictness ordering: ALLOW (0) < ASK (1) < DENY (2).
 * When combining parent and child policies, the stricter action always wins.
 */
@Serializable
enum class McpPolicyAction(val wireValue: String, val strictness: Int) {
    @SerialName("allow")
    ALLOW("allow", 0),

    @SerialName("ask")
    ASK("ask", 1),

    @SerialName("deny")
    DENY("deny", 2),
    ;

    companion object {
        fun fromWire(value: String?): McpPolicyAction? = when (value?.trim()?.lowercase()) {
            "allow" -> ALLOW
            "ask", "confirm" -> ASK
            "deny", "block" -> DENY
            else -> null
        }

        fun strictest(a: McpPolicyAction, b: McpPolicyAction): McpPolicyAction =
            if (a.strictness >= b.strictness) a else b
    }
}

/**
 * Effective MCP access policy enforced at both discovery (list/search) and dispatch (call).
 *
 * [serverPolicies] maps `serverId -> McpPolicyAction`.
 * [toolPolicies] maps `"$serverId::$rawToolName"` or `publicName -> McpPolicyAction`.
 */
@Serializable
data class AgentMcpPolicy(
    val enabled: Boolean = false,
    val defaultAction: McpPolicyAction = McpPolicyAction.ALLOW,
    val serverPolicies: Map<String, McpPolicyAction> = emptyMap(),
    val toolPolicies: Map<String, McpPolicyAction> = emptyMap(),
) {
    fun resolveServerAction(serverId: String): McpPolicyAction {
        if (!enabled) return McpPolicyAction.DENY
        return serverPolicies[serverId] ?: defaultAction
    }

    fun resolveToolAction(
        serverId: String,
        rawToolName: String,
        publicName: String? = null,
    ): McpPolicyAction {
        if (!enabled) return McpPolicyAction.DENY
        val scopedKey = toolKey(serverId, rawToolName)
        val explicitTool = toolPolicies[scopedKey]
            ?: publicName?.let { toolPolicies[it] }
            ?: toolPolicies[rawToolName]
        val serverAction = serverPolicies[serverId] ?: defaultAction
        // If server is explicitly DENY, no tool on that server may bypass it.
        if (serverAction == McpPolicyAction.DENY) return McpPolicyAction.DENY
        return explicitTool ?: serverAction
    }

    fun isServerDiscoverable(serverId: String): Boolean =
        resolveServerAction(serverId) != McpPolicyAction.DENY

    fun isToolDiscoverable(
        serverId: String,
        rawToolName: String,
        publicName: String? = null,
    ): Boolean = resolveToolAction(serverId, rawToolName, publicName) != McpPolicyAction.DENY

    companion object {
        val DISABLED = AgentMcpPolicy(enabled = false, defaultAction = McpPolicyAction.DENY)

        fun toolKey(serverId: String, rawToolName: String): String = "$serverId::$rawToolName"

        /**
         * Intersects [requested] with [parent] so a child agent can never exceed its parent's
         * MCP access ceiling at either server or tool granularity.
         */
        fun restrictByParent(parent: AgentMcpPolicy?, requested: AgentMcpPolicy): AgentMcpPolicy {
            if (parent == null) return requested
            if (!parent.enabled || !requested.enabled) return DISABLED
            val effectiveDefault = McpPolicyAction.strictest(parent.defaultAction, requested.defaultAction)
            val allServers = parent.serverPolicies.keys + requested.serverPolicies.keys
            val mergedServers = allServers.associateWith { serverId ->
                McpPolicyAction.strictest(
                    parent.resolveServerAction(serverId),
                    requested.resolveServerAction(serverId),
                )
            }
            val allTools = parent.toolPolicies.keys + requested.toolPolicies.keys
            val mergedTools = allTools.associateWith { key ->
                val parts = key.split("::", limit = 2)
                val parentAction = if (parts.size == 2) {
                    parent.resolveToolAction(parts[0], parts[1])
                } else {
                    parent.toolPolicies[key] ?: parent.defaultAction
                }
                val childAction = if (parts.size == 2) {
                    requested.resolveToolAction(parts[0], parts[1])
                } else {
                    requested.toolPolicies[key] ?: requested.defaultAction
                }
                McpPolicyAction.strictest(parentAction, childAction)
            }
            return AgentMcpPolicy(
                enabled = true,
                defaultAction = effectiveDefault,
                serverPolicies = mergedServers,
                toolPolicies = mergedTools,
            )
        }
    }
}
