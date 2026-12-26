package com.newoether.agora.automation

import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.orchestration.AgentControlOverride
import com.newoether.agora.orchestration.OrchestrationPolicy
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

/**
 * Overlays orchestration membership and runtime [AgentControlOverride] settings onto a freshly
 * captured [GenerationAdmissionSnapshot] WITHOUT clobbering settings-derived capabilities such as
 * `shellEnabled`, `shellDevices`, `sandboxEnabled`, `webSearchEnabled`, `skillCatalog`, or
 * `imageGenEnabled`.
 *
 * Used whenever an orchestration agent wakes up asynchronously (peer mail, rerun, steer, event
 * subscription, or queued delivery while busy) where no live parent [GenerationContext] exists.
 */
internal fun applyOrchestrationRuntimeOverlay(
    captured: GenerationAdmissionSnapshot,
    agent: OrchAgentEntity,
    org: OrchOrgEntity,
    control: AgentControlOverride?,
    rootPermissionProfile: AgentPermissionProfile,
    globalMcpToolsEnabled: Boolean,
    defaultSubagentMcpPolicy: AgentMcpPolicy,
    subagentModelIds: List<String>?,
): GenerationAdmissionSnapshot {
    val isRoot = agent.depth == 0
    val effectivePermission = if (isRoot) {
        captured.context.permissionProfile
    } else {
        control?.permissionProfile ?: if (rootPermissionProfile == AgentPermissionProfile.READ_ONLY) {
            AgentPermissionProfile.READ_ONLY
        } else {
            AgentPermissionProfile.FULL_ACCESS
        }
    }
    val effectiveMcpPolicy = if (isRoot) {
        captured.context.mcpAccessPolicy
    } else {
        control?.mcpAccessPolicy ?: defaultSubagentMcpPolicy
    }
    val effectiveMcpEnabled = if (isRoot) {
        captured.context.mcpToolsEnabled
    } else {
        globalMcpToolsEnabled && (effectiveMcpPolicy?.enabled == true)
    }
    val effectiveDisabledToolGroups = if (isRoot) {
        captured.context.disabledToolGroups
    } else {
        control?.disabledToolGroups ?: captured.context.disabledToolGroups
    }
    val effectiveThinking = control?.thinkingLevel
        ?.takeIf(String::isNotBlank)
        ?: captured.context.thinkingLevelOverride
    val effectiveConfig = if (effectiveThinking != null) {
        captured.config.copy(
            thinkingEnabled = !effectiveThinking.equals("off", ignoreCase = true),
            thinkingLevel = effectiveThinking,
        )
    } else {
        captured.config
    }
    val overlaidContext = captured.context.copy(
        conversationId = agent.conversationId,
        toolEffectIdentity = null,
        subagentToolsEnabled = if (isRoot) captured.context.subagentToolsEnabled else agent.canSpawn,
        subagentModelIds = subagentModelIds ?: captured.context.subagentModelIds,
        accessPastConversations = if (isRoot) captured.context.accessPastConversations else false,
        orchestrationRootId = org.rootConversationId,
        orchestrationDepth = agent.depth,
        orchestrationMaxDepth = org.maxDepth,
        orchestrationCanSpawn = agent.canSpawn,
        orchestrationCanInspectPeers = agent.canInspectPeers,
        orchestrationCanSteerDescendants = agent.canSteerDescendants,
        orchestrationWritablePathPrefixes = OrchestrationPolicy.decodeStringList(agent.writablePathPrefixesJson),
        permissionProfile = effectivePermission,
        disabledToolGroups = effectiveDisabledToolGroups,
        mcpAccessPolicy = effectiveMcpPolicy,
        mcpToolsEnabled = effectiveMcpEnabled,
        thinkingLevelOverride = effectiveThinking,
    )
    return captured.copy(
        config = effectiveConfig,
        context = overlaidContext,
        automaticCompact = captured.automaticCompact.copy(
            generationConfig = if (effectiveThinking != null) {
                captured.automaticCompact.generationConfig.copy(
                    thinkingEnabled = !effectiveThinking.equals("off", ignoreCase = true),
                    thinkingLevel = effectiveThinking,
                )
            } else {
                captured.automaticCompact.generationConfig
            },
            generationContext = overlaidContext,
        ),
    )
}
