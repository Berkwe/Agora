package com.newoether.agora.viewmodel

import com.newoether.agora.data.AgentToolCeiling
import com.newoether.agora.data.AgentToolDecision
import com.newoether.agora.data.McpToolScope
import com.newoether.agora.data.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal typealias ConfirmAgentTool = suspend (String, String, String?) -> Boolean

internal suspend fun SettingsRepository.currentAgentToolCeiling(context: GenerationContext): AgentToolCeiling =
    try {
        context.agentToolCeiling.intersect(readAgentToolPermissions().ceiling(context.subagentCaller))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        AgentToolCeiling(denyAll = true)
    }

/** Recheck after any suspension on user input. A live decision can restrict, never widen, a Run. */
internal suspend fun authorizeAgentTool(
    context: GenerationContext,
    name: String,
    label: String,
    arguments: String,
    readCeiling: suspend (GenerationContext) -> AgentToolCeiling,
    confirm: ConfirmAgentTool?,
    target: McpToolScope? = null,
): AgentToolDecision {
    val decision = readCeiling(context).decision(name, target)
    if (decision == AgentToolDecision.DENY) return AgentToolDecision.DENY
    if (decision == AgentToolDecision.ASK) {
        // Never ask the user to approve arguments they cannot see in the in-app prompt.
        if (arguments.length > 8_192) return AgentToolDecision.DENY
        if (confirm?.invoke(label, arguments, context.conversationId) != true) return AgentToolDecision.DENY
        if (readCeiling(context).decision(name, target) == AgentToolDecision.DENY) return AgentToolDecision.DENY
    }
    currentCoroutineContext().ensureActive()
    return decision
}

/** Provider-executed tools cannot honor an Agora one-shot prompt, so only Allow enables them. */
internal fun GenerationContext.allowsHostedTool(name: String): Boolean =
    agentToolCeiling.decision(name) == AgentToolDecision.ALLOW

internal fun com.newoether.agora.api.ProviderConfig.restrictHostedTools(ceiling: AgentToolCeiling) = copy(
    codeExecutionEnabled = codeExecutionEnabled && ceiling.decision("provider_code_execution") == AgentToolDecision.ALLOW,
    googleSearchEnabled = googleSearchEnabled && ceiling.decision("provider_google_search") == AgentToolDecision.ALLOW,
    openAiWebSearchEnabled = openAiWebSearchEnabled &&
        ceiling.decision("provider_openai_web_search") == AgentToolDecision.ALLOW,
)

/** Only capabilities actually offered to the delegating Run can be transferred. */
internal fun GenerationContext.mcpDelegationCeiling(): AgentToolCeiling =
    if (mcpToolsEnabled && "mcp" !in disabledToolGroups) agentToolCeiling
    else agentToolCeiling.intersect(AgentToolCeiling(mcpScopes = listOf(
        com.newoether.agora.data.AgentMcpGrant(emptySet(), emptySet()),
    )))
