package com.newoether.agora.ui.chat.interaction

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.newoether.agora.AgoraApplication
import com.newoether.agora.R
import kotlinx.coroutines.launch

/**
 * Tidy, Subagent-style horizontal capsule strip for dynamic orchestration groups and org status.
 */
@Composable
internal fun ConversationOrchestrationCapsuleStrip(
    conversationId: String?,
    onSelectConversation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot = rememberOrchestrationSnapshot(conversationId)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sheetState by remember(snapshot?.rootConversationId) {
        mutableStateOf<OrchestrationSheetTarget?>(null)
    }

    AnimatedVisibility(
        visible = snapshot != null,
        enter = fadeIn(tween(180)) + expandVertically(tween(200)),
        exit = fadeOut(tween(150)) + shrinkVertically(tween(180)),
        modifier = modifier,
    ) {
        val current = snapshot ?: return@AnimatedVisibility
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("orchestration-capsule-strip"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Dynamic group capsules styled identically to Subagent capsules
            current.groups.forEach { groupModel ->
                val groupSelected = groupModel.members.any { it.conversationId == conversationId }
                OrchestrationCapsule(
                    label = "${context.getString(R.string.orchestration_group_label)} · ${groupModel.members.size}",
                    title = groupModel.group.name,
                    status = groupModel.capsuleStatus,
                    icon = Icons.Rounded.Groups,
                    emphasizedError = false,
                    selected = groupSelected,
                    onClick = {
                        sheetState = OrchestrationSheetTarget(
                            initialTab = 0,
                            highlightGroupId = groupModel.group.id,
                        )
                    },
                    modifier = Modifier.testTag("orchestration-group-capsule:${groupModel.group.id}"),
                )
            }

            // Single concise overview / DAG / E-Stop capsule
            val showSummary = current.org.estopped ||
                current.tasks.isNotEmpty() ||
                current.resourceLocks.isNotEmpty() ||
                current.groups.isEmpty()
            if (showSummary) {
                val isEstopped = current.org.estopped
                val orgStatus = when {
                    isEstopped -> "stopped"
                    current.runningAgentCount > 0 -> "running"
                    current.tasks.any { it.status == "FAILED" } -> "failed"
                    current.tasks.isNotEmpty() && current.activeTaskCount == 0 -> "completed"
                    else -> "idle"
                }
                val label = if (isEstopped) {
                    stringResource(R.string.orchestration_estopped_badge)
                } else {
                    stringResource(R.string.settings_orchestration)
                }
                val title = when {
                    isEstopped -> stringResource(R.string.orchestration_estopped_short, current.org.estopEpoch)
                    current.tasks.isNotEmpty() ->
                        "${current.completedTaskCount}/${current.tasks.size} ${context.getString(R.string.orchestration_tasks_short)}"
                    current.resourceLocks.isNotEmpty() ->
                        "${current.resourceLocks.size} ${context.getString(R.string.orchestration_locks_short)}"
                    else -> "${current.agents.size} ${context.getString(R.string.orchestration_agents_short)}"
                }
                OrchestrationCapsule(
                    label = label,
                    title = title,
                    status = orgStatus,
                    icon = if (isEstopped) Icons.Rounded.StopCircle else Icons.Rounded.Hub,
                    emphasizedError = isEstopped,
                    selected = false,
                    onClick = {
                        sheetState = OrchestrationSheetTarget(
                            initialTab = if (current.tasks.isNotEmpty() && current.groups.isEmpty()) 1 else 0,
                            highlightGroupId = null,
                        )
                    },
                    modifier = Modifier.testTag("orchestration-overview-capsule"),
                )
            }

            // Direct 1-tap E-Stop / Resume button right on the chat bar
            if (current.runningAgentCount > 0 || current.org.estopped) {
                val isEstopped = current.org.estopped
                OrchestrationCapsule(
                    label = if (isEstopped) stringResource(R.string.orchestration_estopped_badge) else stringResource(R.string.settings_orchestration),
                    title = if (isEstopped) stringResource(R.string.orchestration_resume) else stringResource(R.string.orchestration_estop),
                    status = if (isEstopped) "stopped" else "failed",
                    icon = if (isEstopped) Icons.Rounded.PlayArrow else Icons.Rounded.StopCircle,
                    emphasizedError = !isEstopped,
                    selected = false,
                    onClick = {
                        val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                        container?.appScope?.launch {
                            if (isEstopped) {
                                container.orchestrationCoordinator.resumeOrg(current.rootConversationId)
                            } else {
                                container.orchestrationCoordinator.triggerEstop(
                                    current.rootConversationId,
                                    reason = "User 1-tap E-Stop from chat bar",
                                )
                            }
                        }
                    },
                    modifier = Modifier.testTag("orchestration-quick-estop-capsule"),
                )
            }
        }

        sheetState?.let { target ->
            ConversationOrchestrationSheet(
                snapshot = current,
                currentConversationId = conversationId,
                initialTab = target.initialTab,
                highlightGroupId = target.highlightGroupId,
                onDismiss = { sheetState = null },
                onSelectAgent = { agentId ->
                    sheetState = null
                    onSelectConversation(agentId)
                },
                onToggleEstop = {
                    val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                    container?.appScope?.launch {
                        if (current.org.estopped) {
                            container.orchestrationCoordinator.resumeOrg(current.rootConversationId)
                        } else {
                            container.orchestrationCoordinator.triggerEstop(
                                current.rootConversationId,
                                reason = "User E-Stop from chat UI",
                            )
                        }
                    }
                },
                onDeleteAgent = { agentId ->
                    val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                    if (agentId == conversationId) {
                        onSelectConversation(current.rootConversationId)
                    }
                    container?.appScope?.launch {
                        runCatching {
                            container.orchestrationCoordinator.deleteAgent(
                                rootConversationId = current.rootConversationId,
                                callerAgentId = current.rootConversationId,
                                targetAgentId = agentId,
                                force = true,
                            )
                        }
                    }
                },
                onDeleteGroup = { groupId ->
                    val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                    val groupMembers = current.groups.firstOrNull { it.group.id == groupId }?.members.orEmpty()
                    if (groupMembers.any { it.conversationId == conversationId }) {
                        onSelectConversation(current.rootConversationId)
                    }
                    container?.appScope?.launch {
                        runCatching {
                            container.orchestrationCoordinator.deleteGroup(
                                rootConversationId = current.rootConversationId,
                                callerAgentId = current.rootConversationId,
                                groupId = groupId,
                                deleteAgents = true,
                                purge = true,
                            )
                        }
                    }
                },
                onDeleteOrg = {
                    val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                    sheetState = null
                    if (conversationId != current.rootConversationId) {
                        onSelectConversation(current.rootConversationId)
                    }
                    container?.appScope?.launch {
                        runCatching {
                            container.orchestrationCoordinator.deleteOrganization(current.rootConversationId)
                        }
                    }
                },
            )
        }
    }
}

private data class OrchestrationSheetTarget(
    val initialTab: Int,
    val highlightGroupId: String?,
)

@Composable
private fun OrchestrationCapsule(
    label: String,
    title: String,
    status: String,
    icon: ImageVector,
    emphasizedError: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor by animateColorAsState(
        targetValue = when {
            emphasizedError -> MaterialTheme.colorScheme.errorContainer
            selected -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        animationSpec = tween(220, easing = LinearEasing),
        label = "orch-capsule-bg:$title",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            emphasizedError -> MaterialTheme.colorScheme.onErrorContainer
            selected -> MaterialTheme.colorScheme.onSecondaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        },
        animationSpec = tween(220, easing = LinearEasing),
        label = "orch-capsule-fg:$title",
    )
    val labelColor by animateColorAsState(
        targetValue = when {
            emphasizedError -> MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
            selected -> MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(220, easing = LinearEasing),
        label = "orch-capsule-lbl:$title",
    )

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        color = containerColor,
        contentColor = contentColor,
        shadowElevation = 4.dp,
        modifier = modifier.height(48.dp).widthIn(min = 112.dp, max = 216.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (status == "running") {
                SubagentStatus(status = status, tag = "orch-status:$title")
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (emphasizedError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
