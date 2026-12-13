package com.newoether.agora.orchestration

import com.newoether.agora.data.local.ChatDao
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchGroupEntity
import com.newoether.agora.data.local.OrchGroupMemberEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.data.repository.ConversationRepository
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.model.MessageSegment
import com.newoether.agora.model.MessageStatus
import kotlinx.serialization.json.Json
import com.newoether.agora.viewmodel.ConversationStateRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID

data class AgentDeleteResult(
    val agentId: String,
    val removedFromGroups: Int,
    val releasedTasks: Int,
    val deletedMessages: Int,
    val deletedSubscriptions: Int,
)

data class OrgDeleteResult(
    val rootConversationId: String,
    val deletedAgents: Int,
    val deletedGroups: Int,
    val deletedTasks: Int,
    val deletedArtifacts: Int,
    val deletedMessages: Int,
    val deletedSubscriptions: Int,
)

/**
 * Extracted lifecycle, deletion, communication ACL, and token accounting helpers so
 * [OrchestrationCoordinator] stays concise and below the 800-line file-size cap.
 */
internal class OrchestrationLifecycleHelper(
    private val orchDao: OrchestrationDao,
    private val taskDao: OrchestrationTaskDao,
    private val chatDao: ChatDao,
    private val conversations: ConversationRepository?,
    private val registry: ConversationStateRegistry,
    private val agentControlStore: AgentControlConfigStore,
    private val resourceLocks: OrchestrationResourceLockManager,
    private val taskGraph: OrchestrationTaskGraph,
    private val eventBus: OrchestrationEventBus,
    private val stopAgent: suspend (String) -> Unit,
    private val bumpGeneration: (String) -> Unit = {},
    private val clock: () -> Long,
) {
    suspend fun isDescendantOrSelf(callerId: String, targetId: String): Boolean {
        if (callerId == targetId) return true
        val caller = orchDao.getAgent(callerId) ?: return false
        if (caller.depth == 0) return true
        var cursor = orchDao.getAgent(targetId)?.parentConversationId
        var guard = 0
        while (cursor != null && guard++ < 16) {
            if (cursor == callerId) return true
            cursor = orchDao.getAgent(cursor)?.parentConversationId
        }
        return false
    }

    suspend fun canCommunicate(fromAgentId: String, toAgentId: String): Boolean {
        if (fromAgentId == toAgentId) return true
        val sender = orchDao.getAgent(fromAgentId) ?: return true
        val target = orchDao.getAgent(toAgentId) ?: return true
        // Root supervisor can always send to and receive from any agent in its org.
        if (sender.depth == 0 || target.depth == 0) return true

        val senderPolicy = agentControlStore.get(fromAgentId)?.commPolicy
        if (senderPolicy != null && !checkPolicy(sender, target, senderPolicy)) return false
        val targetPolicy = agentControlStore.get(toAgentId)?.commPolicy
        if (targetPolicy != null && toAgentId in targetPolicy.blockedPeers) return false
        if (targetPolicy != null && fromAgentId in targetPolicy.blockedPeers) return false
        return true
    }

    private suspend fun checkPolicy(
        sender: OrchAgentEntity,
        target: OrchAgentEntity,
        policy: AgentCommPolicy,
    ): Boolean {
        if (target.conversationId in policy.blockedPeers) return false
        if (policy.allowedPeers.isNotEmpty() && target.conversationId in policy.allowedPeers) return true
        return when (policy.mode) {
            AgentCommPolicyMode.ALL -> true
            AgentCommPolicyMode.NONE -> false
            AgentCommPolicyMode.PARENT_ONLY ->
                target.conversationId == sender.parentConversationId || target.depth == 0
            AgentCommPolicyMode.SAME_GROUP_ONLY -> {
                val senderGroups = orchDao.listAgentGroupIds(sender.conversationId).toSet()
                if (senderGroups.isEmpty()) false
                else orchDao.listAgentGroupIds(target.conversationId).any { it in senderGroups }
            }
        }
    }

    suspend fun deleteAgent(
        rootConversationId: String,
        callerAgentId: String,
        targetAgentId: String,
        force: Boolean = false,
    ): AgentDeleteResult {
        val target = checkNotNull(orchDao.getAgent(targetAgentId)) { "Agent '$targetAgentId' not found" }
        check(target.rootConversationId == rootConversationId) { "Cross-organization delete denied" }
        check(target.depth > 0) { "Cannot delete the Root agent" }
        check(isDescendantOrSelf(callerAgentId, targetAgentId) && callerAgentId != targetAgentId) {
            "Authorization denied: caller '$callerAgentId' cannot delete '${target.name}'"
        }

        val liveRunning = registry.get(targetAgentId)?.generating?.value == true
        if (!force) {
            check(!liveRunning && target.lifecycleState != OrchAgentLifecycleState.RUNNING.name) {
                "Agent '${target.name}' is currently RUNNING; cancel it first or pass force=true"
            }
            val undelivered = orchDao.countUndeliveredMessages(targetAgentId)
            check(undelivered == 0) {
                "Agent '${target.name}' has $undelivered undelivered/unacked messages; inspect/read first or pass force=true"
            }
        } else if (liveRunning || target.lifecycleState == OrchAgentLifecycleState.RUNNING.name) {
            stopAgent(targetAgentId)
        }

        val releasedTasks = taskGraph.releaseAllAgentTasks(
            rootConversationId = rootConversationId,
            agentId = targetAgentId,
            reason = "Agent '${target.name}' deleted",
        )
        resourceLocks.releaseAllForAgent(targetAgentId)
        val removedFromGroups = orchDao.deleteAgentGroupMemberships(targetAgentId)
        val deletedSubs = taskDao.deleteSubscriptionsByAgents(rootConversationId, listOf(targetAgentId))
        val deletedMsgs = orchDao.deleteMessagesByAgents(rootConversationId, listOf(targetAgentId))
        orchDao.deleteNonRootAgent(targetAgentId)
        agentControlStore.remove(targetAgentId)
        conversations?.deleteConversation(targetAgentId)
            ?: chatDao.deleteConversation(targetAgentId)

        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.AGENT_TERMINAL,
            actorAgentId = callerAgentId,
            targetAgentId = targetAgentId,
            payloadJson = """{"state":"DELETED","force":$force}""",
        )
        return AgentDeleteResult(
            agentId = targetAgentId,
            removedFromGroups = removedFromGroups,
            releasedTasks = releasedTasks,
            deletedMessages = deletedMsgs,
            deletedSubscriptions = deletedSubs,
        )
    }

    suspend fun deleteOrganization(rootConversationId: String): OrgDeleteResult {
        val workers = orchDao.listAgents(rootConversationId).filter { it.depth > 0 }
        // Stop all workers in parallel first so none can race with cleanup.
        coroutineScope {
            workers.map { w ->
                async {
                    runCatching { resourceLocks.releaseAllForAgent(w.conversationId) }
                    runCatching { stopAgent(w.conversationId) }
                }
            }.awaitAll()
        }
        val deletedSubs = taskDao.deleteAllSubscriptionsForOrg(rootConversationId)
        taskDao.deleteAllResourceLocksForOrg(rootConversationId)
        val deletedTasks = taskDao.deleteAllTasksForOrg(rootConversationId)
        val deletedArtifacts = taskDao.deleteAllArtifactsForOrg(rootConversationId)
        taskDao.deleteAllEventsForOrg(rootConversationId)
        val deletedMsgs = orchDao.deleteAllMessagesForOrg(rootConversationId)
        orchDao.deleteAllGroupMembersForOrg(rootConversationId)
        val deletedGroups = orchDao.deleteAllGroupsForOrg(rootConversationId)
        orchDao.deleteAllAgentsForOrg(rootConversationId)
        orchDao.deleteOrg(rootConversationId)
        workers.forEach { w ->
            agentControlStore.remove(w.conversationId)
            runCatching {
                conversations?.deleteConversation(w.conversationId)
                    ?: chatDao.deleteConversation(w.conversationId)
            }
        }
        return OrgDeleteResult(
            rootConversationId = rootConversationId,
            deletedAgents = workers.size,
            deletedGroups = deletedGroups,
            deletedTasks = deletedTasks,
            deletedArtifacts = deletedArtifacts,
            deletedMessages = deletedMsgs,
            deletedSubscriptions = deletedSubs,
        )
    }

    suspend fun estimateTurnTokens(agentId: String, inputText: String): Long {
        val lastModelChars = runCatching {
            chatDao.getLastMessageForConversation(agentId)?.let { msg ->
                msg.text.length + (msg.thoughts?.length ?: 0)
            } ?: 0
        }.getOrDefault(0)
        val totalChars = inputText.length + lastModelChars
        return ((totalChars + 3) / 4).toLong().coerceAtLeast(1L)
    }

    data class AgentLastToolActivity(
        val toolName: String? = null,
        val toolState: String? = null,
        val toolAt: Long? = null,
        val toolResult: String? = null,
    )

    private val segmentJson = Json { ignoreUnknownKeys = true }

    suspend fun resolveAgentError(agent: OrchAgentEntity): Pair<String?, String?> {
        val control = agentControlStore.get(agent.conversationId)
        var errText = control?.lastErrorText
        var errCode = control?.lastErrorCode
        if (errText.isNullOrBlank() && agent.lifecycleState == OrchAgentLifecycleState.FAILED.name) {
            errText = agent.sleepReason?.takeIf(String::isNotBlank)
        }
        if ((errText.isNullOrBlank() || errCode.isNullOrBlank()) &&
            agent.lifecycleState == OrchAgentLifecycleState.FAILED.name
        ) {
            val lastMsg = runCatching { chatDao.getLastMessageForConversation(agent.conversationId) }.getOrNull()
            if (lastMsg != null) {
                val segs = lastMsg.toolCallJson?.let { raw ->
                    runCatching { segmentJson.decodeFromString<List<MessageSegment>>(raw) }.getOrNull()
                }.orEmpty()
                val errSeg = segs.lastOrNull { it.type == "error" || !it.errorCode.isNullOrBlank() }
                if (errCode.isNullOrBlank()) errCode = errSeg?.errorCode
                if (errText.isNullOrBlank()) {
                    errText = errSeg?.content?.takeIf(String::isNotBlank)?.take(400)
                        ?: if (lastMsg.status == MessageStatus.ERROR) lastMsg.text.takeIf(String::isNotBlank)?.take(400) else null
                }
            }
        }
        return errText to errCode
    }

    suspend fun resolveLastToolActivity(agentId: String): AgentLastToolActivity {
        val liveMsg = registry.get(agentId)?.streamingMessage?.value
        val liveTool = liveMsg?.segments?.lastOrNull { it.type == "tool" }
        if (liveTool != null) {
            val res = liveTool.toolResult?.takeIf(String::isNotBlank)?.let {
                OrchestrationPolicy.redactSensitive(it).text.take(300)
            }
            return AgentLastToolActivity(
                toolName = liveTool.toolName,
                toolState = liveTool.toolState,
                toolAt = liveMsg.timestamp,
                toolResult = res,
            )
        }
        val lastMsg = runCatching { chatDao.getLastMessageForConversation(agentId) }.getOrNull() ?: return AgentLastToolActivity()
        val segs = lastMsg.toolCallJson?.let { raw ->
            runCatching { segmentJson.decodeFromString<List<MessageSegment>>(raw) }.getOrNull()
        }.orEmpty()
        val tool = segs.lastOrNull { it.type == "tool" } ?: return AgentLastToolActivity()
        val res = tool.toolResult?.takeIf(String::isNotBlank)?.let {
            OrchestrationPolicy.redactSensitive(it).text.take(300)
        }
        return AgentLastToolActivity(
            toolName = tool.toolName,
            toolState = tool.toolState,
            toolAt = lastMsg.timestamp,
            toolResult = res,
        )
    }

    suspend fun saveAutoResultArtifact(rootId: String, agentId: String, artifactKey: String) {
        val lastMsg = runCatching { chatDao.getLastMessageForConversation(agentId) }.getOrNull() ?: return
        val content = lastMsg.text.trim()
        if (content.isEmpty()) return
        runCatching {
            taskGraph.putArtifact(
                rootConversationId = rootId,
                authorAgentId = agentId,
                key = artifactKey,
                content = content,
                summary = "Auto-saved turn result",
            )
        }
    }

    suspend fun purgeOrphanedMessages(rootConversationId: String): Int =
        orchDao.deleteOrphanedMessages(rootConversationId)

    suspend fun deleteGroup(
        rootConversationId: String,
        callerAgentId: String,
        groupId: String,
        deleteAgents: Boolean = false,
        purge: Boolean = deleteAgents,
        dryRun: Boolean = false,
        purgeOrphaned: Boolean = false,
    ): OrchestrationCoordinator.DeletedGroupResult {
        val caller = checkNotNull(orchDao.getAgent(callerAgentId)) { "Unknown caller agent '$callerAgentId'" }
        val group = orchDao.getGroup(groupId)
            ?: if (dryRun) return OrchestrationCoordinator.DeletedGroupResult(groupId = groupId, deleted = false, dryRun = true)
            else error("Group '$groupId' not found")
        check(group.rootConversationId == rootConversationId && caller.rootConversationId == rootConversationId) {
            "Cross-organization group deletion denied"
        }
        check(caller.depth == 0 || caller.canSpawn || group.leadAgentId == callerAgentId) {
            "Caller '${caller.name}' is not authorized to delete group '${group.name}'"
        }
        val memberIds = orchDao.listGroupMemberIds(groupId)
        val nonRootMemberIds = memberIds.filter { id -> (orchDao.getAgent(id)?.depth ?: 0) > 0 }
        if (dryRun) {
            val wouldDeleteAgents = if (deleteAgents) nonRootMemberIds else emptyList()
            var tasks = 0; var artifacts = 0; var subs = 0; var msgs = 0
            if (purge) {
                tasks += taskDao.countTasksByGroup(rootConversationId, groupId)
                artifacts += taskDao.countArtifactsByGroup(rootConversationId, groupId)
                subs += taskDao.countSubscriptionsByGroup(rootConversationId, groupId)
                msgs += orchDao.countMessagesByGroup(rootConversationId, groupId)
                if (wouldDeleteAgents.isNotEmpty()) {
                    tasks += taskDao.countTasksByAgents(rootConversationId, wouldDeleteAgents)
                    artifacts += taskDao.countArtifactsByAuthors(rootConversationId, wouldDeleteAgents)
                    subs += taskDao.countSubscriptionsByAgents(rootConversationId, wouldDeleteAgents)
                    msgs += orchDao.countMessagesByAgents(rootConversationId, wouldDeleteAgents)
                }
            }
            return OrchestrationCoordinator.DeletedGroupResult(
                groupId = groupId,
                deleted = false,
                dryRun = true,
                deletedAgentIds = wouldDeleteAgents,
                deletedTasks = tasks,
                deletedArtifacts = artifacts,
                deletedSubscriptions = subs,
                deletedMessages = msgs,
            )
        }
        orchDao.deleteGroupMembers(groupId)
        val deleted = orchDao.deleteGroup(groupId, rootConversationId) > 0
        val deletedAgents = mutableListOf<String>()
        if (deleteAgents) {
            coroutineScope {
                nonRootMemberIds.map { id -> async { runCatching { stopAgent(id) } } }.awaitAll()
            }
            for (memberId in nonRootMemberIds) {
                taskGraph.releaseAllAgentTasks(rootConversationId, memberId, "Group '${group.name}' deleted")
                resourceLocks.releaseAllForAgent(memberId)
                orchDao.deleteAgentGroupMemberships(memberId)
                if (orchDao.deleteNonRootAgent(memberId) > 0) {
                    agentControlStore.remove(memberId)
                    runCatching {
                        conversations?.deleteConversation(memberId) ?: chatDao.deleteConversation(memberId)
                    }
                    deletedAgents += memberId
                }
            }
        }
        var deletedTasks = 0; var deletedArtifacts = 0; var deletedSubs = 0; var deletedMsgs = 0
        if (purge) {
            deletedTasks += taskDao.deleteTasksByGroup(rootConversationId, groupId)
            deletedArtifacts += taskDao.deleteArtifactsByGroup(rootConversationId, groupId)
            deletedSubs += taskDao.deleteSubscriptionsByGroup(rootConversationId, groupId)
            deletedMsgs += orchDao.deleteMessagesByGroup(rootConversationId, groupId)
            if (deletedAgents.isNotEmpty()) {
                deletedTasks += taskDao.deleteTasksByAgents(rootConversationId, deletedAgents)
                deletedArtifacts += taskDao.deleteArtifactsByAuthors(rootConversationId, deletedAgents)
                deletedSubs += taskDao.deleteSubscriptionsByAgents(rootConversationId, deletedAgents)
                deletedMsgs += orchDao.deleteMessagesByAgents(rootConversationId, deletedAgents)
            }
        }
        if (purgeOrphaned) {
            deletedMsgs += orchDao.deleteOrphanedMessages(rootConversationId)
        }
        return OrchestrationCoordinator.DeletedGroupResult(
            groupId = groupId,
            deleted = deleted,
            dryRun = false,
            deletedAgentIds = deletedAgents,
            deletedTasks = deletedTasks,
            deletedArtifacts = deletedArtifacts,
            deletedSubscriptions = deletedSubs,
            deletedMessages = deletedMsgs,
        )
    }

    suspend fun createGroup(
        rootConversationId: String,
        actorAgentId: String,
        name: String,
        description: String = "",
        leadAgentId: String? = null,
        budgetTokens: Long = 0L,
        initialMemberIds: List<String> = emptyList(),
    ): OrchGroupEntity {
        require(name.isNotBlank()) { "Group name is required" }
        val group = OrchGroupEntity(
            id = UUID.randomUUID().toString(),
            rootConversationId = rootConversationId,
            name = name.trim(),
            description = description.trim(),
            leadAgentId = leadAgentId?.takeIf(String::isNotBlank),
            budgetTokens = budgetTokens.coerceAtLeast(0L),
            createdAt = clock(),
        )
        orchDao.insertGroup(group)
        val members = (initialMemberIds + listOfNotNull(leadAgentId)).distinct()
        for (memberId in members) {
            val agent = checkNotNull(orchDao.getAgent(memberId)) { "Member agent '$memberId' not found" }
            check(agent.rootConversationId == rootConversationId) { "Member belongs to another organization" }
            orchDao.upsertGroupMember(
                OrchGroupMemberEntity(
                    groupId = group.id,
                    agentId = memberId,
                    rootConversationId = rootConversationId,
                    memberRole = if (memberId == leadAgentId) "lead" else "member",
                    joinedAt = clock(),
                ),
            )
        }
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.GROUP_UPDATED,
            actorAgentId = actorAgentId,
            groupId = group.id,
            payloadJson = """{"action":"created","name":"${group.name}"}""",
        )
        return group
    }

    suspend fun addGroupMember(
        rootConversationId: String,
        actorAgentId: String,
        groupId: String,
        agentId: String,
        memberRole: String = "member",
    ) {
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId) { "Group belongs to another organization" }
        val agent = checkNotNull(orchDao.getAgent(agentId)) { "Agent '$agentId' not found" }
        check(agent.rootConversationId == rootConversationId) { "Agent belongs to another organization" }
        orchDao.upsertGroupMember(
            OrchGroupMemberEntity(
                groupId = groupId,
                agentId = agentId,
                rootConversationId = rootConversationId,
                memberRole = memberRole,
                joinedAt = clock(),
            ),
        )
        if (memberRole == "lead") orchDao.updateGroupLead(groupId, agentId)
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.GROUP_UPDATED,
            actorAgentId = actorAgentId,
            targetAgentId = agentId,
            groupId = groupId,
            payloadJson = """{"action":"member_added","role":"$memberRole"}""",
        )
    }

    suspend fun triggerGroupEstop(
        rootConversationId: String,
        groupId: String,
        reason: String? = "Scoped Group E-Stop",
    ): Int {
        val now = clock()
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId) { "Group does not belong to this organization" }
        val affected = orchDao.setGroupWorkersState(groupId, OrchAgentLifecycleState.ESTOPPED.name, reason, now)
        val workerIds = orchDao.listGroupMemberIds(groupId).filter { (orchDao.getAgent(it)?.depth ?: 0) > 0 }
        workerIds.forEach(bumpGeneration)
        coroutineScope {
            workerIds.map { memberId ->
                async {
                    runCatching { resourceLocks.releaseAllForAgent(memberId) }
                    runCatching { stopAgent(memberId) }
                }
            }.awaitAll()
        }
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.ESTOP_TRIGGERED,
            actorAgentId = rootConversationId,
            groupId = groupId,
            payloadJson = """{"group_id":"$groupId","affected_agents":$affected,"reason":"${reason.orEmpty().replace("\"", "\\\"")}"}""",
        )
        return affected
    }

    suspend fun resumeGroup(rootConversationId: String, groupId: String): Int {
        val now = clock()
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId) { "Group does not belong to this organization" }
        val resumed = orchDao.setGroupWorkersState(groupId, OrchAgentLifecycleState.IDLE.name, null, now)
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.ORG_RESUMED,
            actorAgentId = rootConversationId,
            groupId = groupId,
            payloadJson = """{"group_id":"$groupId","resumed_agents":$resumed}""",
        )
        return resumed
    }
}
