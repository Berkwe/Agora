package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchBudgetPolicy
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.viewmodel.ConversationStateRegistry

/**
 * Battery-friendly, event- and sweep-driven supervisor for active organizations:
 * - Reclaims expired task leases from crashed/stalled workers.
 * - Detects stalled RUNNING agents and escalates via [OrchestrationEventBus].
 * - Enforces per-agent and org-wide token/turn budgets.
 * - Performs deterministic startup crash recovery after Android process restarts.
 */
class OrchestrationWatchdog(
    private val orchDao: OrchestrationDao,
    private val taskGraph: OrchestrationTaskGraph,
    private val resourceLocks: OrchestrationResourceLockManager,
    private val messageBus: OrchestrationMessageBus,
    private val eventBus: OrchestrationEventBus,
    private val registry: ConversationStateRegistry,
    private val stopAgent: suspend (agentId: String) -> Unit,
    private val isUnlimitedBudget: (rootConversationId: String) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class SweepReport(
        val reclaimedTaskIds: List<String>,
        val stalledAgentIds: List<String>,
        val budgetStoppedAgentIds: List<String>,
    )

    suspend fun sweepOrg(
        rootConversationId: String,
        stallTimeoutMs: Long = OrchBudgetPolicy.DEFAULT_STALL_TIMEOUT_MS,
    ): SweepReport {
        val org = orchDao.getOrg(rootConversationId) ?: return SweepReport(emptyList(), emptyList(), emptyList())
        if (org.estopped) return SweepReport(emptyList(), emptyList(), emptyList())

        val now = clock()
        // 1. Prune expired resource locks & reclaim expired task leases
        resourceLocks.listActive(rootConversationId)
        val reclaimedTasks = taskGraph.reclaimExpiredLeases(rootConversationId)

        // 2. Detect stalled RUNNING agents (no recent heartbeat & not actively streaming)
        val stalledIds = mutableListOf<String>()
        val staleCandidates = orchDao.findStalledAgents(rootConversationId, now - stallTimeoutMs)
        for (agent in staleCandidates) {
            if (agent.depth == 0) continue
            val isGenerating = registry.get(agent.conversationId)?.generating?.value == true
            if (isGenerating && now - agent.lastHeartbeatAt < stallTimeoutMs * 2) continue
            val transitioned = orchDao.transitionAgentStateCas(
                agentId = agent.conversationId,
                allowedFrom = listOf(OrchAgentLifecycleState.RUNNING.name),
                nextState = OrchAgentLifecycleState.STALLED.name,
                sleepReason = "Stalled (no heartbeat for ${now - agent.lastHeartbeatAt}ms)",
                at = now,
            )
            if (transitioned == 1) {
                stalledIds += agent.conversationId
                resourceLocks.releaseAllForAgent(agent.conversationId)
                eventBus.publish(
                    rootConversationId = rootConversationId,
                    eventType = OrchEventType.AGENT_STALLED,
                    actorAgentId = agent.conversationId,
                    targetAgentId = agent.parentConversationId,
                    payloadJson = """{"agent_id":"${agent.conversationId}","silent_ms":${now - agent.lastHeartbeatAt}}""",
                )
            }
        }

        // 3. Enforce per-agent and org-wide budgets (bypassed in Unlimited Budget Mode)
        val budgetStopped = mutableListOf<String>()
        if (!isUnlimitedBudget(rootConversationId)) {
        val agents = orchDao.listAgents(rootConversationId)
        val orgExceeded = org.budgetTokens > 0L && org.spentTokens >= org.budgetTokens
        for (agent in agents) {
            if (agent.depth == 0) continue
            val agentTokenExceeded = agent.budgetTokens > 0L && agent.spentTokens >= agent.budgetTokens
            val agentTurnExceeded = agent.maxTurns > 0 && agent.turnsUsed >= agent.maxTurns
            if ((orgExceeded || agentTokenExceeded || agentTurnExceeded) &&
                agent.lifecycleState in setOf(OrchAgentLifecycleState.RUNNING.name, OrchAgentLifecycleState.SLEEPING.name)
            ) {
                runCatching { stopAgent(agent.conversationId) }
                orchDao.setAgentState(
                    agentId = agent.conversationId,
                    nextState = OrchAgentLifecycleState.STOPPED.name,
                    sleepReason = if (orgExceeded) "Org budget exceeded" else "Agent budget/turn limit exceeded",
                    at = now,
                )
                resourceLocks.releaseAllForAgent(agent.conversationId)
                budgetStopped += agent.conversationId
                eventBus.publish(
                    rootConversationId = rootConversationId,
                    eventType = OrchEventType.BUDGET_EXCEEDED,
                    actorAgentId = agent.conversationId,
                    targetAgentId = agent.parentConversationId,
                    payloadJson = """{"spent_tokens":${agent.spentTokens},"budget_tokens":${agent.budgetTokens},"turns":${agent.turnsUsed}}""",
                )
            }
        }
        }

        return SweepReport(
            reclaimedTaskIds = reclaimedTasks.map { it.id },
            stalledAgentIds = stalledIds,
            budgetStoppedAgentIds = budgetStopped,
        )
    }

    /**
     * Startup crash recovery: reconciles orphaned RUNNING agents left over from a killed Android
     * process, releases their stale locks, reclaims expired task leases, and resumes pending
     * message delivery ONLY for organizations that are NOT E-Stopped.
     */
    suspend fun recoverAfterRestart(): Int {
        val activeOrgs = orchDao.listActiveOrgs()
        var recoveredCount = 0
        val now = clock()
        for (org in activeOrgs) {
            if (org.estopped) continue
            val agents = orchDao.listAgents(org.rootConversationId)
            for (agent in agents) {
                if (agent.depth == 0) continue
                val liveGenerating = registry.get(agent.conversationId)?.generating?.value == true
                if (agent.lifecycleState == OrchAgentLifecycleState.RUNNING.name && !liveGenerating) {
                    orchDao.transitionAgentStateCas(
                        agentId = agent.conversationId,
                        allowedFrom = listOf(OrchAgentLifecycleState.RUNNING.name),
                        nextState = OrchAgentLifecycleState.IDLE.name,
                        sleepReason = "Recovered after process restart",
                        at = now,
                    )
                    resourceLocks.releaseAllForAgent(agent.conversationId)
                    recoveredCount += 1
                }
                messageBus.drainRecipient(agent.conversationId)
            }
            taskGraph.reclaimExpiredLeases(org.rootConversationId)
        }
        return recoveredCount
    }
}
