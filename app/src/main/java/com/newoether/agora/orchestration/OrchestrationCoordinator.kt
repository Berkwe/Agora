package com.newoether.agora.orchestration

import com.newoether.agora.automation.AutomationExecutionGate
import com.newoether.agora.automation.ConversationExecutionCoordinator
import com.newoether.agora.automation.TaskExecutionEngine
import com.newoether.agora.data.local.ChatDao
import com.newoether.agora.data.local.ChatEntity
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchGroupEntity
import com.newoether.agora.data.local.OrchGroupMemberEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.data.repository.ConversationRepository
import com.newoether.agora.data.repository.SettingsRepository
import com.newoether.agora.model.OrchAgentCapabilities
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchBudgetPolicy
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.viewmodel.ConversationStateRegistry
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * First-class multi-agent orchestration coordinator layered directly over Agora's native
 * Actor runtime (`ConversationCommandMailbox` + `ConversationRuntimeReducer` + Room).
 *
 * Does NOT build a second parallel runtime: every agent is a standard Agora conversation
 * executing through `TaskExecutionEngine` and `ConversationExecutionCoordinator`, enriched with
 * durable org hierarchy, dynamic groups, peer mailbox, task DAG leases, event subscriptions,
 * live introspection, two-mode steering, watchdog, and monotonic E-Stop fencing.
 */
class OrchestrationCoordinator(
    val orchDao: OrchestrationDao,
    val taskDao: OrchestrationTaskDao,
    private val chatDao: ChatDao,
    private val conversations: ConversationRepository?,
    private val settings: SettingsRepository?,
    private val engine: TaskExecutionEngine?,
    private val registry: ConversationStateRegistry,
    private val coordinator: ConversationExecutionCoordinator,
    private val gate: AutomationExecutionGate,
    private val scope: CoroutineScope,
    private val enqueueRuntimeMessage: suspend (agentId: String, text: String, estopEpoch: Long) -> Boolean,
    private val stopRuntimeAgent: suspend (agentId: String) -> Unit = { id ->
        engine?.stopConversationAndAwait(id)
    },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val activeJobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val turnGenerations = ConcurrentHashMap<String, AtomicLong>()

    private fun nextTurnGeneration(agentId: String): Long =
        turnGenerations.computeIfAbsent(agentId) { AtomicLong(0L) }.incrementAndGet()

    private fun isCurrentTurnGeneration(agentId: String, gen: Long): Boolean =
        turnGenerations[agentId]?.get() == gen
    val agentControlStore = AgentControlConfigStore()
    val waitGraph = WaitGraphGuard()

    val resourceLocks = OrchestrationResourceLockManager(taskDao, clock)

    val eventBus: OrchestrationEventBus = OrchestrationEventBus(
        orchDao = orchDao,
        taskDao = taskDao,
        wakeAgent = ::wakeAgentForEvent,
        clock = clock,
    )

    val messageBus: OrchestrationMessageBus = OrchestrationMessageBus(
        orchDao = orchDao,
        eventBus = eventBus,
        deliverToAgent = ::deliverMailboxMessage,
        clock = clock,
    )

    val taskGraph = OrchestrationTaskGraph(orchDao, taskDao, eventBus, clock)

    val steerController = OrchestrationSteerController(
        orchDao = orchDao,
        registry = registry,
        eventBus = eventBus,
        stopAndAwait = ::stopAgentInternal,
        enqueueSteerInput = ::wakeAgentForEvent,
    )

    val inspector = OrchestrationInspector(orchDao, chatDao, registry, agentControlStore)
    val waiter = OrchestrationWaiter(orchDao, taskDao, registry, clock)

    val watchdog = OrchestrationWatchdog(
        orchDao = orchDao,
        taskGraph = taskGraph,
        resourceLocks = resourceLocks,
        messageBus = messageBus,
        eventBus = eventBus,
        registry = registry,
        stopAgent = ::stopAgentInternal,
        clock = clock,
    )

    // ── Organization Lifecycle & E-Stop Fencing ─────────────────────────────────────────────

    suspend fun ensureOrg(
        rootConversationId: String,
        rootName: String = "Root",
        policy: OrchBudgetPolicy = OrchBudgetPolicy(),
    ): OrchOrgEntity {
        val now = clock()
        orchDao.insertOrgIfAbsent(
            OrchOrgEntity(
                rootConversationId = rootConversationId,
                maxDepth = policy.maxDepth.coerceIn(1, 6),
                maxConcurrent = policy.maxConcurrent.coerceIn(1, 16),
                maxTotalAgents = policy.maxTotalAgents.coerceIn(1, 64),
                budgetTokens = policy.orgBudgetTokens.coerceAtLeast(0L),
                createdAt = now,
                updatedAt = now,
            ),
        )
        val existingRoot = orchDao.getAgent(rootConversationId)
        if (existingRoot == null) {
            orchDao.upsertAgent(
                OrchAgentEntity(
                    conversationId = rootConversationId,
                    rootConversationId = rootConversationId,
                    parentConversationId = null,
                    name = rootName,
                    role = "root",
                    depth = 0,
                    canSpawn = true,
                    canInspectPeers = true,
                    canSteerDescendants = true,
                    lifecycleState = OrchAgentLifecycleState.IDLE.name,
                    lastHeartbeatAt = now,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        } else if (existingRoot.lifecycleState == OrchAgentLifecycleState.FAILED.name) {
            // Self-heal Root if a previous background wake failed while Root was busy.
            orchDao.setAgentState(rootConversationId, OrchAgentLifecycleState.IDLE.name, null, now)
        }
        return checkNotNull(orchDao.getOrg(rootConversationId))
    }


    /** Root or authorized ancestor dynamically updates a descendant's model, thinking, tools, MCP, and permissions. */
    suspend fun configureAgent(
        actorAgentId: String,
        targetAgentId: String,
        override: AgentControlOverride,
        actorCtx: GenerationContext,
    ): AgentControlOverride {
        val actor = checkNotNull(orchDao.getAgent(actorAgentId)) { "Unknown actor agent '$actorAgentId'" }
        val target = checkNotNull(orchDao.getAgent(targetAgentId)) { "Unknown target agent '$targetAgentId'" }
        check(actor.rootConversationId == target.rootConversationId) { "Cross-organization configuration denied" }
        val isRoot = actor.conversationId == actor.rootConversationId
        val isAncestor = target.parentConversationId == actorAgentId || isRoot
        check(isAncestor) {
            "Only root or an ancestor may configure target agent '$targetAgentId'"
        }
        if (override.modelId != null) {
            val chat = chatDao.getConversation(targetAgentId)
            if (chat != null) {
                chatDao.upsertConversation(chat.copy(modelId = override.modelId, lastUpdated = clock()))
            }
        }
        return agentControlStore.update(targetAgentId) { existing ->
            val parentMcp = actorCtx.mcpAccessPolicy ?: AgentMcpPolicy(enabled = actorCtx.mcpToolsEnabled)
            val nextMcp = (override.mcpAccessPolicy ?: existing.mcpAccessPolicy)?.let {
                AgentMcpPolicy.restrictByParent(parentMcp, it)
            }
            val nextPerm = (override.permissionProfile ?: existing.permissionProfile)?.let {
                AgentPermissionProfile.restrictByParent(actorCtx.permissionProfile, it)
            }
            existing.copy(
                modelId = override.modelId ?: existing.modelId,
                thinkingLevel = override.thinkingLevel ?: existing.thinkingLevel,
                permissionProfile = nextPerm,
                disabledToolGroups = override.disabledToolGroups ?: existing.disabledToolGroups,
                mcpAccessPolicy = nextMcp,
            )
        }
    }

    suspend fun triggerEstop(rootConversationId: String, reason: String? = "User/Coordinator E-Stop"): Long {
        val now = clock()
        ensureOrg(rootConversationId)
        orchDao.latchEstop(rootConversationId, reason, now)
        taskDao.deactivateAllOrgSubscriptions(rootConversationId)
        orchDao.markOrgWorkersEstopped(rootConversationId, reason, now)

        val workers = orchDao.listAgents(rootConversationId).filter { it.depth > 0 }
        for (worker in workers) {
            resourceLocks.releaseAllForAgent(worker.conversationId)
            stopAgentInternal(worker.conversationId)
        }
        val org = checkNotNull(orchDao.getOrg(rootConversationId))
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.ESTOP_TRIGGERED,
            actorAgentId = rootConversationId,
            payloadJson = """{"estop_epoch":${org.estopEpoch},"reason":"${reason.orEmpty().replace("\"", "\\\"")}"}""",
        )
        return org.estopEpoch
    }

    suspend fun resumeOrg(rootConversationId: String): Long {
        val now = clock()
        check(orchDao.resumeOrg(rootConversationId, now) == 1) {
            "Organization '$rootConversationId' is not E-Stopped"
        }
        val workers = orchDao.listAgents(rootConversationId).filter { it.depth > 0 }
        for (worker in workers) {
            orchDao.transitionAgentStateCas(
                agentId = worker.conversationId,
                allowedFrom = listOf(OrchAgentLifecycleState.ESTOPPED.name),
                nextState = OrchAgentLifecycleState.IDLE.name,
                sleepReason = null,
                at = now,
            )
        }
        val org = checkNotNull(orchDao.getOrg(rootConversationId))
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.ORG_RESUMED,
            actorAgentId = rootConversationId,
            payloadJson = """{"estop_epoch":${org.estopEpoch}}""",
        )
        return org.estopEpoch
    }

    suspend fun triggerGroupEstop(
        rootConversationId: String,
        groupId: String,
        reason: String? = "Scoped Group E-Stop",
    ): Int {
        val now = clock()
        ensureOrg(rootConversationId)
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId) { "Group does not belong to this organization" }
        val affected = orchDao.setGroupWorkersState(groupId, OrchAgentLifecycleState.ESTOPPED.name, reason, now)
        val memberIds = orchDao.listGroupMemberIds(groupId)
        for (memberId in memberIds) {
            val agent = orchDao.getAgent(memberId) ?: continue
            if (agent.depth > 0) {
                resourceLocks.releaseAllForAgent(memberId)
                stopAgentInternal(memberId)
            }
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

    data class DeletedGroupResult(
        val groupId: String,
        val deleted: Boolean,
        val deletedAgentIds: List<String>,
        val deletedTasks: Int = 0,
        val deletedArtifacts: Int = 0,
        val deletedSubscriptions: Int = 0,
        val deletedMessages: Int = 0,
    )

    suspend fun deleteGroup(
        rootConversationId: String,
        callerAgentId: String,
        groupId: String,
        deleteAgents: Boolean = false,
        purge: Boolean = deleteAgents,
    ): DeletedGroupResult {
        val caller = checkNotNull(orchDao.getAgent(callerAgentId)) { "Unknown caller agent '$callerAgentId'" }
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId && caller.rootConversationId == rootConversationId) {
            "Cross-organization group deletion denied"
        }
        check(caller.depth == 0 || caller.canSpawn || group.leadAgentId == callerAgentId) {
            "Caller '${caller.name}' is not authorized to delete group '${group.name}'"
        }
        val memberIds = orchDao.listGroupMemberIds(groupId)
        orchDao.deleteGroupMembers(groupId)
        val deleted = orchDao.deleteGroup(groupId, rootConversationId) > 0
        val deletedAgents = mutableListOf<String>()
        if (deleteAgents) {
            for (memberId in memberIds) {
                val member = orchDao.getAgent(memberId) ?: continue
                if (member.depth > 0) {
                    stopAgentInternal(memberId)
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
        return DeletedGroupResult(groupId, deleted, deletedAgents, deletedTasks, deletedArtifacts, deletedSubs, deletedMsgs)
    }

    // ── Dynamic Groups ──────────────────────────────────────────────────────────────────────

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
        val org = ensureOrg(rootConversationId)
        check(!org.estopped) { "Organization is E-Stopped" }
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

    // ── Hierarchical & Dynamic Agent Spawning ───────────────────────────────────────────────

    suspend fun spawnAgent(
        parentAgentId: String,
        name: String,
        role: String,
        modelId: String,
        task: String,
        requestedCapabilities: OrchAgentCapabilities = OrchAgentCapabilities(),
        groupId: String? = null,
        budgetTokens: Long = 0L,
        maxTurns: Int = 0,
        parentContext: GenerationContext,
        launchNow: Boolean = true,
        controlOverride: AgentControlOverride? = null,
    ): OrchAgentEntity {
        require(name.isNotBlank() && task.isNotBlank()) { "name and task are required" }
        val parentChat = checkNotNull(chatDao.getConversation(parentAgentId)) {
            "Parent conversation '$parentAgentId' not found"
        }
        val existingParent = orchDao.getAgent(parentAgentId)
        val rootId = existingParent?.rootConversationId
            ?: parentContext.orchestrationRootId
            ?: parentChat.parentConversationId
            ?: parentAgentId
        val org = ensureOrg(rootId)
        check(!org.estopped) { "Organization is E-Stopped; spawning is disabled" }

        val parentAgent = checkNotNull(orchDao.getAgent(parentAgentId)) {
            "Parent agent '$parentAgentId' is not registered in org '$rootId'"
        }
        check(orchDao.countNonRootAgents(rootId) < org.maxTotalAgents) {
            "Organization agent limit reached (${org.maxTotalAgents})"
        }

        val (effectiveCaps, effectiveBudget) = OrchestrationPolicy.deriveChildCapabilities(
            org = org,
            parent = parentAgent,
            requested = requestedCapabilities,
            requestedBudgetTokens = budgetTokens,
        )

        val childId = UUID.randomUUID().toString()
        val now = clock()
        val childChat = ChatEntity(
            id = childId,
            title = name.trim(),
            modelId = modelId,
            systemPromptId = parentChat.systemPromptId,
            origin = "orchestration",
            parentConversationId = parentAgentId,
            createdAt = now,
            lastUpdated = now,
        )
        chatDao.upsertConversation(childChat)

        val childAgent = OrchAgentEntity(
            conversationId = childId,
            rootConversationId = rootId,
            parentConversationId = parentAgentId,
            name = name.trim(),
            role = role.trim().ifBlank { "worker" },
            depth = parentAgent.depth + 1,
            canSpawn = effectiveCaps.canSpawn,
            canInspectPeers = effectiveCaps.canInspectPeers,
            canSteerDescendants = effectiveCaps.canSteerDescendants,
            allowedToolGroupsJson = OrchestrationPolicy.encodeStrings(effectiveCaps.allowedToolGroups),
            writablePathPrefixesJson = OrchestrationPolicy.encodeStrings(effectiveCaps.writablePathPrefixes),
            lifecycleState = if (launchNow) OrchAgentLifecycleState.RUNNING.name else OrchAgentLifecycleState.IDLE.name,
            budgetTokens = effectiveBudget,
            maxTurns = maxTurns.coerceAtLeast(0),
            lastHeartbeatAt = now,
            createdAt = now,
            updatedAt = now,
        )
        orchDao.upsertAgent(childAgent)

        if (!groupId.isNullOrBlank()) {
            addGroupMember(rootId, parentAgentId, groupId, childId, memberRole = "member")
        }

        eventBus.publish(
            rootConversationId = rootId,
            eventType = OrchEventType.AGENT_SPAWNED,
            actorAgentId = parentAgentId,
            targetAgentId = childId,
            groupId = groupId,
            payloadJson = """{"name":"${childAgent.name}","role":"${childAgent.role}","depth":${childAgent.depth}}""",
        )

        val baseParentCtx = parentContext ?: GenerationContext()
        val parentMcp = baseParentCtx.mcpAccessPolicy ?: AgentMcpPolicy(enabled = baseParentCtx.mcpToolsEnabled)
        val effectiveMcp = controlOverride?.mcpAccessPolicy?.let {
            AgentMcpPolicy.restrictByParent(parentMcp, it)
        } ?: AgentMcpPolicy.DISABLED
        val effectivePerm = controlOverride?.permissionProfile?.let {
            AgentPermissionProfile.restrictByParent(baseParentCtx.permissionProfile, it)
        } ?: baseParentCtx.permissionProfile
        val effectiveDisabled = controlOverride?.disabledToolGroups?.let {
            baseParentCtx.disabledToolGroups + it
        } ?: baseParentCtx.disabledToolGroups
        agentControlStore.set(
            childId,
            AgentControlOverride(
                modelId = modelId,
                thinkingLevel = controlOverride?.thinkingLevel,
                permissionProfile = effectivePerm,
                disabledToolGroups = effectiveDisabled,
                mcpAccessPolicy = effectiveMcp,
            ),
        )
        if (launchNow && engine != null) {
            val releaseAdmission = coordinator.reserveSubagentGeneration(rootId, childId)
            val childCtx = buildChildContext(parentContext, childAgent, org).copy(
                thinkingLevelOverride = controlOverride?.thinkingLevel,
                permissionProfile = effectivePerm,
                disabledToolGroups = effectiveDisabled,
                mcpAccessPolicy = effectiveMcp,
                mcpToolsEnabled = baseParentCtx.mcpToolsEnabled && effectiveMcp.enabled,
            )
            launchManagedTurn(childChat, childAgent, task, childCtx, releaseAdmission, org.estopEpoch)
        }
        return childAgent
    }

    /**
     * Deadlock-safe wait: checks [WaitGraphGuard] for mutual-wait cycles before suspending.
     * Note: agents should prefer [eventBus.subscribe] (context-preserving sleep) for long waits
     * so they hold zero concurrency slots while waiting.
     */
    suspend fun waitForAgents(
        waiterAgentId: String,
        targetIds: List<String>,
        timeoutMs: Long = 120_000L,
    ): List<OrchAgentEntity> {
        val waiter = checkNotNull(orchDao.getAgent(waiterAgentId)) { "Waiter '$waiterAgentId' not found" }
        val targets = targetIds.distinct()
        waitGraph.registerWait(waiterAgentId, targets.toSet())
        try {
            withTimeoutOrNull(timeoutMs.coerceIn(1L, 300_000L)) {
                for (id in targets) {
                    activeJobs.value[id]?.join()
                    registry.get(id)?.awaitSendAvailable()
                }
            }
            return targets.mapNotNull { orchDao.getAgent(it) }
        } finally {
            waitGraph.clearWait(waiterAgentId)
        }
    }

    suspend fun recordUsage(agentId: String, tokenDelta: Long, turnDelta: Int = 1) {
        if (tokenDelta <= 0L && turnDelta <= 0) return
        val agent = orchDao.getAgent(agentId) ?: return
        val now = clock()
        orchDao.addAgentUsage(agentId, tokenDelta.coerceAtLeast(0L), turnDelta.coerceAtLeast(0), now)
        if (tokenDelta > 0L) {
            orchDao.addOrgSpentTokens(agent.rootConversationId, tokenDelta, now)
            orchDao.listAgentGroupIds(agentId).forEach { groupId ->
                orchDao.addGroupSpentTokens(groupId, tokenDelta)
            }
        }
    }

    suspend fun stopAgent(agentId: String) = stopAgentInternal(agentId)

    // ── Internal Runtime Execution & Wakeup ─────────────────────────────────────────────────

    private suspend fun stopAgentInternal(agentId: String) {
        val job = activeJobs.value[agentId]
        job?.cancel()
        stopRuntimeAgent(agentId)
        job?.join()
        resourceLocks.releaseAllForAgent(agentId)
    }

    suspend fun buildAgentGenerationContext(
        agentId: String,
        baseContext: GenerationContext = GenerationContext(conversationId = agentId),
    ): GenerationContext? {
        val agent = orchDao.getAgent(agentId) ?: return null
        val org = orchDao.getOrg(agent.rootConversationId) ?: return null
        return buildChildContext(baseContext, agent, org)
    }

    private suspend fun wakeAgentForEvent(
        agentId: String,
        wakeMessage: String,
        expectedEstopEpoch: Long,
    ): Boolean {
        val agent = orchDao.getAgent(agentId) ?: return false
        val org = orchDao.getOrg(agent.rootConversationId) ?: return false
        if (org.estopped || org.estopEpoch != expectedEstopEpoch) return false
        if (agent.lifecycleState == OrchAgentLifecycleState.ESTOPPED.name) return false
        val turnGen = nextTurnGeneration(agentId)
        val now = clock()
        if (agent.depth > 0) {
            orchDao.transitionAgentStateCas(
                agentId = agentId,
                allowedFrom = listOf(
                    OrchAgentLifecycleState.SLEEPING.name,
                    OrchAgentLifecycleState.IDLE.name,
                    OrchAgentLifecycleState.COMPLETED.name,
                    OrchAgentLifecycleState.STOPPED.name,
                    OrchAgentLifecycleState.FAILED.name,
                ),
                nextState = OrchAgentLifecycleState.RUNNING.name,
                sleepReason = null,
                at = now,
            )
        }
        var succeeded = false
        try {
            orchDao.touchAgentHeartbeat(agentId, clock())
            succeeded = enqueueRuntimeMessage(agentId, wakeMessage, expectedEstopEpoch)
            if (succeeded) {
                recordUsage(agentId, tokenDelta = 0L, turnDelta = 1)
            }
            return succeeded
        } finally {
            withContext(NonCancellable) {
                if (isCurrentTurnGeneration(agentId, turnGen)) {
                    val finishNow = clock()
                    val current = orchDao.getAgent(agentId)
                    if (current != null && current.lifecycleState == OrchAgentLifecycleState.RUNNING.name) {
                        val nextState = if (succeeded || current.depth == 0) {
                            OrchAgentLifecycleState.IDLE.name
                        } else {
                            OrchAgentLifecycleState.FAILED.name
                        }
                        orchDao.setAgentState(agentId, nextState, null, finishNow)
                    }
                    resourceLocks.releaseAllForAgent(agentId)
                }
            }
        }
    }

    private suspend fun deliverMailboxMessage(
        agentId: String,
        formattedMessage: String,
        urgent: Boolean,
        expectedEstopEpoch: Long,
    ): Boolean {
        val agent = orchDao.getAgent(agentId) ?: return false
        val org = orchDao.getOrg(agent.rootConversationId) ?: return false
        if (org.estopped || org.estopEpoch != expectedEstopEpoch) return false
        if (agent.lifecycleState == OrchAgentLifecycleState.ESTOPPED.name) return false
        // Dispatch wake asynchronously so orch_send_message returns immediately after durable persistence.
        scope.launch {
            if (urgent && registry.get(agentId)?.generating?.value == true) {
                stopAgentInternal(agentId)
            }
            wakeAgentForEvent(agentId, formattedMessage, expectedEstopEpoch)
        }
        return true
    }

    private fun launchManagedTurn(
        childChat: ChatEntity,
        childAgent: OrchAgentEntity,
        task: String,
        childCtx: GenerationContext,
        releaseAdmission: () -> Unit,
        estopEpoch: Long,
    ) {
        val execEngine = checkNotNull(engine)
        val turnGen = nextTurnGeneration(childChat.id)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var finalState = OrchAgentLifecycleState.COMPLETED
            var failureText: String? = null
            try {
                val org = orchDao.getOrg(childAgent.rootConversationId)
                if (org == null || org.estopped || org.estopEpoch != estopEpoch) {
                    finalState = OrchAgentLifecycleState.ESTOPPED
                    return@launch
                }
                gate.withExecution {
                    coordinator.withAutomationConversationLock(childChat.id) {
                        conversations?.recoverConversationRuntime(childChat.id)
                        orchDao.touchAgentHeartbeat(childChat.id, clock())
                        val result = execEngine.runOnceWithAutomationGuardsHeld(
                            conversationId = childChat.id,
                            userText = task,
                            modelId = childChat.modelId,
                            requestKind = "orchestration",
                            contextOverride = childCtx,
                        )
                        recordUsage(childChat.id, tokenDelta = 0L, turnDelta = 1)
                        when (result) {
                            is TaskExecutionEngine.Result.Success -> finalState = OrchAgentLifecycleState.IDLE
                            is TaskExecutionEngine.Result.Failure -> {
                                finalState = OrchAgentLifecycleState.FAILED
                                failureText = result.reason
                            }
                            is TaskExecutionEngine.Result.Busy -> finalState = OrchAgentLifecycleState.IDLE
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                finalState = OrchAgentLifecycleState.STOPPED
                throw cancelled
            } catch (error: Exception) {
                finalState = OrchAgentLifecycleState.FAILED
                failureText = error.message
            } finally {
                withContext(NonCancellable) {
                    val now = clock()
                    val current = orchDao.getAgent(childChat.id)
                    // Only commit terminal state if no newer preempting/steered turn has superseded this one.
                    if (isCurrentTurnGeneration(childChat.id, turnGen) &&
                        current?.lifecycleState != OrchAgentLifecycleState.SLEEPING.name &&
                        current?.lifecycleState != OrchAgentLifecycleState.ESTOPPED.name
                    ) {
                        orchDao.setAgentState(childChat.id, finalState.name, failureText, now)
                    }
                    if (isCurrentTurnGeneration(childChat.id, turnGen)) {
                        resourceLocks.releaseAllForAgent(childChat.id)
                    }
                    eventBus.publish(
                        rootConversationId = childAgent.rootConversationId,
                        eventType = OrchEventType.AGENT_TERMINAL,
                        actorAgentId = childChat.id,
                        targetAgentId = childAgent.parentConversationId,
                        payloadJson = """{"state":"${finalState.name}","error":"${failureText.orEmpty().replace("\"", "\\\"")}"}""",
                    )
                    // Drain any peer mail that arrived while this turn was finishing.
                    messageBus.drainRecipient(childChat.id)
                }
            }
        }
        activeJobs.getAndUpdate { it + (childChat.id to job) }
        job.invokeOnCompletion {
            activeJobs.update { current -> if (current[childChat.id] === job) current - childChat.id else current }
            releaseAdmission()
        }
        job.start()
    }

    private fun buildChildContext(
        parentContext: GenerationContext,
        child: OrchAgentEntity,
        org: OrchOrgEntity,
    ): GenerationContext = parentContext.copy(
        conversationId = child.conversationId,
        toolEffectIdentity = null,
        subagentToolsEnabled = child.canSpawn,
        accessPastConversations = false,
        foregroundServiceManagedExternally = false,
        orchestrationRootId = org.rootConversationId,
        orchestrationDepth = child.depth,
        orchestrationMaxDepth = org.maxDepth,
        orchestrationCanSpawn = child.canSpawn,
        orchestrationCanInspectPeers = child.canInspectPeers,
        orchestrationCanSteerDescendants = child.canSteerDescendants,
        orchestrationWritablePathPrefixes = OrchestrationPolicy.decodeStringList(child.writablePathPrefixesJson),
    )
}
