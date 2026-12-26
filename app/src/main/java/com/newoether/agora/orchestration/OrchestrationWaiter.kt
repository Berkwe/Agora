package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchMessageDeliveryState
import com.newoether.agora.model.OrchTaskStatus
import com.newoether.agora.viewmodel.ConversationStateRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bounded wait helper for `orch_wait`: waits until an agent finishes its turn, a task reaches
 * a terminal state, or a message is acknowledged, returning a structured status on completion,
 * incoming interruption, or timeout so callers never stay blind while messages/events arrive.
 */
class OrchestrationWaiter(
    private val orchDao: OrchestrationDao,
    private val taskDao: OrchestrationTaskDao,
    private val registry: ConversationStateRegistry,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class WaitResult(
        val completed: Boolean,
        val timedOut: Boolean,
        val targetType: String,
        val targetId: String,
        val status: String,
        val targetSucceeded: Boolean?,
        val waitReason: String,
        val elapsedMs: Long,
    )

    suspend fun wait(
        rootConversationId: String,
        agentId: String? = null,
        groupId: String? = null,
        waitMode: String = "any",
        taskId: String? = null,
        messageId: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        callerAgentId: String? = null,
    ): WaitResult {
        if (!callerAgentId.isNullOrBlank() && !agentId.isNullOrBlank() && callerAgentId == agentId) {
            throw IllegalArgumentException("Self-wait denied: an agent cannot orch_wait on itself")
        }
        val clampedTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val startedAt = clock()
        return when {
            !agentId.isNullOrBlank() -> waitForAgent(rootConversationId, agentId, callerAgentId, clampedTimeout, startedAt)
            !groupId.isNullOrBlank() -> waitForGroup(rootConversationId, groupId, waitMode, callerAgentId, clampedTimeout, startedAt)
            !taskId.isNullOrBlank() -> waitForTask(rootConversationId, taskId, callerAgentId, clampedTimeout, startedAt)
            !messageId.isNullOrBlank() -> waitForMessage(rootConversationId, messageId, callerAgentId, clampedTimeout, startedAt)
            else -> throw IllegalArgumentException("Provide one of agent_id, group_id, task_id, or message_id")
        }
    }

    private suspend fun hasIncomingInterruption(callerAgentId: String?): Boolean {
        if (callerAgentId.isNullOrBlank()) return false
        if (registry.get(callerAgentId)?.queuedSends?.value?.isNotEmpty() == true) return true
        return orchDao.countUndeliveredMessages(callerAgentId) > 0
    }

    private suspend fun waitForGroup(
        rootConversationId: String,
        groupId: String,
        waitMode: String,
        callerAgentId: String?,
        timeoutMs: Long,
        startedAt: Long,
    ): WaitResult {
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId) { "Cross-organization wait denied" }
        val waitAll = waitMode.equals("all", ignoreCase = true)
        var finishedIds: List<String> = emptyList()
        var lastSummary = "RUNNING"
        var interrupted = false
        val done = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (hasIncomingInterruption(callerAgentId)) {
                    interrupted = true
                    lastSummary = "INTERRUPTED"
                    return@withTimeoutOrNull true
                }
                val memberIds = orchDao.listGroupMemberIds(groupId).asSequence().filter { it != callerAgentId }.toSet()
                val workers = if (memberIds.isEmpty()) {
                    emptyList()
                } else {
                    orchDao.listAgents(rootConversationId).filter { it.conversationId in memberIds && it.depth > 0 }
                }
                if (workers.isEmpty()) {
                    lastSummary = "EMPTY"
                    return@withTimeoutOrNull true
                }
                val states = workers.map { w ->
                    val live = registry.get(w.conversationId)?.generating?.value == true
                    w.conversationId to (if (live) OrchAgentLifecycleState.RUNNING.name else w.lifecycleState)
                }
                val nonRunning = states.filter { (_, st) -> st != OrchAgentLifecycleState.RUNNING.name }
                finishedIds = nonRunning.map { it.first }
                lastSummary = if (waitAll) {
                    "${nonRunning.size}/${workers.size}_FINISHED"
                } else {
                    nonRunning.firstOrNull()?.let { "${it.first}:${it.second}" } ?: "RUNNING"
                }
                if ((waitAll && nonRunning.size == workers.size) || (!waitAll && nonRunning.isNotEmpty())) {
                    return@withTimeoutOrNull true
                }
                delay(POLL_INTERVAL_MS)
            }
            false
        } == true
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        return WaitResult(
            completed = done,
            timedOut = !done,
            targetType = "group",
            targetId = if (!interrupted && !waitAll && finishedIds.isNotEmpty()) finishedIds.first() else groupId,
            status = lastSummary,
            targetSucceeded = if (!done || interrupted) null else true,
            waitReason = when {
                interrupted -> REASON_INCOMING
                done -> "condition_met"
                else -> "group_still_running"
            },
            elapsedMs = elapsed,
        )
    }

    private suspend fun waitForAgent(
        rootConversationId: String,
        agentId: String,
        callerAgentId: String?,
        timeoutMs: Long,
        startedAt: Long,
    ): WaitResult {
        val initial = checkNotNull(orchDao.getAgent(agentId)) { "Agent '$agentId' not found" }
        check(initial.rootConversationId == rootConversationId) { "Cross-organization wait denied" }
        var lastState = initial.lifecycleState
        var interrupted = false
        val finished = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (hasIncomingInterruption(callerAgentId)) {
                    interrupted = true
                    lastState = "INTERRUPTED"
                    return@withTimeoutOrNull true
                }
                val agent = orchDao.getAgent(agentId) ?: return@withTimeoutOrNull true
                val liveRunning = registry.get(agentId)?.generating?.value == true
                lastState = if (liveRunning) OrchAgentLifecycleState.RUNNING.name else agent.lifecycleState
                if (!liveRunning && lastState != OrchAgentLifecycleState.RUNNING.name) {
                    return@withTimeoutOrNull true
                }
                delay(POLL_INTERVAL_MS)
            }
            false
        } == true
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        return WaitResult(
            completed = finished,
            timedOut = !finished,
            targetType = "agent",
            targetId = agentId,
            status = lastState,
            targetSucceeded = if (!finished || interrupted) null else lastState !in setOf(OrchAgentLifecycleState.FAILED.name, OrchAgentLifecycleState.ESTOPPED.name),
            waitReason = when {
                interrupted -> REASON_INCOMING
                finished -> "condition_met"
                else -> "agent_still_running"
            },
            elapsedMs = elapsed,
        )
    }

    private suspend fun waitForTask(
        rootConversationId: String,
        taskId: String,
        callerAgentId: String?,
        timeoutMs: Long,
        startedAt: Long,
    ): WaitResult {
        val initial = checkNotNull(taskDao.getTask(taskId)) { "Task '$taskId' not found" }
        check(initial.rootConversationId == rootConversationId) { "Cross-organization wait denied" }
        var lastStatus = initial.status
        var interrupted = false
        val finished = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (hasIncomingInterruption(callerAgentId)) {
                    interrupted = true
                    lastStatus = "INTERRUPTED"
                    return@withTimeoutOrNull true
                }
                val task = taskDao.getTask(taskId) ?: return@withTimeoutOrNull true
                lastStatus = task.status
                if (lastStatus in TERMINAL_TASK_STATES) return@withTimeoutOrNull true
                delay(POLL_INTERVAL_MS)
            }
            false
        } == true
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        return WaitResult(
            completed = finished,
            timedOut = !finished,
            targetType = "task",
            targetId = taskId,
            status = lastStatus,
            targetSucceeded = if (!finished || interrupted) null else lastStatus == OrchTaskStatus.COMPLETED.name,
            waitReason = when {
                interrupted -> REASON_INCOMING
                finished -> "condition_met"
                else -> "task_not_terminal ($lastStatus)"
            },
            elapsedMs = elapsed,
        )
    }

    private suspend fun waitForMessage(
        rootConversationId: String,
        messageId: String,
        callerAgentId: String?,
        timeoutMs: Long,
        startedAt: Long,
    ): WaitResult {
        val initial = checkNotNull(orchDao.getMessage(messageId)) { "Message '$messageId' not found" }
        check(initial.rootConversationId == rootConversationId) { "Cross-organization wait denied" }
        var lastState = initial.deliveryState
        var interrupted = false
        val finished = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (hasIncomingInterruption(callerAgentId)) {
                    interrupted = true
                    lastState = "INTERRUPTED"
                    return@withTimeoutOrNull true
                }
                val msg = orchDao.getMessage(messageId) ?: return@withTimeoutOrNull true
                lastState = msg.deliveryState
                if (lastState in TERMINAL_MESSAGE_STATES) return@withTimeoutOrNull true
                delay(POLL_INTERVAL_MS)
            }
            false
        } == true
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        return WaitResult(
            completed = finished,
            timedOut = !finished,
            targetType = "message",
            targetId = messageId,
            status = lastState,
            targetSucceeded = if (!finished || interrupted) null else lastState == OrchMessageDeliveryState.ACKED.name,
            waitReason = when {
                interrupted -> REASON_INCOMING
                finished -> "condition_met"
                else -> "message_not_acked ($lastState)"
            },
            elapsedMs = elapsed,
        )
    }

    companion object {
        const val MIN_TIMEOUT_MS = 200L
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val MAX_TIMEOUT_MS = 60_000L
        const val REASON_INCOMING = "incoming_message_or_event"
        private const val POLL_INTERVAL_MS = 250L
        private val TERMINAL_TASK_STATES = setOf(
            OrchTaskStatus.COMPLETED.name,
            OrchTaskStatus.FAILED.name,
            OrchTaskStatus.CANCELLED.name,
        )
        private val TERMINAL_MESSAGE_STATES = setOf(
            OrchMessageDeliveryState.ACKED.name,
            OrchMessageDeliveryState.DEAD_LETTER.name,
        )
    }
}
