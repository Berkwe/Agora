package com.newoether.agora.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable organization scope anchored to a root conversation.
 * [estopEpoch] is a monotonic fencing token incremented on every E-Stop and Resume so
 * stale timers, subscriptions, or queued wakeups from prior epochs are deterministically dropped.
 */
@Entity(
    tableName = "orch_orgs",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class OrchOrgEntity(
    @PrimaryKey val rootConversationId: String,
    val estopped: Boolean = false,
    val estopEpoch: Long = 0L,
    val estopReason: String? = null,
    val maxDepth: Int = 3,
    val maxConcurrent: Int = 4,
    val maxTotalAgents: Int = 16,
    val budgetTokens: Long = 0L,
    val spentTokens: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

/**
 * Persistent actor identity, capability boundary, lifecycle state, and budget ledger for one agent.
 * Separate from [ChatEntity] to preserve backward compatibility with existing chat backup/queries.
 */
@Entity(
    tableName = "orch_agents",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId"]),
        Index(value = ["parentConversationId"]),
        Index(value = ["rootConversationId", "lifecycleState"]),
    ],
)
data class OrchAgentEntity(
    @PrimaryKey val conversationId: String,
    val rootConversationId: String,
    val parentConversationId: String? = null,
    val name: String,
    val role: String = "worker",
    val depth: Int = 0,
    val canSpawn: Boolean = false,
    val canInspectPeers: Boolean = false,
    val canSteerDescendants: Boolean = false,
    val allowedToolGroupsJson: String = "[]",
    val writablePathPrefixesJson: String = "[]",
    val lifecycleState: String = "IDLE",
    val sleepReason: String? = null,
    val budgetTokens: Long = 0L,
    val spentTokens: Long = 0L,
    val turnsUsed: Int = 0,
    val maxTurns: Int = 0,
    val lastHeartbeatAt: Long = System.currentTimeMillis(),
    val createdAt: Long = lastHeartbeatAt,
    val updatedAt: Long = lastHeartbeatAt,
)

/** Dynamic agent team/squad created at runtime within an organization. */
@Entity(
    tableName = "orch_groups",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId"]),
        Index(value = ["rootConversationId", "name"], unique = true),
    ],
)
data class OrchGroupEntity(
    @PrimaryKey val id: String,
    val rootConversationId: String,
    val name: String,
    val description: String = "",
    val leadAgentId: String? = null,
    val budgetTokens: Long = 0L,
    val spentTokens: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
)

/** Membership join table allowing an agent to belong to zero, one, or multiple dynamic groups. */
@Entity(
    tableName = "orch_group_members",
    primaryKeys = ["groupId", "agentId"],
    foreignKeys = [
        ForeignKey(
            entity = OrchGroupEntity::class,
            parentColumns = ["id"],
            childColumns = ["groupId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId"]),
        Index(value = ["agentId"]),
    ],
)
data class OrchGroupMemberEntity(
    val groupId: String,
    val agentId: String,
    val rootConversationId: String,
    val memberRole: String = "member",
    val joinedAt: Long = System.currentTimeMillis(),
)

/**
 * Durable inter-agent mailbox with idempotency fencing, per-recipient monotonic ordering,
 * and 2-phase delivery/acknowledgement (`PENDING -> LEASED -> DELIVERED -> ACKED | DEAD_LETTER`).
 */
@Entity(
    tableName = "orch_messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId", "idempotencyKey"], unique = true),
        Index(value = ["toAgentId", "deliveryState", "recipientSeq"]),
        Index(value = ["rootConversationId", "threadId"]),
    ],
)
data class OrchMessageEntity(
    @PrimaryKey val id: String,
    val rootConversationId: String,
    val fromAgentId: String,
    val toAgentId: String,
    val toGroupId: String? = null,
    val threadId: String? = null,
    val replyToId: String? = null,
    val idempotencyKey: String,
    val recipientSeq: Long,
    val kind: String = "DIRECT",
    val priority: String = "NORMAL",
    val body: String,
    val payloadJson: String? = null,
    val deliveryState: String = "PENDING",
    val deliveryAttempts: Int = 0,
    val leaseOwner: String? = null,
    val leaseExpiresAt: Long? = null,
    val estopEpoch: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val deliveredAt: Long? = null,
    val ackedAt: Long? = null,
)

/**
 * Shared DAG task with optimistic CAS [version], lease-based ownership ([leaseOwnerId],
 * [leaseExpiresAt]), automatic dependency unblocking, and bounded retry reclamation.
 */
@Entity(
    tableName = "orch_tasks",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId", "status"]),
        Index(value = ["rootConversationId", "groupId"]),
        Index(value = ["assigneeAgentId", "status"]),
        Index(value = ["status", "leaseExpiresAt"]),
    ],
)
data class OrchTaskEntity(
    @PrimaryKey val id: String,
    val rootConversationId: String,
    val groupId: String? = null,
    val title: String,
    val description: String = "",
    val acceptanceCriteria: String? = null,
    val status: String = "PENDING",
    val assigneeAgentId: String? = null,
    val leaseOwnerId: String? = null,
    val leaseExpiresAt: Long? = null,
    val attemptCount: Int = 0,
    val maxAttempts: Int = 3,
    val dependsOnJson: String = "[]",
    val resultSummary: String? = null,
    val resultArtifactKey: String? = null,
    val errorText: String? = null,
    val version: Long = 0L,
    val createdByAgentId: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

/** Shared versioned blackboard artifact so agents pass lightweight keys instead of raw dumps. */
@Entity(
    tableName = "orch_artifacts",
    primaryKeys = ["rootConversationId", "artifactKey"],
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["rootConversationId", "groupId"])],
)
data class OrchArtifactEntity(
    val rootConversationId: String,
    val artifactKey: String,
    val version: Long = 1L,
    val authorAgentId: String,
    val groupId: String? = null,
    val contentType: String = "text/markdown",
    val content: String,
    val summary: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Dynamic event subscription enabling context-preserving sleep & deterministic runtime wakeups. */
@Entity(
    tableName = "orch_subscriptions",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId", "active"]),
        Index(value = ["subscriberAgentId", "active"]),
    ],
)
data class OrchSubscriptionEntity(
    @PrimaryKey val id: String,
    val rootConversationId: String,
    val subscriberAgentId: String,
    val eventTypesJson: String,
    val filterTaskId: String? = null,
    val filterGroupId: String? = null,
    val filterSenderId: String? = null,
    val filterArtifactKey: String? = null,
    val wakePrompt: String? = null,
    val oneShot: Boolean = true,
    val active: Boolean = true,
    val estopEpoch: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val lastTriggeredEventId: Long = 0L,
)

/** Durable append-only orchestration event log for observability, crash recovery, and triggers. */
@Entity(
    tableName = "orch_events",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId", "id"]),
        Index(value = ["rootConversationId", "eventType"]),
    ],
)
data class OrchEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val rootConversationId: String,
    val eventType: String,
    val actorAgentId: String? = null,
    val targetAgentId: String? = null,
    val groupId: String? = null,
    val taskId: String? = null,
    val artifactKey: String? = null,
    val payloadJson: String? = null,
    val estopEpoch: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
)

/** Cooperative + runtime-enforced path/resource lease to prevent concurrent edit conflicts. */
@Entity(
    tableName = "orch_resource_locks",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["rootConversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["rootConversationId", "resourcePath"]),
        Index(value = ["ownerAgentId"]),
        Index(value = ["leaseExpiresAt"]),
    ],
)
data class OrchResourceLockEntity(
    @PrimaryKey val id: String,
    val rootConversationId: String,
    val resourcePath: String,
    val mode: String = "WRITE",
    val ownerAgentId: String,
    val leaseExpiresAt: Long,
    val acquiredAt: Long = System.currentTimeMillis(),
)
