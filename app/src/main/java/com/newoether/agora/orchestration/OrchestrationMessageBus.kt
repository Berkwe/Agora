package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchMessageEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.model.OrchMessageDeliveryState
import com.newoether.agora.model.OrchMessageKind
import com.newoether.agora.model.OrchMessagePriority
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Reliable, idempotent, ordered inter-agent mailbox supporting direct peer-to-peer messaging,
 * dynamic group fan-out (`toGroupId`), org-wide broadcast (`@all`), 2-phase delivery leases,
 * explicit ACK semantics, dead-lettering, and runaway-storm rate limiting.
 */
class OrchestrationMessageBus(
    private val orchDao: OrchestrationDao,
    private val eventBus: OrchestrationEventBus,
    private val deliverToAgent: suspend (agentId: String, formattedMessage: String, urgent: Boolean, estopEpoch: Long) -> Boolean,
    private val canCommunicate: suspend (fromAgentId: String, toAgentId: String) -> Boolean = { _, _ -> true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val seqMutex = Mutex()

    data class RecipientDeliveryStatus(
        val agentId: String,
        val messageId: String,
        val deliveryState: String,
    )

    data class SendResult(
        val messageIds: List<String>,
        val deduplicated: Boolean,
        val deliveredRecipients: List<String>,
        val recipientStatuses: List<RecipientDeliveryStatus> = emptyList(),
    )

    suspend fun sendDirect(
        rootConversationId: String,
        fromAgentId: String,
        toAgentId: String,
        body: String,
        kind: OrchMessageKind = OrchMessageKind.DIRECT,
        priority: OrchMessagePriority = OrchMessagePriority.NORMAL,
        threadId: String? = null,
        replyToId: String? = null,
        idempotencyKey: String? = null,
        payloadJson: String? = null,
        autoDeliver: Boolean = true,
    ): SendResult {
        require(body.isNotBlank()) { "Message body is required" }
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped; messaging is frozen" }
        val sender = orchDao.getAgent(fromAgentId)
        check(sender?.lifecycleState != OrchAgentLifecycleState.ESTOPPED.name) {
            "Sender agent '$fromAgentId' is E-Stopped; messaging is frozen"
        }
        val target = checkNotNull(orchDao.getAgent(toAgentId)) { "Recipient agent '$toAgentId' not found" }
        check(target.rootConversationId == rootConversationId) {
            "Cross-organization messaging denied: '$toAgentId' is not in org '$rootConversationId'"
        }
        check(target.lifecycleState != OrchAgentLifecycleState.ESTOPPED.name) {
            "Recipient agent '${target.name}' is E-Stopped; messaging is frozen"
        }
        check(canCommunicate(fromAgentId, toAgentId)) {
            "Communication policy denied: '${sender?.name ?: fromAgentId}' is not permitted to message '${target.name}'"
        }
        enforceRateLimit(rootConversationId, fromAgentId)

        val key = idempotencyKey?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        val (entity, inserted) = persistOne(
            rootConversationId = rootConversationId,
            fromAgentId = fromAgentId,
            toAgentId = toAgentId,
            toGroupId = null,
            threadId = threadId ?: UUID.randomUUID().toString(),
            replyToId = replyToId,
            idempotencyKey = key,
            kind = kind,
            priority = priority,
            body = body,
            payloadJson = payloadJson,
            estopEpoch = org.estopEpoch,
        )
        if (!inserted) {
            return SendResult(
                messageIds = listOf(entity.id),
                deduplicated = true,
                deliveredRecipients = emptyList(),
                recipientStatuses = listOf(RecipientDeliveryStatus(toAgentId, entity.id, entity.deliveryState)),
            )
        }

        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.MESSAGE_RECEIVED,
            actorAgentId = fromAgentId,
            targetAgentId = toAgentId,
            payloadJson = """{"message_id":"${entity.id}","kind":"${kind.name}","priority":"${priority.name}","thread_id":"${entity.threadId}"}""",
        )

        val delivered = if (autoDeliver && drainRecipient(toAgentId) > 0) listOf(toAgentId) else emptyList()
        val finalState = orchDao.getMessage(entity.id)?.deliveryState ?: entity.deliveryState
        return SendResult(
            messageIds = listOf(entity.id),
            deduplicated = false,
            deliveredRecipients = delivered,
            recipientStatuses = listOf(RecipientDeliveryStatus(toAgentId, entity.id, finalState)),
        )
    }

    suspend fun sendToGroup(
        rootConversationId: String,
        fromAgentId: String,
        groupId: String,
        body: String,
        kind: OrchMessageKind = OrchMessageKind.BROADCAST,
        priority: OrchMessagePriority = OrchMessagePriority.NORMAL,
        threadId: String? = null,
        idempotencyKey: String? = null,
        payloadJson: String? = null,
        autoDeliver: Boolean = true,
    ): SendResult {
        require(body.isNotBlank()) { "Message body is required" }
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped; messaging is frozen" }
        val sender = orchDao.getAgent(fromAgentId)
        check(sender?.lifecycleState != OrchAgentLifecycleState.ESTOPPED.name) {
            "Sender agent '$fromAgentId' is E-Stopped; messaging is frozen"
        }
        val group = checkNotNull(orchDao.getGroup(groupId)) { "Group '$groupId' not found" }
        check(group.rootConversationId == rootConversationId) { "Group does not belong to this organization" }
        enforceRateLimit(rootConversationId, fromAgentId)

        val members = orchDao.listGroupMemberIds(groupId).filterNot { it == fromAgentId }
        val activeMembers = members.filter { id ->
            orchDao.getAgent(id)?.lifecycleState != OrchAgentLifecycleState.ESTOPPED.name
        }
        if (members.isNotEmpty() && activeMembers.isEmpty()) {
            throw IllegalStateException("All recipients in group '${group.name}' are E-Stopped; messaging is frozen")
        }
        val baseKey = idempotencyKey?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        val effectiveThread = threadId ?: UUID.randomUUID().toString()
        val ids = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        val statuses = mutableListOf<RecipientDeliveryStatus>()
        var allDeduplicated = activeMembers.isNotEmpty()

        for (memberId in activeMembers) {
            val (entity, inserted) = persistOne(
                rootConversationId = rootConversationId,
                fromAgentId = fromAgentId,
                toAgentId = memberId,
                toGroupId = groupId,
                threadId = effectiveThread,
                replyToId = null,
                idempotencyKey = "$baseKey:$memberId",
                kind = kind,
                priority = priority,
                body = body,
                payloadJson = payloadJson,
                estopEpoch = org.estopEpoch,
            )
            ids += entity.id
            if (inserted) {
                allDeduplicated = false
                if (autoDeliver && drainRecipient(memberId) > 0) {
                    delivered += memberId
                }
            }
            val finalState = orchDao.getMessage(entity.id)?.deliveryState ?: entity.deliveryState
            statuses += RecipientDeliveryStatus(memberId, entity.id, finalState)
        }
        return SendResult(
            messageIds = ids,
            deduplicated = allDeduplicated,
            deliveredRecipients = delivered,
            recipientStatuses = statuses,
        )
    }

    /**
     * 2-phase delivery: leases pending (or expired-lease) messages in strict priority + monotonic
     * [OrchMessageEntity.recipientSeq] order, delivers them to the target actor, and transitions
     * `LEASED -> DELIVERED` (or `DEAD_LETTER` after [MAX_DELIVERY_ATTEMPTS]).
     */
    suspend fun drainRecipient(agentId: String, maxBatch: Int = 10): Int {
        val agent = orchDao.getAgent(agentId) ?: return 0
        val org = orchDao.getOrg(agent.rootConversationId) ?: return 0
        if (org.estopped || agent.lifecycleState == OrchAgentLifecycleState.ESTOPPED.name) return 0

        val now = clock()
        val candidates = orchDao.listDeliverableMessages(agentId, now, maxBatch)
        if (candidates.isEmpty()) return 0

        val leaseOwner = "drain-${UUID.randomUUID()}"
        val leaseExpiry = now + MESSAGE_LEASE_MS
        var deliveredCount = 0

        for (msg in candidates) {
            // Drop stale-epoch messages written prior to an E-Stop.
            if (msg.estopEpoch != org.estopEpoch) {
                orchDao.ackMessage(msg.id, agentId, now)
                continue
            }
            if (msg.deliveryAttempts >= MAX_DELIVERY_ATTEMPTS) {
                orchDao.deadLetterMessage(msg.id, MAX_DELIVERY_ATTEMPTS)
                continue
            }
            if (orchDao.leaseMessageCas(msg.id, leaseOwner, leaseExpiry, now) != 1) {
                continue
            }
            val formatted = formatEnvelope(msg)
            val urgent = msg.priority == OrchMessagePriority.URGENT.name
            val accepted = runCatching {
                deliverToAgent(agentId, formatted, urgent, org.estopEpoch)
            }.getOrDefault(false)
            if (accepted) {
                orchDao.markMessageDelivered(msg.id, leaseOwner, clock())
                deliveredCount += 1
            } else if (msg.deliveryAttempts + 1 >= MAX_DELIVERY_ATTEMPTS) {
                orchDao.deadLetterMessage(msg.id, MAX_DELIVERY_ATTEMPTS)
            }
        }
        return deliveredCount
    }

    suspend fun ack(messageId: String, agentId: String): Boolean =
        orchDao.ackMessage(messageId, agentId, clock()) > 0

    suspend fun readInbox(agentId: String, limit: Int = 30): List<OrchMessageEntity> =
        orchDao.readInbox(agentId, limit.coerceIn(1, 100))

    suspend fun readThread(rootConversationId: String, threadId: String, limit: Int = 50): List<OrchMessageEntity> =
        orchDao.readThread(rootConversationId, threadId, limit.coerceIn(1, 100))

    private suspend fun persistOne(
        rootConversationId: String,
        fromAgentId: String,
        toAgentId: String,
        toGroupId: String?,
        threadId: String,
        replyToId: String?,
        idempotencyKey: String,
        kind: OrchMessageKind,
        priority: OrchMessagePriority,
        body: String,
        payloadJson: String?,
        estopEpoch: Long,
    ): Pair<OrchMessageEntity, Boolean> = seqMutex.withLock {
        val existing = orchDao.getMessageByIdempotencyKey(rootConversationId, idempotencyKey)
        if (existing != null) return@withLock existing to false

        val nextSeq = orchDao.maxRecipientSeq(toAgentId) + 1L
        val entity = OrchMessageEntity(
            id = UUID.randomUUID().toString(),
            rootConversationId = rootConversationId,
            fromAgentId = fromAgentId,
            toAgentId = toAgentId,
            toGroupId = toGroupId,
            threadId = threadId,
            replyToId = replyToId,
            idempotencyKey = idempotencyKey,
            recipientSeq = nextSeq,
            kind = kind.name,
            priority = priority.name,
            body = body,
            payloadJson = payloadJson,
            deliveryState = OrchMessageDeliveryState.PENDING.name,
            estopEpoch = estopEpoch,
            createdAt = clock(),
        )
        val rowId = orchDao.insertMessageIdempotent(entity)
        if (rowId == -1L) {
            val winner = checkNotNull(orchDao.getMessageByIdempotencyKey(rootConversationId, idempotencyKey))
            winner to false
        } else {
            entity to true
        }
    }

    private suspend fun enforceRateLimit(rootConversationId: String, fromAgentId: String) {
        val recent = orchDao.countRecentSentMessages(rootConversationId, fromAgentId, clock() - 60_000L)
        check(recent < MAX_MESSAGES_PER_MINUTE) {
            "Message rate limit exceeded ($recent/$MAX_MESSAGES_PER_MINUTE in last 60s) for agent '$fromAgentId'"
        }
    }

    private fun formatEnvelope(msg: OrchMessageEntity): String = buildString {
        append("[ORCH_MAIL id=").append(msg.id)
        append(" seq=").append(msg.recipientSeq)
        append(" from=").append(msg.fromAgentId)
        msg.toGroupId?.let { append(" group=").append(it) }
        msg.threadId?.let { append(" thread=").append(it) }
        append(" kind=").append(msg.kind)
        append(" priority=").append(msg.priority)
        append("]\n")
        append(msg.body)
        msg.payloadJson?.takeIf(String::isNotBlank)?.let {
            append("\nPayload: ").append(it)
        }
    }

    companion object {
        const val MESSAGE_LEASE_MS = 30_000L
        const val MAX_DELIVERY_ATTEMPTS = 5
        const val MAX_MESSAGES_PER_MINUTE = 40
    }
}
