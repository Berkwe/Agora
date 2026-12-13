package com.newoether.agora.mcp

import com.newoether.agora.automation.AutomationExecutionGate
import com.newoether.agora.automation.ConversationExecutionCoordinator
import com.newoether.agora.automation.TaskExecutionEngine
import com.newoether.agora.data.repository.ConversationRepository
import com.newoether.agora.data.repository.SettingsRepository
import com.newoether.agora.viewmodel.GenerationContext

/**
 * Dispatches automatic agent turns when a subscribed MCP resource changes and `autoAgentTurn`
 * is enabled — independent of Android system or in-app notification settings and with zero polling.
 */
class McpResourceAutoTurnDispatcher(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val engine: TaskExecutionEngine,
    private val coordinator: ConversationExecutionCoordinator,
    private val gate: AutomationExecutionGate,
    private val activeConversationIdProvider: () -> String? = { null },
    private val enqueueIfBusy: suspend (conversationId: String, text: String) -> Boolean = { _, _ -> false },
) {
    suspend fun dispatch(event: McpResourceEvent) {
        if (!event.autoAgentTurn) return
        val targetId = resolveTargetConversationId(event) ?: return
        val targetChat = conversations.getConversation(targetId) ?: return
        val modelId = targetChat.modelId?.takeIf(String::isNotBlank)
            ?: settings.selectedModel.value
        val prompt = buildEventPrompt(event)
        if (runCatching { enqueueIfBusy(targetId, prompt) }.getOrDefault(false)) return
        val contextOverride = GenerationContext(
            conversationId = targetId,
            mcpToolsEnabled = settings.mcpToolsEnabled.value,
            subagentToolsEnabled = settings.subagentToolsEnabled.value,
            subagentModelIds = settings.subagentEnabledModels.value?.toList(),
        )
        gate.withExecution {
            coordinator.withAutomationConversationLock(targetId) {
                conversations.recoverConversationRuntime(targetId)
                engine.runOnceWithAutomationGuardsHeld(
                    conversationId = targetId,
                    userText = prompt,
                    modelId = modelId,
                    requestKind = "mcp_event",
                    contextOverride = contextOverride,
                )
            }
        }
    }

    private suspend fun resolveTargetConversationId(event: McpResourceEvent): String? {
        val explicit = event.targetConversationId?.takeIf(String::isNotBlank)
        if (explicit != null && conversations.getConversation(explicit) != null) {
            return explicit
        }
        val active = activeConversationIdProvider()?.takeIf(String::isNotBlank)
        if (active != null && conversations.getConversation(active) != null) {
            return active
        }
        return conversations.getAllConversationsList()
            .asSequence()
            .filter { it.parentConversationId == null && it.origin == "user" }
            .maxByOrNull { it.lastUpdated }
            ?.id
    }

    private fun buildEventPrompt(event: McpResourceEvent): String = buildString {
        append("[MCP Resource Event]\n")
        append("Server: ${event.serverName} (${event.serverId})\n")
        append("Resource URI: ${event.uri}\n")
        if (!event.previousText.isNullOrBlank()) {
            append("Previous state:\n${event.previousText.take(1500)}\n\n")
        }
        append("Current state:\n${event.contentText.ifBlank { "(empty)" }.take(3000)}\n\n")
        append("This update arrived automatically via MCP resource subscription. Respond or act on the change as needed.")
    }
}
