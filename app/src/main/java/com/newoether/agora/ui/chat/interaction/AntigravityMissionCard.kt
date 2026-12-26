package com.newoether.agora.ui.chat.interaction

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.newoether.agora.AgoraApplication
import com.newoether.agora.R
import kotlinx.coroutines.launch
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchTaskEntity
import com.newoether.agora.model.ConversationTodoItem
import com.newoether.agora.model.PlanGoal
import com.newoether.agora.model.SubagentSummary

internal enum class AntigravityStepStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    FAILED,
}

internal data class AntigravityStep(
    val id: String,
    val title: String,
    val status: AntigravityStepStatus,
    val assigneeName: String? = null,
)

internal data class AntigravityMissionState(
    val goalTitle: String?,
    val steps: List<AntigravityStep>,
    val runningAgentCount: Int,
    val totalWorkerCount: Int,
) {
    val completedCount: Int get() = steps.count { it.status == AntigravityStepStatus.COMPLETED }
    val totalCount: Int get() = steps.size
    val hasFailure: Boolean get() = steps.any { it.status == AntigravityStepStatus.FAILED }
    val hasInProgress: Boolean get() = steps.any { it.status == AntigravityStepStatus.IN_PROGRESS } || runningAgentCount > 0
    val allCompleted: Boolean get() = totalCount > 0 && completedCount == totalCount && !hasInProgress && !hasFailure
    val progressFraction: Float get() = if (totalCount == 0) 0f else completedCount.toFloat() / totalCount.toFloat()
    val activeFocusTitle: String?
        get() = steps.firstOrNull { it.status == AntigravityStepStatus.IN_PROGRESS }?.title
            ?: goalTitle
            ?: steps.firstOrNull { it.status == AntigravityStepStatus.PENDING }?.title
    val hasVisibleContent: Boolean get() = goalTitle != null || steps.isNotEmpty() || totalWorkerCount > 0
}

internal fun buildAntigravityMissionState(
    goal: PlanGoal?,
    todos: List<ConversationTodoItem>,
    orchTasks: List<OrchTaskEntity>,
    orchAgents: List<OrchAgentEntity>,
    classicSubagents: List<SubagentSummary>,
): AntigravityMissionState {
    val agentNames = orchAgents.associate { it.conversationId to it.name }
    val steps = mutableListOf<AntigravityStep>()
    val seenTitles = mutableSetOf<String>()

    todos.forEachIndexed { index, item ->
        val normalized = item.content.trim().lowercase()
        if (normalized.isNotEmpty() && seenTitles.add(normalized)) {
            val status = when (item.status.lowercase()) {
                "completed", "done" -> AntigravityStepStatus.COMPLETED
                "in_progress", "running" -> AntigravityStepStatus.IN_PROGRESS
                "failed", "error" -> AntigravityStepStatus.FAILED
                else -> AntigravityStepStatus.PENDING
            }
            steps += AntigravityStep(
                id = "todo-$index",
                title = item.content.trim(),
                status = status,
            )
        }
    }

    orchTasks.forEach { task ->
        val normalized = task.title.trim().lowercase()
        if (normalized.isNotEmpty() && seenTitles.add(normalized)) {
            val status = when (task.status.uppercase()) {
                "COMPLETED" -> AntigravityStepStatus.COMPLETED
                "IN_PROGRESS", "CLAIMED" -> AntigravityStepStatus.IN_PROGRESS
                "FAILED", "BLOCKED", "CANCELLED" -> AntigravityStepStatus.FAILED
                else -> AntigravityStepStatus.PENDING
            }
            steps += AntigravityStep(
                id = "task-${task.id}",
                title = task.title.trim(),
                status = status,
                assigneeName = task.assigneeAgentId?.let(agentNames::get),
            )
        }
    }

    val orchWorkers = orchAgents.filter { it.depth > 0 }
    val runningOrch = orchWorkers.count { it.lifecycleState == "RUNNING" }
    val runningClassic = classicSubagents.count { it.status == "running" }
    return AntigravityMissionState(
        goalTitle = goal?.objective?.trim()?.takeIf(String::isNotEmpty),
        steps = steps,
        runningAgentCount = runningOrch + runningClassic,
        totalWorkerCount = orchWorkers.size + classicSubagents.size,
    )
}

@Composable
internal fun AntigravityMissionCard(
    conversationId: String?,
    mission: AntigravityMissionState,
    orchSnapshot: ConversationOrchestrationSnapshot?,
    onSelectConversation: (String) -> Unit,
    onHeightChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(conversationId) { mutableStateOf(true) }
    var sheetState by remember(orchSnapshot?.rootConversationId) {
        mutableStateOf<OrchestrationSheetTarget?>(null)
    }

    val targetProgress by animateFloatAsState(
        targetValue = mission.progressFraction,
        animationSpec = tween(durationMillis = 360),
        label = "antigravityMissionProgress",
    )

    AnimatedVisibility(
        visible = mission.hasVisibleContent,
        enter = fadeIn(tween(200)) + expandVertically(tween(220)),
        exit = fadeOut(tween(150)) + shrinkVertically(tween(180)),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .onSizeChanged { onHeightChanged(it.height.toFloat()) },
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(tween(220))
                .testTag("antigravity-mission-card"),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header row: status icon, mission/focus title, progress pill, agents chip, expand chevron
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MissionLeadingStatusIcon(mission)

                    Column(modifier = Modifier.weight(1f)) {
                        val headerTitle = if (expanded) {
                            mission.goalTitle ?: stringResource(R.string.antigravity_mission_plan)
                        } else {
                            mission.activeFocusTitle
                                ?: mission.goalTitle
                                ?: stringResource(R.string.antigravity_mission_plan)
                        }
                        Text(
                            text = headerTitle,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (mission.totalCount > 0) {
                            val subtitle = if (mission.allCompleted) {
                                stringResource(R.string.antigravity_all_steps_done)
                            } else {
                                stringResource(R.string.antigravity_steps_progress, mission.completedCount, mission.totalCount)
                            }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (mission.allCompleted) {
                                    Color(0xFF2E7D32)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (orchSnapshot != null && mission.totalWorkerCount > 0) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (mission.runningAgentCount > 0) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { sheetState = OrchestrationSheetTarget(initialTab = 0) }
                                .testTag("antigravity-agents-chip"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Hub,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp),
                                    tint = if (mission.runningAgentCount > 0) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                                Text(
                                    text = if (mission.runningAgentCount > 0) {
                                        stringResource(R.string.antigravity_active_agents, mission.runningAgentCount)
                                    } else {
                                        "${mission.totalWorkerCount}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = if (mission.runningAgentCount > 0) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }

                    if (mission.steps.isNotEmpty()) {
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (mission.totalCount > 0) {
                    LinearProgressIndicator(
                        progress = { targetProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp)
                            .height(2.5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = if (mission.allCompleted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        strokeCap = StrokeCap.Round,
                    )
                }

                AnimatedVisibility(
                    visible = expanded && mission.steps.isNotEmpty(),
                    enter = fadeIn(tween(180)) + expandVertically(tween(200)),
                    exit = fadeOut(tween(140)) + shrinkVertically(tween(160)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 196.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        mission.steps.forEach { step ->
                            AntigravityStepRow(step = step)
                        }
                    }
                }
            }
        }
    }

    val context = LocalContext.current
    sheetState?.let { target ->
        orchSnapshot?.let { current ->
            ConversationOrchestrationSheet(
                snapshot = current,
                currentConversationId = conversationId,
                initialTab = target.initialTab,
                highlightGroupId = target.highlightGroupId,
                onDismiss = { sheetState = null },
                onSelectAgent = { id ->
                    sheetState = null
                    onSelectConversation(id)
                },
                onToggleEstop = {
                    val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                    container?.appScope?.launch {
                        if (current.org.estopped) {
                            container.orchestrationCoordinator.resumeOrg(current.rootConversationId)
                        } else {
                            container.orchestrationCoordinator.triggerEstop(
                                current.rootConversationId,
                                reason = "User E-Stop from Antigravity mission card",
                            )
                        }
                    }
                },
                onDeleteAgent = { agentId ->
                    val container = (context.applicationContext as? AgoraApplication)?.requireContainer()
                    if (agentId == conversationId) onSelectConversation(current.rootConversationId)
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

@Composable
private fun MissionLeadingStatusIcon(mission: AntigravityMissionState) {
    Box(
        modifier = Modifier.size(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            mission.hasFailure -> Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.error,
            )
            mission.allCompleted -> Icon(
                imageVector = Icons.Rounded.TaskAlt,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = Color(0xFF2E7D32),
            )
            mission.hasInProgress -> CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            else -> Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun AntigravityStepRow(step: AntigravityStep) {
    val isActive = step.status == AntigravityStepStatus.IN_PROGRESS
    val isDone = step.status == AntigravityStepStatus.COMPLETED
    val containerColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.32f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(220),
        label = "stepRowBg",
    )
    val textColor by animateColorAsState(
        targetValue = when (step.status) {
            AntigravityStepStatus.COMPLETED -> MaterialTheme.colorScheme.onSurfaceVariant
            AntigravityStepStatus.IN_PROGRESS -> MaterialTheme.colorScheme.onSurface
            AntigravityStepStatus.FAILED -> MaterialTheme.colorScheme.error
            AntigravityStepStatus.PENDING -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
        },
        animationSpec = tween(220),
        label = "stepRowText",
    )

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnimatedContent(
                targetState = step.status,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                label = "stepIconTransition",
            ) { status ->
                Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                    when (status) {
                        AntigravityStepStatus.COMPLETED -> Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = Color(0xFF2E7D32),
                        )
                        AntigravityStepStatus.IN_PROGRESS -> CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 1.8.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        AntigravityStepStatus.FAILED -> Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.error,
                        )
                        AntigravityStepStatus.PENDING -> Icon(
                            imageVector = Icons.Rounded.RadioButtonUnchecked,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }

            Text(
                text = step.title,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                color = textColor,
                textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            step.assigneeName?.takeIf(String::isNotBlank)?.let { assignee ->
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = assignee,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}
