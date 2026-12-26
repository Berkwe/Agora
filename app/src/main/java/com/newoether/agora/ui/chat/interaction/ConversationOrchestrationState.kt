package com.newoether.agora.ui.chat.interaction

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.newoether.agora.AgoraApplication
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchArtifactEntity
import com.newoether.agora.data.local.OrchEventEntity
import com.newoether.agora.data.local.OrchGroupEntity
import com.newoether.agora.data.local.OrchGroupMemberEntity
import com.newoether.agora.data.local.OrchMessageEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.data.local.OrchResourceLockEntity
import com.newoether.agora.data.local.OrchTaskEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

data class OrchGroupUiModel(
    val group: OrchGroupEntity,
    val members: List<OrchAgentEntity>,
) {
    val runningCount: Int get() = members.count { it.lifecycleState == "RUNNING" }
    val sleepingCount: Int get() = members.count { it.lifecycleState == "SLEEPING" }
    val capsuleStatus: String
        get() = when {
            runningCount > 0 -> "running"
            members.any { it.lifecycleState == "FAILED" } -> "failed"
            members.any { it.lifecycleState == "ESTOPPED" || it.lifecycleState == "STOPPED" } -> "stopped"
            members.isNotEmpty() && members.all { it.lifecycleState == "COMPLETED" } -> "completed"
            else -> "idle"
        }
}

data class ConversationOrchestrationSnapshot(
    val rootConversationId: String,
    val org: OrchOrgEntity,
    val agents: List<OrchAgentEntity>,
    val groups: List<OrchGroupUiModel>,
    val ungroupedAgents: List<OrchAgentEntity>,
    val tasks: List<OrchTaskEntity>,
    val artifacts: List<OrchArtifactEntity>,
    val resourceLocks: List<OrchResourceLockEntity>,
    val recentMessages: List<OrchMessageEntity>,
    val recentEvents: List<OrchEventEntity>,
) {
    val hasVisibleActivity: Boolean
        get() = groups.isNotEmpty() || agents.size > 1 || tasks.isNotEmpty() ||
            artifacts.isNotEmpty() || resourceLocks.isNotEmpty() || org.estopped

    val runningAgentCount: Int get() = agents.count { it.depth > 0 && it.lifecycleState == "RUNNING" }
    val sleepingAgentCount: Int get() = agents.count { it.depth > 0 && it.lifecycleState == "SLEEPING" }
    val activeTaskCount: Int get() = tasks.count { it.status in setOf("PENDING", "CLAIMED", "IN_PROGRESS", "BLOCKED") }
    val completedTaskCount: Int get() = tasks.count { it.status == "COMPLETED" }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeConversationOrchestration(
    conversationId: String?,
    orchDao: OrchestrationDao,
    taskDao: OrchestrationTaskDao,
): Flow<ConversationOrchestrationSnapshot?> {
    if (conversationId.isNullOrBlank()) return flowOf(null)
    return orchDao.observeAgent(conversationId)
        .map { it?.rootConversationId ?: conversationId }
        .distinctUntilChanged()
        .flatMapLatest { rootId ->
            val coreFlow = combine(
                orchDao.observeOrg(rootId),
                orchDao.observeAgents(rootId),
                orchDao.observeGroups(rootId),
                orchDao.observeGroupMembersForOrg(rootId),
                taskDao.observeTasks(rootId),
            ) { org, agents, groups, members, tasks ->
                CoreOrchData(org, agents, groups, members, tasks)
            }
            val telemetryFlow = combine(
                taskDao.observeArtifacts(rootId),
                taskDao.observeResourceLocks(rootId),
                orchDao.observeRecentMessagesForOrg(rootId, limit = 25),
                taskDao.observeRecentEvents(rootId, limit = 25),
            ) { artifacts, locks, messages, events ->
                TelemetryOrchData(artifacts, locks, messages, events)
            }
            combine(coreFlow, telemetryFlow) { core, telemetry ->
                val org = core.org ?: return@combine null
                val agentById = core.agents.associateBy { it.conversationId }
                val memberIdsByGroup = core.members.groupBy({ it.groupId }, { it.agentId })
                val groupModels = core.groups.map { group ->
                    val resolvedMembers = memberIdsByGroup[group.id].orEmpty().mapNotNull { agentById[it] }
                    OrchGroupUiModel(group = group, members = resolvedMembers)
                }
                val groupedAgentIds = core.members.mapTo(mutableSetOf()) { it.agentId }
                val ungrouped = core.agents.filter { it.conversationId !in groupedAgentIds }
                val now = System.currentTimeMillis()
                val activeLocks = telemetry.locks.filter { it.leaseExpiresAt > now }
                ConversationOrchestrationSnapshot(
                    rootConversationId = rootId,
                    org = org,
                    agents = core.agents,
                    groups = groupModels,
                    ungroupedAgents = ungrouped,
                    tasks = core.tasks,
                    artifacts = telemetry.artifacts,
                    resourceLocks = activeLocks,
                    recentMessages = telemetry.messages,
                    recentEvents = telemetry.events,
                ).takeIf { it.hasVisibleActivity }
            }
        }
        .distinctUntilChanged()
}

private data class CoreOrchData(
    val org: OrchOrgEntity?,
    val agents: List<OrchAgentEntity>,
    val groups: List<OrchGroupEntity>,
    val members: List<OrchGroupMemberEntity>,
    val tasks: List<OrchTaskEntity>,
)

private data class TelemetryOrchData(
    val artifacts: List<OrchArtifactEntity>,
    val locks: List<OrchResourceLockEntity>,
    val messages: List<OrchMessageEntity>,
    val events: List<OrchEventEntity>,
)

@Composable
internal fun rememberOrchestrationSnapshot(conversationId: String?): ConversationOrchestrationSnapshot? {
    val context = LocalContext.current
    val container = remember(context) {
        (context.applicationContext as? AgoraApplication)?.requireContainer()
    }
    val flow = remember(conversationId, container) {
        if (container == null) flowOf(null)
        else observeConversationOrchestration(
            conversationId = conversationId,
            orchDao = container.database.orchestrationDao(),
            taskDao = container.database.orchestrationTaskDao(),
        )
    }
    val snapshot by flow.collectAsState(initial = null)
    return snapshot
}
