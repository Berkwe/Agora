package com.newoether.agora.ui.chat.interaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MailOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.newoether.agora.R
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchTaskEntity
import com.newoether.agora.ui.components.OPTION_HIGHLIGHT_SHAPE
import com.newoether.agora.ui.components.SmoothBottomSheet
import com.newoether.agora.ui.components.rememberSmoothBottomSheetState
import com.newoether.agora.ui.components.smoothSheetBottomPadding

@Composable
internal fun ConversationOrchestrationSheet(
    snapshot: ConversationOrchestrationSnapshot,
    currentConversationId: String?,
    initialTab: Int = 0,
    highlightGroupId: String? = null,
    onDismiss: () -> Unit,
    onSelectAgent: (String) -> Unit,
    onToggleEstop: () -> Unit,
    onDeleteAgent: (String) -> Unit = {},
    onDeleteGroup: (String) -> Unit = {},
    onDeleteOrg: () -> Unit = {},
) {
    val sheet = rememberSmoothBottomSheetState()
    val listState = rememberLazyListState()
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab) }
    var confirmDelete by remember { mutableStateOf<Triple<String, String, () -> Unit>?>(null) }
    confirmDelete?.let { (title, message, onConfirm) ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    onConfirm()
                }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    val deleteAgentTitle = stringResource(R.string.orchestration_delete_agent)
    val deleteGroupTitle = stringResource(R.string.orchestration_delete_group)
    val deleteOrgTitle = stringResource(R.string.orchestration_delete_org)
    val deleteOrgMsg = stringResource(R.string.orchestration_delete_org_confirm)
    val agentNameById = remember(snapshot.agents) {
        snapshot.agents.associate { it.conversationId to it.name }
    }

    SmoothBottomSheet(
        state = sheet,
        onDismissRequest = onDismiss,
        contentAtTop = { !listState.canScrollBackward },
        header = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_orchestration),
                            style = MaterialTheme.typography.headlineSmall.copy(
                                fontSize = 22.sp,
                                lineHeight = 28.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = if (snapshot.org.estopped) {
                            stringResource(R.string.orchestration_estopped_short, snapshot.org.estopEpoch)
                        } else {
                            "${snapshot.agents.size} ${stringResource(R.string.orchestration_agents_short)} · " +
                                "${snapshot.groups.size} ${stringResource(R.string.orchestration_groups_short)}"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (snapshot.org.estopped) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    FilledTonalButton(
                        onClick = onToggleEstop,
                        colors = if (snapshot.org.estopped) {
                            ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        } else {
                            ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("orchestration-estop-button"),
                    ) {
                        Icon(
                            imageVector = if (snapshot.org.estopped) Icons.Rounded.PlayArrow else Icons.Rounded.StopCircle,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.size(6.dp))
                        Text(
                            text = if (snapshot.org.estopped) {
                                stringResource(R.string.orchestration_resume)
                            } else {
                                stringResource(R.string.orchestration_estop)
                            },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    IconButton(
                        onClick = { confirmDelete = Triple(deleteOrgTitle, deleteOrgMsg, onDeleteOrg) },
                        modifier = Modifier.testTag("orchestration-delete-org-button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = deleteOrgTitle,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        label = { Text(stringResource(R.string.orchestration_tab_groups), maxLines = 1) },
                    )
                    FilterChip(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        label = { Text(stringResource(R.string.orchestration_tab_tasks), maxLines = 1) },
                    )
                    FilterChip(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        label = { Text(stringResource(R.string.orchestration_tab_activity), maxLines = 1) },
                    )
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 24.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .testTag("orchestration-sheet-list"),
            contentPadding = PaddingValues(
                top = 8.dp,
                bottom = smoothSheetBottomPadding(),
            ),
        ) {
            when (selectedTab) {
                0 -> {
                    snapshot.groups.forEach { groupModel ->
                        item(key = "group-hdr:${groupModel.group.id}") {
                            val grpMsg = stringResource(R.string.orchestration_delete_group_confirm, groupModel.group.name)
                            SheetSectionLabel(
                                icon = Icons.Rounded.Groups,
                                title = groupModel.group.name,
                                trailing = groupModel.members.size.toString(),
                                highlighted = groupModel.group.id == highlightGroupId,
                                onDelete = {
                                    confirmDelete = Triple(deleteGroupTitle, grpMsg) { onDeleteGroup(groupModel.group.id) }
                                },
                            )
                        }
                        items(
                            items = groupModel.members,
                            key = { "grp:${groupModel.group.id}:${it.conversationId}" },
                        ) { member ->
                            val agMsg = stringResource(R.string.orchestration_delete_agent_confirm, member.name)
                            OrchAgentListRow(
                                agent = member,
                                selected = member.conversationId == currentConversationId,
                                isLead = groupModel.group.leadAgentId == member.conversationId,
                                onClick = { onSelectAgent(member.conversationId) },
                                onDelete = if (member.depth > 0) ({
                                    confirmDelete = Triple(deleteAgentTitle, agMsg) { onDeleteAgent(member.conversationId) }
                                }) else null,
                            )
                        }
                    }

                    if (snapshot.ungroupedAgents.isNotEmpty()) {
                        item(key = "ungrouped-hdr") {
                            SheetSectionLabel(
                                icon = Icons.Rounded.AccountTree,
                                title = stringResource(R.string.orchestration_ungrouped_agents),
                                trailing = snapshot.ungroupedAgents.size.toString(),
                            )
                        }
                        items(snapshot.ungroupedAgents, key = { "agent:${it.conversationId}" }) { agent ->
                            val agMsg = stringResource(R.string.orchestration_delete_agent_confirm, agent.name)
                            OrchAgentListRow(
                                agent = agent,
                                selected = agent.conversationId == currentConversationId,
                                isLead = agent.depth == 0,
                                onClick = { onSelectAgent(agent.conversationId) },
                                onDelete = if (agent.depth > 0) ({
                                    confirmDelete = Triple(deleteAgentTitle, agMsg) { onDeleteAgent(agent.conversationId) }
                                }) else null,
                            )
                        }
                    }
                }

                1 -> {
                    if (snapshot.tasks.isEmpty()) {
                        item(key = "no-tasks") {
                            SheetEmptyHint(stringResource(R.string.orchestration_no_tasks))
                        }
                    } else {
                        items(snapshot.tasks, key = { "task:${it.id}" }) { task ->
                            OrchTaskListRow(
                                task = task,
                                ownerName = task.assigneeAgentId?.let { agentNameById[it] ?: it.take(8) },
                            )
                        }
                    }
                }

                2 -> {
                    if (snapshot.resourceLocks.isNotEmpty()) {
                        item(key = "locks-hdr") {
                            SheetSectionLabel(Icons.Rounded.Lock, stringResource(R.string.orchestration_locks_title))
                        }
                        items(snapshot.resourceLocks, key = { "lock:${it.id}" }) { lock ->
                            val owner = agentNameById[lock.ownerAgentId] ?: lock.ownerAgentId.take(8)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (lock.mode == "WRITE") {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                ) {
                                    Text(
                                        text = lock.mode,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = lock.resourcePath,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = owner,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    if (snapshot.artifacts.isNotEmpty()) {
                        item(key = "artifacts-hdr") {
                            SheetSectionLabel(Icons.Rounded.Description, stringResource(R.string.orchestration_artifacts_title))
                        }
                        items(snapshot.artifacts, key = { "art:${it.artifactKey}" }) { art ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = art.artifactKey,
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "v${art.version}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (art.summary.isNotBlank()) {
                                    Text(
                                        text = art.summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    if (snapshot.recentMessages.isNotEmpty()) {
                        item(key = "mail-hdr") {
                            SheetSectionLabel(Icons.Rounded.MailOutline, stringResource(R.string.orchestration_mail_title))
                        }
                        items(snapshot.recentMessages.take(12), key = { "msg:${it.id}" }) { msg ->
                            val from = agentNameById[msg.fromAgentId] ?: msg.fromAgentId.take(8)
                            val to = agentNameById[msg.toAgentId] ?: msg.toAgentId.take(8)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = "$from → $to",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = msg.deliveryState,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = msg.body,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    if (snapshot.resourceLocks.isEmpty() && snapshot.artifacts.isEmpty() && snapshot.recentMessages.isEmpty()) {
                        item(key = "no-activity") {
                            SheetEmptyHint(stringResource(R.string.orchestration_no_activity))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrchAgentListRow(
    agent: OrchAgentEntity,
    selected: Boolean,
    isLead: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val mappedStatus = when (agent.lifecycleState) {
        "RUNNING" -> "running"
        "COMPLETED" -> "completed"
        "FAILED" -> "failed"
        "STOPPED", "ESTOPPED" -> "stopped"
        else -> "idle"
    }
    Surface(
        onClick = onClick,
        shape = OPTION_HIGHLIGHT_SHAPE,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(
                start = (12 + agent.depth.coerceAtMost(3) * 10).dp,
                end = 12.dp,
                top = 12.dp,
                bottom = 12.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SubagentStatus(mappedStatus, "orch-sheet-agent-status:${agent.conversationId}")
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = agent.name,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 16.sp,
                            lineHeight = 22.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isLead) {
                        Text(
                            text = if (agent.depth == 0) "ROOT" else "LEAD",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Text(
                    text = "${agent.role} · ${agent.lifecycleState.lowercase()}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (agent.turnsUsed > 0) {
                Text(
                    text = if (agent.maxTurns > 0) "${agent.turnsUsed}/${agent.maxTurns}" else "${agent.turnsUsed}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onDelete != null) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.orchestration_delete_agent),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun OrchTaskListRow(
    task: OrchTaskEntity,
    ownerName: String?,
) {
    val icon = when (task.status) {
        "COMPLETED" -> Icons.Rounded.CheckCircle
        "FAILED", "CANCELLED" -> Icons.Rounded.ErrorOutline
        "CLAIMED", "IN_PROGRESS" -> Icons.Rounded.AccountTree
        else -> Icons.Rounded.Schedule
    }
    val tint = when (task.status) {
        "COMPLETED" -> MaterialTheme.colorScheme.primary
        "FAILED", "CANCELLED" -> MaterialTheme.colorScheme.error
        "CLAIMED", "IN_PROGRESS" -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = task.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append(task.status)
                if (!ownerName.isNullOrBlank()) append(" · $ownerName")
                if (!task.resultArtifactKey.isNullOrBlank()) append(" · ${task.resultArtifactKey}")
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val detail = task.resultSummary?.takeIf(String::isNotBlank)
                ?: task.errorText?.takeIf(String::isNotBlank)
            if (detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (task.status == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SheetSectionLabel(
    icon: ImageVector,
    title: String,
    trailing: String? = null,
    highlighted: Boolean = false,
    onDelete: (() -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SheetEmptyHint(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
    )
}
