package com.newoether.agora.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface OrchestrationTaskDao {
    // ── Shared Task DAG & Lease Management ──────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTask(task: OrchTaskEntity)

    @Query("SELECT * FROM orch_tasks WHERE id = :taskId")
    suspend fun getTask(taskId: String): OrchTaskEntity?

    @Query("SELECT * FROM orch_tasks WHERE rootConversationId = :rootId ORDER BY createdAt ASC, id ASC")
    suspend fun listTasks(rootId: String): List<OrchTaskEntity>

    @Query("SELECT * FROM orch_tasks WHERE rootConversationId = :rootId ORDER BY createdAt ASC, id ASC")
    fun observeTasks(rootId: String): Flow<List<OrchTaskEntity>>

    @Query(
        """
        UPDATE orch_tasks
        SET status = 'CLAIMED', assigneeAgentId = :agentId, leaseOwnerId = :agentId,
            leaseExpiresAt = :leaseExpiresAt, attemptCount = attemptCount + 1,
            version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId
            AND (
                status = 'PENDING'
                OR (status IN ('CLAIMED', 'IN_PROGRESS') AND leaseExpiresAt IS NOT NULL AND leaseExpiresAt <= :at)
            )
            AND version = :expectedVersion
            AND attemptCount < maxAttempts
        """
    )
    suspend fun claimTaskCas(
        taskId: String,
        rootId: String,
        agentId: String,
        leaseExpiresAt: Long,
        expectedVersion: Long,
        at: Long,
    ): Int

    @Query(
        """
        UPDATE orch_tasks
        SET leaseExpiresAt = :newLeaseExpiresAt, status = :nextStatus,
            version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId
            AND leaseOwnerId = :agentId AND status IN ('CLAIMED', 'IN_PROGRESS')
            AND leaseExpiresAt IS NOT NULL AND leaseExpiresAt > :at
            AND (:expectedVersion IS NULL OR version = :expectedVersion)
        """
    )
    suspend fun renewTaskLeaseCas(
        taskId: String,
        rootId: String,
        agentId: String,
        nextStatus: String,
        newLeaseExpiresAt: Long,
        expectedVersion: Long? = null,
        at: Long,
    ): Int

    @Query(
        """
        UPDATE orch_tasks
        SET status = 'COMPLETED', leaseOwnerId = NULL, leaseExpiresAt = NULL,
            resultSummary = :resultSummary, resultArtifactKey = :artifactKey,
            version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId
            AND leaseOwnerId = :agentId
            AND status IN ('CLAIMED', 'IN_PROGRESS')
            AND leaseExpiresAt IS NOT NULL AND leaseExpiresAt > :at
            AND (:expectedVersion IS NULL OR version = :expectedVersion)
        """
    )
    suspend fun completeTaskCas(
        taskId: String,
        rootId: String,
        agentId: String,
        resultSummary: String?,
        artifactKey: String?,
        expectedVersion: Long? = null,
        at: Long,
    ): Int

    @Query(
        """
        UPDATE orch_tasks
        SET status = CASE WHEN attemptCount >= maxAttempts THEN 'FAILED' ELSE 'PENDING' END,
            assigneeAgentId = CASE WHEN attemptCount >= maxAttempts THEN assigneeAgentId ELSE NULL END,
            leaseOwnerId = NULL, leaseExpiresAt = NULL,
            errorText = :errorText, version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId
            AND status IN ('CLAIMED', 'IN_PROGRESS')
            AND (
                :forceReclaim = 1
                OR (
                    leaseOwnerId = :agentId
                    AND leaseExpiresAt IS NOT NULL AND leaseExpiresAt > :at
                    AND (:expectedVersion IS NULL OR version = :expectedVersion)
                )
            )
        """
    )
    suspend fun releaseOrFailTaskCas(
        taskId: String,
        rootId: String,
        agentId: String?,
        errorText: String?,
        forceReclaim: Int,
        expectedVersion: Long? = null,
        at: Long,
    ): Int

    @Query(
        """
        UPDATE orch_tasks
        SET status = 'CANCELLED', errorText = :errorText, version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId AND status = 'BLOCKED'
        """
    )
    suspend fun cancelBlockedTaskCas(taskId: String, rootId: String, errorText: String, at: Long): Int

    @Query(
        """
        SELECT * FROM orch_tasks
        WHERE rootConversationId = :rootId
            AND status IN ('CLAIMED', 'IN_PROGRESS')
            AND leaseExpiresAt IS NOT NULL AND leaseExpiresAt <= :now
        """
    )
    suspend fun findExpiredLeaseTasks(rootId: String, now: Long): List<OrchTaskEntity>

    @Query(
        """
        UPDATE orch_tasks
        SET status = 'PENDING', version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId AND status = 'BLOCKED'
        """
    )
    suspend fun unblockTaskCas(taskId: String, rootId: String, at: Long): Int

    // ── Blackboard Artifacts ────────────────────────────────────────────────────────────────

    @Query("SELECT * FROM orch_artifacts WHERE rootConversationId = :rootId AND artifactKey = :key")
    suspend fun getArtifact(rootId: String, key: String): OrchArtifactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertArtifact(artifact: OrchArtifactEntity)

    @Query("SELECT * FROM orch_artifacts WHERE rootConversationId = :rootId ORDER BY updatedAt DESC")
    suspend fun listArtifacts(rootId: String): List<OrchArtifactEntity>

    // ── Dynamic Event Log & Subscriptions ───────────────────────────────────────────────────

    @Insert
    suspend fun insertEvent(event: OrchEventEntity): Long

    @Query("SELECT * FROM orch_events WHERE rootConversationId = :rootId AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun listEventsAfter(rootId: String, afterId: Long, limit: Int = 100): List<OrchEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSubscription(subscription: OrchSubscriptionEntity)

    @Query(
        """
        SELECT * FROM orch_subscriptions
        WHERE rootConversationId = :rootId AND active = 1 AND estopEpoch = :estopEpoch
        """
    )
    suspend fun listActiveSubscriptions(rootId: String, estopEpoch: Long): List<OrchSubscriptionEntity>

    @Query("SELECT * FROM orch_subscriptions WHERE subscriberAgentId = :agentId AND active = 1")
    suspend fun listAgentSubscriptions(agentId: String): List<OrchSubscriptionEntity>

    @Query(
        """
        UPDATE orch_subscriptions
        SET active = CASE WHEN oneShot = 1 THEN 0 ELSE active END,
            lastTriggeredEventId = :eventId
        WHERE id = :subscriptionId AND active = 1 AND lastTriggeredEventId < :eventId
        """
    )
    suspend fun markSubscriptionTriggeredCas(subscriptionId: String, eventId: Long): Int

    @Query("UPDATE orch_subscriptions SET active = 0 WHERE id = :subscriptionId AND subscriberAgentId = :agentId")
    suspend fun cancelSubscription(subscriptionId: String, agentId: String): Int

    @Query("UPDATE orch_subscriptions SET active = 0 WHERE rootConversationId = :rootId")
    suspend fun deactivateAllOrgSubscriptions(rootId: String): Int

    // ── Resource Locks (File / Path Conflict Prevention) ────────────────────────────────────

    @Query("DELETE FROM orch_resource_locks WHERE rootConversationId = :rootId AND leaseExpiresAt <= :now")
    suspend fun pruneExpiredResourceLocks(rootId: String, now: Long): Int

    @Query("SELECT * FROM orch_resource_locks WHERE rootConversationId = :rootId AND leaseExpiresAt > :now")
    suspend fun listActiveResourceLocks(rootId: String, now: Long): List<OrchResourceLockEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertResourceLock(lock: OrchResourceLockEntity)

    @Query("DELETE FROM orch_resource_locks WHERE id = :lockId AND ownerAgentId = :ownerAgentId")
    suspend fun releaseResourceLock(lockId: String, ownerAgentId: String): Int

    @Query("DELETE FROM orch_resource_locks WHERE ownerAgentId = :ownerAgentId")
    suspend fun releaseAllAgentResourceLocks(ownerAgentId: String): Int

    // ── Reactive UI Observers ───────────────────────────────────────────────────────────────

    @Query("SELECT * FROM orch_artifacts WHERE rootConversationId = :rootId ORDER BY updatedAt DESC")
    fun observeArtifacts(rootId: String): Flow<List<OrchArtifactEntity>>

    @Query("SELECT * FROM orch_resource_locks WHERE rootConversationId = :rootId ORDER BY acquiredAt DESC")
    fun observeResourceLocks(rootId: String): Flow<List<OrchResourceLockEntity>>

    @Query("SELECT * FROM orch_events WHERE rootConversationId = :rootId ORDER BY id DESC LIMIT :limit")
    fun observeRecentEvents(rootId: String, limit: Int = 30): Flow<List<OrchEventEntity>>

    // ── Group / Agent Purge Cleanup ─────────────────────────────────────────────────────────

    @Query("DELETE FROM orch_tasks WHERE rootConversationId = :rootId AND groupId = :groupId")
    suspend fun deleteTasksByGroup(rootId: String, groupId: String): Int

    @Query("DELETE FROM orch_tasks WHERE rootConversationId = :rootId AND (assigneeAgentId IN (:agentIds) OR createdByAgentId IN (:agentIds))")
    suspend fun deleteTasksByAgents(rootId: String, agentIds: List<String>): Int

    @Query("DELETE FROM orch_artifacts WHERE rootConversationId = :rootId AND groupId = :groupId")
    suspend fun deleteArtifactsByGroup(rootId: String, groupId: String): Int

    @Query("DELETE FROM orch_artifacts WHERE rootConversationId = :rootId AND authorAgentId IN (:agentIds)")
    suspend fun deleteArtifactsByAuthors(rootId: String, agentIds: List<String>): Int

    @Query("DELETE FROM orch_subscriptions WHERE rootConversationId = :rootId AND filterGroupId = :groupId")
    suspend fun deleteSubscriptionsByGroup(rootId: String, groupId: String): Int

    @Query("DELETE FROM orch_subscriptions WHERE rootConversationId = :rootId AND subscriberAgentId IN (:agentIds)")
    suspend fun deleteSubscriptionsByAgents(rootId: String, agentIds: List<String>): Int

    @Query("SELECT * FROM orch_tasks WHERE rootConversationId = :rootId AND (leaseOwnerId = :agentId OR assigneeAgentId = :agentId) AND status IN ('CLAIMED', 'IN_PROGRESS')")
    suspend fun listActiveTasksByAgent(rootId: String, agentId: String): List<OrchTaskEntity>

    @Query(
        """
        UPDATE orch_tasks
        SET status = 'PENDING', assigneeAgentId = NULL, leaseOwnerId = NULL, leaseExpiresAt = NULL,
            errorText = :reason, version = version + 1, updatedAt = :at
        WHERE id = :taskId AND rootConversationId = :rootId AND status IN ('CLAIMED', 'IN_PROGRESS')
        """
    )
    suspend fun releaseTaskLeaseCas(taskId: String, rootId: String, reason: String?, at: Long): Int

    @Query("SELECT COUNT(*) FROM orch_tasks WHERE rootConversationId = :rootId AND groupId = :groupId")
    suspend fun countTasksByGroup(rootId: String, groupId: String): Int

    @Query("SELECT COUNT(*) FROM orch_tasks WHERE rootConversationId = :rootId AND (assigneeAgentId IN (:agentIds) OR createdByAgentId IN (:agentIds))")
    suspend fun countTasksByAgents(rootId: String, agentIds: List<String>): Int

    @Query("SELECT COUNT(*) FROM orch_artifacts WHERE rootConversationId = :rootId AND groupId = :groupId")
    suspend fun countArtifactsByGroup(rootId: String, groupId: String): Int

    @Query("SELECT COUNT(*) FROM orch_artifacts WHERE rootConversationId = :rootId AND authorAgentId IN (:agentIds)")
    suspend fun countArtifactsByAuthors(rootId: String, agentIds: List<String>): Int

    @Query("SELECT COUNT(*) FROM orch_subscriptions WHERE rootConversationId = :rootId AND filterGroupId = :groupId")
    suspend fun countSubscriptionsByGroup(rootId: String, groupId: String): Int

    @Query("SELECT COUNT(*) FROM orch_subscriptions WHERE rootConversationId = :rootId AND subscriberAgentId IN (:agentIds)")
    suspend fun countSubscriptionsByAgents(rootId: String, agentIds: List<String>): Int

    @Query("DELETE FROM orch_tasks WHERE rootConversationId = :rootId")
    suspend fun deleteAllTasksForOrg(rootId: String): Int

    @Query("DELETE FROM orch_artifacts WHERE rootConversationId = :rootId")
    suspend fun deleteAllArtifactsForOrg(rootId: String): Int

    @Query("DELETE FROM orch_subscriptions WHERE rootConversationId = :rootId")
    suspend fun deleteAllSubscriptionsForOrg(rootId: String): Int

    @Query("DELETE FROM orch_resource_locks WHERE rootConversationId = :rootId")
    suspend fun deleteAllResourceLocksForOrg(rootId: String): Int

    @Query("DELETE FROM orch_events WHERE rootConversationId = :rootId")
    suspend fun deleteAllEventsForOrg(rootId: String): Int
}
