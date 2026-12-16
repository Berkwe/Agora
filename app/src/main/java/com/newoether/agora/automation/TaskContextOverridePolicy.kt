package com.newoether.agora.automation

import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.viewmodel.GenerationAdmissionSnapshot
import com.newoether.agora.viewmodel.GenerationContext

/**
 * Merges a caller's [contextOverride] (e.g. from root-managed subagent or orchestration spawn)
 * onto the captured admission snapshot while enforcing parent privilege ceilings and propagating
 * explicit thinking-level overrides into the provider's [com.newoether.agora.viewmodel.GenerationConfig].
 */
internal fun applyTaskContextOverrides(
    captured: GenerationAdmissionSnapshot,
    conversationId: String,
    contextOverride: GenerationContext?,
    foregroundServiceManagedExternally: Boolean,
): GenerationAdmissionSnapshot {
    // contextOverride is already parent-validated by OrchestrationCoordinator / SubagentManager;
    // do not clamp it against the child's default subagent policy captured in `captured.context`.
    val effectiveMcpPolicy = contextOverride?.mcpAccessPolicy ?: captured.context.mcpAccessPolicy
    val effectivePermission = contextOverride?.permissionProfile ?: captured.context.permissionProfile
    val effectiveThinking = contextOverride?.thinkingLevelOverride
        ?.takeIf(String::isNotBlank)
        ?: captured.context.thinkingLevelOverride
    val effectiveConfig = if (effectiveThinking != null) {
        captured.config.copy(
            thinkingEnabled = !effectiveThinking.equals("off", ignoreCase = true),
            thinkingLevel = effectiveThinking,
        )
    } else captured.config
    val taskContext = (contextOverride ?: captured.context).copy(
        conversationId = conversationId,
        toolEffectIdentity = null,
        todoEnabled = (contextOverride?.todoEnabled ?: true) && captured.context.todoEnabled,
        goalEnabled = (contextOverride?.goalEnabled ?: true) && captured.context.goalEnabled,
        planAfterCompact = (contextOverride?.planAfterCompact ?: true) && captured.context.planAfterCompact,
        plan = captured.context.plan,
        subagentToolsEnabled = contextOverride?.subagentToolsEnabled
            ?: (captured.context.subagentToolsEnabled && contextOverride == null),
        accessPastConversations = captured.context.accessPastConversations && contextOverride == null,
        automationToolsEnabled = contextOverride?.automationToolsEnabled ?: false,
        mcpToolsEnabled = (contextOverride?.mcpToolsEnabled ?: captured.context.mcpToolsEnabled) &&
            (effectiveMcpPolicy?.enabled != false),
        mcpAccessPolicy = effectiveMcpPolicy,
        permissionProfile = effectivePermission,
        thinkingLevelOverride = effectiveThinking,
        foregroundServiceManagedExternally = foregroundServiceManagedExternally,
    )
    return captured.copy(
        config = effectiveConfig,
        context = taskContext,
        automaticCompact = captured.automaticCompact.copy(
            generationConfig = if (effectiveThinking != null) {
                captured.automaticCompact.generationConfig.copy(
                    thinkingEnabled = !effectiveThinking.equals("off", ignoreCase = true),
                    thinkingLevel = effectiveThinking,
                )
            } else captured.automaticCompact.generationConfig,
            generationContext = taskContext,
        ),
    )
}
