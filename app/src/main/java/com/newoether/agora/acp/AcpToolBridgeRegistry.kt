package com.newoether.agora.acp

import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.tool.ToolExecutionResult
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Immutable authorization principal bound to a single active ACP/MCP session.
 * Prevents an ACP agent from spoofing another conversationId, escaping its organization,
 * or bypassing runtime capability/E-Stop checks.
 */
data class AcpSessionPrincipal(
    val conversationId: String,
    val rootConversationId: String,
    val runId: String? = null,
    val pass: Int? = null,
    val canSpawn: Boolean = false,
)

/**
 * Live tool-execution binding captured for an active Agora generation turn (foreground chat,
 * background Loop/Task, or orchestrated multi-agent worker) so [AgoraLocalMcpServer] can execute
 * Agora's native tools on behalf of `agy acp` via MCP with strict per-session authentication.
 */
data class AcpToolBridgeBinding(
    val conversationId: String?,
    val isAutomation: Boolean,
    val definitions: () -> List<ToolDefinition>,
    val execute: suspend (toolName: String, argumentsJson: String) -> ToolExecutionResult,
    val principal: AcpSessionPrincipal? = null,
    val sessionBearerToken: String = generateSessionToken(),
) {
    companion object {
        private val secureRandom = SecureRandom()

        fun generateSessionToken(): String =
            ByteArray(24).also { secureRandom.nextBytes(it) }.let {
                Base64.getUrlEncoder().withoutPadding().encodeToString(it)
            }
    }
}

object AcpToolBridgeRegistry {
    private val bindings = ConcurrentHashMap<String, AcpToolBridgeBinding>()

    @Volatile
    private var latestBinding: AcpToolBridgeBinding? = null

    fun register(sessionKey: String, binding: AcpToolBridgeBinding) {
        bindings[sessionKey] = binding
        latestBinding = binding
    }

    fun unregister(sessionKey: String, binding: AcpToolBridgeBinding) {
        bindings.remove(sessionKey, binding)
        if (latestBinding === binding) {
            latestBinding = bindings.values.firstOrNull()
        }
    }

    fun resolve(sessionKey: String?): AcpToolBridgeBinding? {
        if (!sessionKey.isNullOrBlank()) {
            return bindings[sessionKey]
        }
        return latestBinding
    }

    /**
     * Authenticates an incoming MCP HTTP request against the exact session binding.
     * - When [sessionKey] is present (`/mcp/{sessionKey}`): NEVER falls back to another session;
     *   requires constant-time match against that binding's [AcpToolBridgeBinding.sessionBearerToken]
     *   (or [legacyServerToken] ONLY when the binding has no principal isolation).
     * - When [sessionKey] is null (`/mcp`): requires [legacyServerToken].
     */
    fun resolveAuthenticated(
        sessionKey: String?,
        providedBearerToken: String?,
        legacyServerToken: String,
    ): AcpToolBridgeBinding? {
        if (providedBearerToken.isNullOrBlank()) return null
        if (!sessionKey.isNullOrBlank()) {
            val exact = bindings[sessionKey] ?: return null
            if (constantTimeEquals(providedBearerToken, exact.sessionBearerToken)) return exact
            if (exact.principal == null && constantTimeEquals(providedBearerToken, legacyServerToken)) {
                return exact
            }
            return null
        }
        if (!constantTimeEquals(providedBearerToken, legacyServerToken)) return null
        return latestBinding?.takeIf { it.principal == null } ?: latestBinding
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

internal suspend inline fun <T> withAcpToolBridge(
    provider: com.newoether.agora.api.LlmProvider,
    conversationId: String,
    config: com.newoether.agora.api.ProviderConfig,
    context: com.newoether.agora.viewmodel.GenerationContext,
    toolExecutor: com.newoether.agora.viewmodel.GenerationToolExecutor,
    block: (com.newoether.agora.api.ProviderConfig) -> T,
): T {
    if (provider.name != com.newoether.agora.util.Constants.PROVIDER_ANTIGRAVITY_ACP) {
        return block(config)
    }
    val key = config.sessionId?.takeIf { it.isNotBlank() } ?: conversationId
    val principal = AcpSessionPrincipal(
        conversationId = conversationId,
        rootConversationId = context.orchestrationRootId ?: conversationId,
        runId = context.toolEffectIdentity?.runId,
        pass = context.toolEffectIdentity?.pass,
        canSpawn = context.orchestrationCanSpawn || context.subagentToolsEnabled,
    )
    val binding = AcpToolBridgeBinding(
        conversationId = conversationId,
        isAutomation = context.automationCaller,
        definitions = { toolExecutor.definitions(context) },
        execute = { name, args -> toolExecutor.executeForMcp(name, args, context) },
        principal = principal,
    )
    AcpToolBridgeRegistry.register(key, binding)
    val effective = if (config.sessionId.isNullOrBlank()) config.copy(sessionId = key) else config
    return try {
        block(effective)
    } finally {
        AcpToolBridgeRegistry.unregister(key, binding)
    }
}
