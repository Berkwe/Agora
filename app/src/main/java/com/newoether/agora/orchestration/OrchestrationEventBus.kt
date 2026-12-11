package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchEventEntity
import com.newoether.agora.data.local.OrchSubscriptionEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchEventType
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/**
 * Durable event log + dynamic event subscription dispatcher.
 *
 * Allows agents to subscribe to arbitrary org events (task unblocked, artifact updated,
 * peer message, agent terminal, etc.) and enter a context-preserving SLEEPING state that
 * releases their coroutine and concurrency slot until a matching event fires.
 *
 * Strictly fenced by [estopEpoch]: no event or subscription from before an E-Stop can ever
 * involuntarily wake an agent.
 */
class OrchestrationEventBus(
    private val orchDao: OrchestrationDao,
    private val taskDao: OrchestrationTaskDao,
    private val wakeAgent: suspend (agentId: String, wakeMessage: String, estopEpoch: Long) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _events = MutableSharedFlow<OrchEventEntity>(extraBufferCapacity = 128)
    val events: SharedFlow<OrchEventEntity> = _events.asSharedFlow()

    suspend fun subscribe(
        rootConversationId: String,
        subscriberAgentId: String,
        eventTypes: Set<OrchEventType>,
        filterTaskId: String? = null,
        filterGroupId: String? = null,
        filterSenderId: String? = null,
        filterArtifactKey: String? = null,
        wakePrompt: String? = null,
        oneShot: Boolean = true,
        enterSleep: Boolean = true,
    ): OrchSubscriptionEntity {
        require(eventTypes.isNotEmpty()) { "At least one event_type is required to subscribe" }
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization $rootConversationId not found" }
        check(!org.estopped) { "Cannot subscribe while organization is E-Stopped" }
        val now = clock()
        val sub = OrchSubscriptionEntity(
            id = UUID.randomUUID().toString(),
            rootConversationId = rootConversationId,
            subscriberAgentId = subscriberAgentId,
            eventTypesJson = OrchestrationPolicy.encodeStrings(eventTypes.map { it.name }),
            filterTaskId = filterTaskId?.takeIf(String::isNotBlank),
            filterGroupId = filterGroupId?.takeIf(String::isNotBlank),
            filterSenderId = filterSenderId?.takeIf(String::isNotBlank),
            filterArtifactKey = filterArtifactKey?.takeIf(String::isNotBlank),
            wakePrompt = wakePrompt?.takeIf(String::isNotBlank),
            oneShot = oneShot,
            active = true,
            estopEpoch = org.estopEpoch,
            createdAt = now,
        )
        taskDao.upsertSubscription(sub)
        if (enterSleep) {
            orchDao.setAgentState(
                agentId = subscriberAgentId,
                nextState = OrchAgentLifecycleState.SLEEPING.name,
                sleepReason = "Waiting for events: ${eventTypes.joinToString(",") { it.name }}",
                at = now,
            )
        }
        return sub
    }

    suspend fun unsubscribe(subscriptionId: String, agentId: String): Boolean =
        taskDao.cancelSubscription(subscriptionId, agentId) > 0

    /**
     * Persists an event durably, emits it to live in-process observers, and deterministically
     * wakes any matching subscribed agents (independent of whether the root agent is running).
     */
    suspend fun publish(
        rootConversationId: String,
        eventType: OrchEventType,
        actorAgentId: String? = null,
        targetAgentId: String? = null,
        groupId: String? = null,
        taskId: String? = null,
        artifactKey: String? = null,
        payloadJson: String? = null,
    ): OrchEventEntity {
        val org = orchDao.getOrg(rootConversationId)
        val epoch = org?.estopEpoch ?: 0L
        val now = clock()
        val draft = OrchEventEntity(
            rootConversationId = rootConversationId,
            eventType = eventType.name,
            actorAgentId = actorAgentId,
            targetAgentId = targetAgentId,
            groupId = groupId,
            taskId = taskId,
            artifactKey = artifactKey,
            payloadJson = payloadJson,
            estopEpoch = epoch,
            createdAt = now,
        )
        val insertedId = taskDao.insertEvent(draft)
        val saved = draft.copy(id = insertedId)
        _events.tryEmit(saved)

        // Never wake agents on an E-Stopped org or on ESTOP_TRIGGERED itself.
        if (org == null || org.estopped || eventType == OrchEventType.ESTOP_TRIGGERED) {
            return saved
        }
        dispatchMatchingSubscriptions(saved, epoch)
        return saved
    }

    private suspend fun dispatchMatchingSubscriptions(event: OrchEventEntity, estopEpoch: Long) {
        val candidates = taskDao.listActiveSubscriptions(event.rootConversationId, estopEpoch)
        for (sub in candidates) {
            if (!matches(sub, event)) continue
            // CAS ensures exactly-once trigger per (subscription, eventId) across crashes/races.
            if (taskDao.markSubscriptionTriggeredCas(sub.id, event.id) != 1) continue
            val currentOrg = orchDao.getOrg(event.rootConversationId) ?: continue
            if (currentOrg.estopped || currentOrg.estopEpoch != estopEpoch) continue

            val wakeText = buildString {
                append("[ORCH_EVENT type=").append(event.eventType)
                append(" id=").append(event.id)
                event.actorAgentId?.let { append(" actor=").append(it) }
                event.taskId?.let { append(" task=").append(it) }
                event.groupId?.let { append(" group=").append(it) }
                event.artifactKey?.let { append(" artifact=").append(it) }
                append("]\n")
                sub.wakePrompt?.let { append(it).append('\n') }
                event.payloadJson?.let { append(it) }
            }.trim()

            wakeAgent(sub.subscriberAgentId, wakeText, estopEpoch)
        }
    }

    private fun matches(sub: OrchSubscriptionEntity, event: OrchEventEntity): Boolean {
        val types = OrchestrationPolicy.decodeStringSet(sub.eventTypesJson)
        if (event.eventType !in types) return false
        if (sub.filterTaskId != null && sub.filterTaskId != event.taskId) return false
        if (sub.filterGroupId != null && sub.filterGroupId != event.groupId) return false
        if (sub.filterSenderId != null && sub.filterSenderId != event.actorAgentId) return false
        if (sub.filterArtifactKey != null && sub.filterArtifactKey != event.artifactKey) return false
        // Avoid self-wake loops unless explicitly targeted.
        if (event.actorAgentId == sub.subscriberAgentId && event.targetAgentId != sub.subscriberAgentId) {
            return false
        }
        return true
    }
}
