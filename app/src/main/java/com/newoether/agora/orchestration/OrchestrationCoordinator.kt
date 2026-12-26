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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    private val isUnlimitedBudgetMode: () -> Boolean = { false },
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
    private val unlimitedModeOverrides = ConcurrentHashMap<String, Boolean>()
    fun isUnlimitedBudget(rootConversationId: String): Boolean = unlimitedModeOverrides[rootConversationId] ?: isUnlimitedBudgetMode()
    fun setUnlimitedBudgetOverride(rootConversationId: String, unlimited: Boolean): Boolean {
        unlimitedModeOverrides[rootConversationId] = unlimited; return unlimited
    }
    private val promptBuilder = AgentRuntimeContextPromptBuilder(orchDao, chatDao, agentControlStore, ::isUnlimitedBudget)
    suspend fun buildAgentIdentityPrompt(conversationId: String, orchestrationEnabled: Boolean = false, antigravityMode: Boolean = false): String? = promptBuilder.buildForConversation(conversationId, orchestrationEnabled, antigravityMode)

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
        canCommunicate = { fromId, toId -> lifecycleHelper.canCommunicate(fromId, toId) },
        clock = clock,
    )

    val taskGraph = OrchestrationTaskGraph(orchDao, taskDao, eventBus, clock)

    val steerController = OrchestrationSteerController(
        orchDao = orchDao,
        registry = registry,
        eventBus = eventBus,
        stopAndAwait = ::stopAgentInternal,
        enqueueSteerInput = { id, text, epoch -> launchTrackedWake(id, text, urgent = false, expectedEstopEpoch = epoch); true },
    )

    val inspector = OrchestrationInspector(orchDao, chatDao, registry, agentControlStore, ::isUnlimitedBudget)
    val waiter = OrchestrationWaiter(orchDao, taskDao, registry, clock)

    private val lifecycleHelper: OrchestrationLifecycleHelper by lazy {
        OrchestrationLifecycleHelper(
            orchDao = orchDao,
            taskDao = taskDao,
            chatDao = chatDao,
            conversations = conversations,
            registry = registry,
            agentControlStore = agentControlStore,
            resourceLocks = resourceLocks,
            taskGraph = taskGraph,
            eventBus = eventBus,
            stopAgent = ::stopAgentInternal,
            bumpGeneration = { nextTurnGeneration(it) },
            clock = clock,
        )
    }

    val watchdog = OrchestrationWatchdog(
        orchDao = orchDao,
        taskGraph = taskGraph,
        resourceLocks = resourceLocks,
        messageBus = messageBus,
        eventBus = eventBus,
        registry = registry,
        stopAgent = ::stopAgentInternal,
        isUnlimitedBudget = ::isUnlimitedBudget,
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
                budgetTokens = if (isUnlimitedBudget(rootConversationId)) 0L else policy.orgBudgetTokens.coerceAtLeast(0L),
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
        check(target.depth > 0) { "Only subagents may be configured" }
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
            val nextPerm = override.permissionProfile ?: existing.permissionProfile ?: AgentPermissionProfile.FULL_ACCESS
            existing.copy(
                modelId = override.modelId ?: existing.modelId,
                thinkingLevel = override.thinkingLevel ?: existing.thinkingLevel,
                permissionProfile = nextPerm,
                disabledToolGroups = override.disabledToolGroups ?: existing.disabledToolGroups,
                mcpAccessPolicy = nextMcp,
                commPolicy = override.commPolicy ?: existing.commPolicy,
                customSystemPrompt = AgentControlConfigStore.resolveCustomSystemPrompt(existing.customSystemPrompt, override),
                resultArtifactKey = override.resultArtifactKey ?: existing.resultArtifactKey,
                configDirty = true,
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
        workers.forEach { nextTurnGeneration(it.conversationId) }
        coroutineScope {
            workers.map { worker ->
                async {
                    runCatching { resourceLocks.releaseAllForAgent(worker.conversationId) }
                    runCatching { stopAgentInternal(worker.conversationId) }
                }
            }.awaitAll()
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

    suspend fun triggerGroupEstop(rootConversationId: String, groupId: String, reason: String? = "Scoped Group E-Stop"): Int {
        ensureOrg(rootConversationId)
        return lifecycleHelper.triggerGroupEstop(rootConversationId, groupId, reason)
    }

    suspend fun resumeGroup(rootConversationId: String, groupId: String): Int =
        lifecycleHelper.resumeGroup(rootConversationId, groupId)

    data class DeletedGroupResult(
        val groupId: String,
        val deleted: Boolean,
        val dryRun: Boolean = false,
        val deletedAgentIds: List<String> = emptyList(),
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
        dryRun: Boolean = false,
        purgeOrphaned: Boolean = false,
    ): DeletedGroupResult = lifecycleHelper.deleteGroup(
        rootConversationId, callerAgentId, groupId, deleteAgents, purge, dryRun, purgeOrphaned,
    )

    suspend fun deleteAgent(
        rootConversationId: String,
        callerAgentId: String,
        targetAgentId: String,
        force: Boolean = false,
    ): AgentDeleteResult = lifecycleHelper.deleteAgent(rootConversationId, callerAgentId, targetAgentId, force)

    suspend fun deleteOrganization(rootConversationId: String): OrgDeleteResult =
        lifecycleHelper.deleteOrganization(rootConversationId)

    suspend fun purgeOrphanedMessages(rootConversationId: String): Int =
        lifecycleHelper.purgeOrphanedMessages(rootConversationId)

    suspend fun resolveAgentError(agent: OrchAgentEntity): Pair<String?, String?> = lifecycleHelper.resolveAgentError(agent)
    internal suspend fun resolveLastToolActivity(agentId: String) = lifecycleHelper.resolveLastToolActivity(agentId)

    suspend fun cancelAgent(
        rootConversationId: String,
        callerAgentId: String,
        targetAgentId: String,
        reason: String? = "Cancelled by supervisor",
    ): Boolean {
        val target = checkNotNull(orchDao.getAgent(targetAgentId)) { "Agent '$targetAgentId' not found" }
        check(target.rootConversationId == rootConversationId) { "Cross-organization cancel denied" }
        check(target.depth > 0) { "Cannot cancel Root agent via orch_agent_cancel" }
        check(lifecycleHelper.isDescendantOrSelf(callerAgentId, targetAgentId)) {
            "Authorization denied: '$callerAgentId' cannot cancel '${target.name}'"
        }
        nextTurnGeneration(targetAgentId)
        stopAgentInternal(targetAgentId)
        orchDao.setAgentState(targetAgentId, OrchAgentLifecycleState.STOPPED.name, reason, clock())
        taskGraph.releaseAllAgentTasks(rootConversationId, targetAgentId, reason)
        return true
    }

    suspend fun rerunAgent(
        rootConversationId: String,
        callerAgentId: String,
        targetAgentId: String,
        instruction: String? = null,
    ): Boolean {
        val target = checkNotNull(orchDao.getAgent(targetAgentId)) { "Agent '$targetAgentId' not found" }
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(target.rootConversationId == rootConversationId) { "Cross-organization rerun denied" }
        check(!org.estopped) { "Organization is E-Stopped; resume before rerunning" }
        check(target.lifecycleState != OrchAgentLifecycleState.ESTOPPED.name) {
            "Agent '${target.name}' is E-Stopped; resume before rerunning"
        }
        check(lifecycleHelper.isDescendantOrSelf(callerAgentId, targetAgentId)) {
            "Authorization denied: '$callerAgentId' cannot rerun '${target.name}'"
        }
        val prompt = instruction?.takeIf(String::isNotBlank)
            ?: "[Supervisor Rerun] Resume your assigned task with your current context and updated configuration."
        agentControlStore.clearError(targetAgentId)
        agentControlStore.clearConfigDirty(targetAgentId)
        launchTrackedWake(targetAgentId, prompt, urgent = false, expectedEstopEpoch = org.estopEpoch)
        return true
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
        val org = ensureOrg(rootConversationId)
        check(!org.estopped) { "Organization is E-Stopped" }
        return lifecycleHelper.createGroup(rootConversationId, actorAgentId, name, description, leadAgentId, budgetTokens, initialMemberIds)
    }

    suspend fun addGroupMember(rootConversationId: String, actorAgentId: String, groupId: String, agentId: String, memberRole: String = "member") =
        lifecycleHelper.addGroupMember(rootConversationId, actorAgentId, groupId, agentId, memberRole)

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
            unlimitedBudget = isUnlimitedBudget(rootId),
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
            maxTurns = if (isUnlimitedBudget(rootId)) 0 else maxTurns.coerceAtLeast(0),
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

        val baseParentCtx = parentContext
        val parentMcp = baseParentCtx.mcpAccessPolicy ?: AgentMcpPolicy(enabled = baseParentCtx.mcpToolsEnabled)
        val effectiveMcp = controlOverride?.mcpAccessPolicy?.let {
            AgentMcpPolicy.restrictByParent(parentMcp, it)
        } ?: AgentMcpPolicy.DISABLED
        val effectivePerm = controlOverride?.permissionProfile ?: AgentPermissionProfile.FULL_ACCESS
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
                commPolicy = controlOverride?.commPolicy,
                resultArtifactKey = controlOverride?.resultArtifactKey,
                customSystemPrompt = controlOverride?.customSystemPrompt,
            ),
        )
        if (launchNow && engine != null) {
            val releaseAdmission = coordinator.reserveSubagentGeneration(rootId, childId)
            try {
                val childCtx = buildChildContext(parentContext, childAgent, org).copy(
                    thinkingLevelOverride = controlOverride?.thinkingLevel,
                    permissionProfile = effectivePerm,
                    disabledToolGroups = effectiveDisabled,
                    mcpAccessPolicy = effectiveMcp,
                    mcpToolsEnabled = baseParentCtx.mcpToolsEnabled && effectiveMcp.enabled,
                )
                launchManagedTurn(childChat, childAgent, task, childCtx, releaseAdmission, org.estopEpoch)
            } catch (error: Throwable) {
                releaseAdmission()
                throw error
            }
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
            agentControlStore.clearConfigDirty(agentId)
            orchDao.touchAgentHeartbeat(agentId, clock())
            succeeded = enqueueRuntimeMessage(agentId, wakeMessage, expectedEstopEpoch)
            val estTokens = lifecycleHelper.estimateTurnTokens(agentId, wakeMessage)
            recordUsage(agentId, tokenDelta = estTokens, turnDelta = 1)
            if (succeeded) {
                agentControlStore.clearError(agentId)
            } else {
                agentControlStore.recordError(agentId, "Agent turn failed during wake")
            }
            return succeeded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            agentControlStore.recordError(agentId, error.message ?: "Agent turn failed during wake")
            throw error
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
        // Dispatch wake asynchronously (tracked in activeJobs so E-Stop/cancel stops it immediately).
        launchTrackedWake(agentId, formattedMessage, urgent, expectedEstopEpoch)
        return true
    }

    private fun launchTrackedWake(
        agentId: String,
        message: String,
        urgent: Boolean,
        expectedEstopEpoch: Long,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (urgent && registry.get(agentId)?.generating?.value == true) {
                stopAgentInternal(agentId)
            }
            wakeAgentForEvent(agentId, message, expectedEstopEpoch)
        }
        activeJobs.getAndUpdate { it + (agentId to job) }
        job.invokeOnCompletion {
            activeJobs.update { current -> if (current[agentId] === job) current - agentId else current }
        }
        job.start()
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
                        agentControlStore.clearConfigDirty(childChat.id)
                        val estTokens = lifecycleHelper.estimateTurnTokens(childChat.id, task)
                        recordUsage(childChat.id, tokenDelta = estTokens, turnDelta = 1)
                        when (result) {
                            is TaskExecutionEngine.Result.Success -> {
                                finalState = OrchAgentLifecycleState.IDLE
                                agentControlStore.clearError(childChat.id)
                                agentControlStore.get(childChat.id)?.resultArtifactKey?.let { key ->
                                    lifecycleHelper.saveAutoResultArtifact(childAgent.rootConversationId, childChat.id, key)
                                }
                            }
                            is TaskExecutionEngine.Result.Failure -> {
                                finalState = OrchAgentLifecycleState.FAILED
                                failureText = result.reason
                                agentControlStore.recordError(childChat.id, result.reason)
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
                agentControlStore.recordError(childChat.id, error.message ?: "Agent turn failed")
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
                        if (finalState == OrchAgentLifecycleState.FAILED || finalState == OrchAgentLifecycleState.STOPPED) {
                            runCatching { taskGraph.releaseAllAgentTasks(childAgent.rootConversationId, childChat.id, failureText ?: finalState.name) }
                        }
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
