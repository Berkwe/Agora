package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.model.OrchSteerMode
import com.newoether.agora.viewmodel.ConversationStateRegistry
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Live intervention & steering controller supporting two cancellation-safe modes:
 *
 * 1. [OrchSteerMode.SOFT_BOUNDARY]: Enqueues steering guidance so Agora's existing
 *    `GenerationManager` tool-round boundary (`endedAtGuidanceBoundary`) commits the active
 *    tool batch durably and continues immediately into a fresh steered Run with zero side-effect loss.
 * 2. [OrchSteerMode.HARD_PREEMPT]: Cancels an in-flight LLM stream or hung pass via Agora's
 *    canonical durable Stop settlement (`stopConversationAndAwait`), ensuring any committing tool
 *    round settles cleanly before injecting the steering instruction into a fresh Run.
 */
class OrchestrationSteerController(
    private val orchDao: OrchestrationDao,
    private val registry: ConversationStateRegistry,
    private val eventBus: OrchestrationEventBus,
    private val stopAndAwait: suspend (agentId: String) -> Unit,
    private val enqueueSteerInput: suspend (agentId: String, formattedText: String, estopEpoch: Long) -> Boolean,
) {
    data class SteerResult(
        val targetAgentId: String,
        val mode: OrchSteerMode,
        val preemptedLiveRun: Boolean,
        val accepted: Boolean,
    )

    suspend fun steer(
        callerAgentId: String,
        targetAgentId: String,
        instruction: String,
        mode: OrchSteerMode = OrchSteerMode.SOFT_BOUNDARY,
    ): SteerResult {
        require(instruction.isNotBlank()) { "Steering instruction is required" }
        val caller = checkNotNull(orchDao.getAgent(callerAgentId)) { "Caller agent '$callerAgentId' not found" }
        val target = checkNotNull(orchDao.getAgent(targetAgentId)) { "Target agent '$targetAgentId' not found" }
        check(caller.rootConversationId == target.rootConversationId) {
            "Cross-organization steering denied"
        }
        val org = checkNotNull(orchDao.getOrg(caller.rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped; steering is disabled until resumed" }

        check(isAuthorizedToSteer(caller, target)) {
            "Authorization denied: agent '${caller.name}' cannot steer '${target.name}'"
        }

        var preempted = false
        val state = registry.get(targetAgentId)
        if (mode == OrchSteerMode.HARD_PREEMPT && state != null && state.generating.value) {
            // Canonical Stop waits for durable STOPPED settlement so partial tool commits never corrupt state.
            withTimeoutOrNull(HARD_PREEMPT_SETTLE_TIMEOUT_MS) {
                stopAndAwait(targetAgentId)
            }
            preempted = true
        }

        val formatted = buildString {
            append("[ORCH_STEER mode=").append(mode.name)
            append(" from=").append(caller.name).append(" (").append(callerAgentId).append(")]\n")
            append(instruction.trim())
        }

        val accepted = enqueueSteerInput(targetAgentId, formatted, org.estopEpoch)
        eventBus.publish(
            rootConversationId = caller.rootConversationId,
            eventType = OrchEventType.MESSAGE_RECEIVED,
            actorAgentId = callerAgentId,
            targetAgentId = targetAgentId,
            payloadJson = """{"kind":"STEERING","mode":"${mode.name}","preempted":$preempted,"accepted":$accepted}""",
        )
        return SteerResult(
            targetAgentId = targetAgentId,
            mode = mode,
            preemptedLiveRun = preempted,
            accepted = accepted,
        )
    }

    private suspend fun isAuthorizedToSteer(caller: OrchAgentEntity, target: OrchAgentEntity): Boolean {
        if (caller.conversationId == target.conversationId) return false
        if (caller.depth == 0) return true
        if (!caller.canSteerDescendants) return false
        // Walk up target's ancestry to confirm caller is an ancestor.
        var cursorId = target.parentConversationId
        var guard = 0
        while (cursorId != null && guard++ < 16) {
            if (cursorId == caller.conversationId) return true
            cursorId = orchDao.getAgent(cursorId)?.parentConversationId
        }
        return false
    }

    companion object {
        const val HARD_PREEMPT_SETTLE_TIMEOUT_MS = 15_000L
    }
}
