package com.newoether.agora.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface OrchestrationDao {
    // ── Orgs & E-Stop Fencing ───────────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOrgIfAbsent(org: OrchOrgEntity): Long

    @Query("SELECT * FROM orch_orgs WHERE rootConversationId = :rootId")
    suspend fun getOrg(rootId: String): OrchOrgEntity?

    @Query("SELECT * FROM orch_orgs WHERE rootConversationId = :rootId")
    fun observeOrg(rootId: String): Flow<OrchOrgEntity?>

    @Query("SELECT * FROM orch_orgs WHERE estopped = 0")
    suspend fun listActiveOrgs(): List<OrchOrgEntity>

    @Query(
        """
        UPDATE orch_orgs
        SET estopped = 1, estopEpoch = estopEpoch + 1, estopReason = :reason, updatedAt = :at
        WHERE rootConversationId = :rootId
        """
    )
    suspend fun latchEstop(rootId: String, reason: String?, at: Long): Int

    @Query(
        """
        UPDATE orch_orgs
        SET estopped = 0, estopEpoch = estopEpoch + 1, estopReason = NULL, updatedAt = :at
        WHERE rootConversationId = :rootId AND estopped = 1
        """
    )
    suspend fun resumeOrg(rootId: String, at: Long): Int

    @Query(
        """
        UPDATE orch_orgs
        SET spentTokens = spentTokens + :delta, updatedAt = :at
        WHERE rootConversationId = :rootId
        """
    )
    suspend fun addOrgSpentTokens(rootId: String, delta: Long, at: Long): Int

    // ── Agents ──────────────────────────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAgent(agent: OrchAgentEntity)

    @Query("SELECT * FROM orch_agents WHERE conversationId = :agentId")
    suspend fun getAgent(agentId: String): OrchAgentEntity?

    @Query("SELECT * FROM orch_agents WHERE conversationId = :agentId")
    fun observeAgent(agentId: String): Flow<OrchAgentEntity?>

    @Query("SELECT * FROM orch_agents WHERE rootConversationId = :rootId ORDER BY depth, createdAt, conversationId")
    suspend fun listAgents(rootId: String): List<OrchAgentEntity>

    @Query("SELECT * FROM orch_agents WHERE rootConversationId = :rootId ORDER BY depth, createdAt, conversationId")
    fun observeAgents(rootId: String): Flow<List<OrchAgentEntity>>

    @Query("SELECT COUNT(*) FROM orch_agents WHERE rootConversationId = :rootId AND depth > 0")
    suspend fun countNonRootAgents(rootId: String): Int

    @Query(
        """
        UPDATE orch_agents
        SET lifecycleState = :nextState, sleepReason = :sleepReason, updatedAt = :at
        WHERE conversationId = :agentId AND lifecycleState IN (:allowedFrom)
        """
    )
    suspend fun transitionAgentStateCas(
        agentId: String,
        allowedFrom: List<String>,
        nextState: String,
        sleepReason: String? = null,
        at: Long,
    ): Int

    @Query(
        """
        UPDATE orch_agents
        SET lifecycleState = :nextState, sleepReason = :sleepReason, updatedAt = :at
        WHERE conversationId = :agentId
        """
    )
    suspend fun setAgentState(agentId: String, nextState: String, sleepReason: String? = null, at: Long): Int

    @Query("UPDATE orch_agents SET lastHeartbeatAt = :at, updatedAt = :at WHERE conversationId = :agentId")
    suspend fun touchAgentHeartbeat(agentId: String, at: Long): Int

    @Query(
        """
        UPDATE orch_agents
        SET spentTokens = spentTokens + :tokenDelta, turnsUsed = turnsUsed + :turnDelta, updatedAt = :at
        WHERE conversationId = :agentId
        """
    )
    suspend fun addAgentUsage(agentId: String, tokenDelta: Long, turnDelta: Int, at: Long): Int

    @Query(
        """
        UPDATE orch_agents
        SET lifecycleState = 'ESTOPPED', sleepReason = :reason, updatedAt = :at
        WHERE rootConversationId = :rootId AND depth > 0
        """
    )
    suspend fun markOrgWorkersEstopped(rootId: String, reason: String?, at: Long): Int

    @Query(
        """
        SELECT * FROM orch_agents
        WHERE rootConversationId = :rootId AND lifecycleState = 'RUNNING' AND lastHeartbeatAt < :staleBefore
        """
    )
    suspend fun findStalledAgents(rootId: String, staleBefore: Long): List<OrchAgentEntity>

    // ── Groups ──────────────────────────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGroup(group: OrchGroupEntity)

    @Query("SELECT * FROM orch_groups WHERE id = :groupId")
    suspend fun getGroup(groupId: String): OrchGroupEntity?

    @Query("SELECT * FROM orch_groups WHERE rootConversationId = :rootId AND name = :name")
    suspend fun getGroupByName(rootId: String, name: String): OrchGroupEntity?

    @Query("SELECT * FROM orch_groups WHERE rootConversationId = :rootId ORDER BY createdAt, name")
    suspend fun listGroups(rootId: String): List<OrchGroupEntity>

    @Query("SELECT * FROM orch_groups WHERE rootConversationId = :rootId ORDER BY createdAt, name")
    fun observeGroups(rootId: String): Flow<List<OrchGroupEntity>>

    @Query(
        """
        SELECT m.* FROM orch_group_members m
        INNER JOIN orch_groups g ON g.id = m.groupId
        WHERE g.rootConversationId = :rootId
        ORDER BY m.joinedAt ASC, m.agentId ASC
        """
    )
    fun observeGroupMembersForOrg(rootId: String): Flow<List<OrchGroupMemberEntity>>

    @Query("SELECT * FROM orch_messages WHERE rootConversationId = :rootId ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecentMessagesForOrg(rootId: String, limit: Int = 30): Flow<List<OrchMessageEntity>>

    @Query("UPDATE orch_groups SET leadAgentId = :leadAgentId WHERE id = :groupId")
    suspend fun updateGroupLead(groupId: String, leadAgentId: String?): Int

    @Query("UPDATE orch_groups SET spentTokens = spentTokens + :delta WHERE id = :groupId")
    suspend fun addGroupSpentTokens(groupId: String, delta: Long): Int

    @Query("DELETE FROM orch_groups WHERE id = :groupId AND rootConversationId = :rootId")
    suspend fun deleteGroup(groupId: String, rootId: String): Int

    @Query("DELETE FROM orch_group_members WHERE groupId = :groupId")
    suspend fun deleteGroupMembers(groupId: String): Int

    @Query("DELETE FROM orch_group_members WHERE agentId = :agentId")
    suspend fun deleteAgentGroupMemberships(agentId: String): Int

    @Query("DELETE FROM orch_agents WHERE conversationId = :agentId AND depth > 0")
    suspend fun deleteNonRootAgent(agentId: String): Int

    @Query("DELETE FROM orch_messages WHERE rootConversationId = :rootId AND toGroupId = :groupId")
    suspend fun deleteMessagesByGroup(rootId: String, groupId: String): Int

    @Query("DELETE FROM orch_messages WHERE rootConversationId = :rootId AND (fromAgentId IN (:agentIds) OR toAgentId IN (:agentIds))")
    suspend fun deleteMessagesByAgents(rootId: String, agentIds: List<String>): Int

    @Query(
        """
        UPDATE orch_agents
        SET lifecycleState = :nextState, sleepReason = :sleepReason, updatedAt = :at
        WHERE depth > 0 AND conversationId IN (
            SELECT agentId FROM orch_group_members WHERE groupId = :groupId
        )
        """
    )
    suspend fun setGroupWorkersState(groupId: String, nextState: String, sleepReason: String?, at: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGroupMember(member: OrchGroupMemberEntity)

    @Query("DELETE FROM orch_group_members WHERE groupId = :groupId AND agentId = :agentId")
    suspend fun removeGroupMember(groupId: String, agentId: String): Int

    @Query("SELECT agentId FROM orch_group_members WHERE groupId = :groupId ORDER BY joinedAt, agentId")
    suspend fun listGroupMemberIds(groupId: String): List<String>

    @Query("SELECT groupId FROM orch_group_members WHERE agentId = :agentId")
    suspend fun listAgentGroupIds(agentId: String): List<String>

    // ── Durable Mailbox (Idempotency, Ordering, 2-Phase Delivery) ──────────────────────────

    @Query("SELECT COALESCE(MAX(recipientSeq), 0) FROM orch_messages WHERE toAgentId = :toAgentId")
    suspend fun maxRecipientSeq(toAgentId: String): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessageIdempotent(message: OrchMessageEntity): Long

    @Query("SELECT * FROM orch_messages WHERE rootConversationId = :rootId AND idempotencyKey = :key LIMIT 1")
    suspend fun getMessageByIdempotencyKey(rootId: String, key: String): OrchMessageEntity?

    @Query("SELECT * FROM orch_messages WHERE id = :messageId")
    suspend fun getMessage(messageId: String): OrchMessageEntity?

    @Query(
        """
        SELECT * FROM orch_messages
        WHERE toAgentId = :agentId
            AND (deliveryState = 'PENDING' OR (deliveryState = 'LEASED' AND leaseExpiresAt <= :now))
        ORDER BY
            CASE priority WHEN 'URGENT' THEN 3 WHEN 'HIGH' THEN 2 WHEN 'NORMAL' THEN 1 ELSE 0 END DESC,
            recipientSeq ASC
        LIMIT :limit
        """
    )
    suspend fun listDeliverableMessages(agentId: String, now: Long, limit: Int = 20): List<OrchMessageEntity>

    @Query(
        """
        UPDATE orch_messages
        SET deliveryState = 'LEASED', leaseOwner = :leaseOwner, leaseExpiresAt = :leaseExpiresAt,
            deliveryAttempts = deliveryAttempts + 1
        WHERE id = :messageId
            AND (deliveryState = 'PENDING' OR (deliveryState = 'LEASED' AND leaseExpiresAt <= :now))
        """
    )
    suspend fun leaseMessageCas(
        messageId: String,
        leaseOwner: String,
        leaseExpiresAt: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE orch_messages
        SET deliveryState = 'DELIVERED', deliveredAt = :at, leaseOwner = NULL, leaseExpiresAt = NULL
        WHERE id = :messageId AND deliveryState = 'LEASED' AND leaseOwner = :leaseOwner
        """
    )
    suspend fun markMessageDelivered(messageId: String, leaseOwner: String, at: Long): Int

    @Query(
        """
        UPDATE orch_messages
        SET deliveryState = 'ACKED', ackedAt = :at
        WHERE id = :messageId AND toAgentId = :agentId AND deliveryState IN ('PENDING', 'LEASED', 'DELIVERED')
        """
    )
    suspend fun ackMessage(messageId: String, agentId: String, at: Long): Int

    @Query(
        """
        UPDATE orch_messages
        SET deliveryState = 'DEAD_LETTER', leaseOwner = NULL, leaseExpiresAt = NULL
        WHERE id = :messageId AND deliveryAttempts >= :maxAttempts
        """
    )
    suspend fun deadLetterMessage(messageId: String, maxAttempts: Int): Int

    @Query(
        """
        SELECT * FROM orch_messages
        WHERE toAgentId = :agentId AND deliveryState != 'ACKED'
        ORDER BY recipientSeq ASC
        LIMIT :limit
        """
    )
    suspend fun readInbox(agentId: String, limit: Int = 30): List<OrchMessageEntity>

    @Query(
        """
        SELECT * FROM orch_messages
        WHERE rootConversationId = :rootId AND threadId = :threadId
        ORDER BY createdAt ASC, recipientSeq ASC
        LIMIT :limit
        """
    )
    suspend fun readThread(rootId: String, threadId: String, limit: Int = 50): List<OrchMessageEntity>

    @Query(
        """
        SELECT COUNT(*) FROM orch_messages
        WHERE rootConversationId = :rootId AND fromAgentId = :fromAgentId AND createdAt >= :since
        """
    )
    suspend fun countRecentSentMessages(rootId: String, fromAgentId: String, since: Long): Int

    @Query("SELECT COUNT(*) FROM orch_messages WHERE toAgentId = :agentId AND deliveryState NOT IN ('ACKED', 'DEAD_LETTER')")
    suspend fun countUndeliveredMessages(agentId: String): Int

    @Query("SELECT COUNT(*) FROM orch_messages WHERE rootConversationId = :rootId AND toGroupId = :groupId")
    suspend fun countMessagesByGroup(rootId: String, groupId: String): Int

    @Query("SELECT COUNT(*) FROM orch_messages WHERE rootConversationId = :rootId AND (fromAgentId IN (:agentIds) OR toAgentId IN (:agentIds))")
    suspend fun countMessagesByAgents(rootId: String, agentIds: List<String>): Int

    @Query(
        """
        DELETE FROM orch_messages
        WHERE rootConversationId = :rootId
            AND fromAgentId NOT IN (SELECT conversationId FROM orch_agents WHERE rootConversationId = :rootId)
            AND toAgentId NOT IN (SELECT conversationId FROM orch_agents WHERE rootConversationId = :rootId)
            AND (toGroupId IS NULL OR toGroupId NOT IN (SELECT id FROM orch_groups WHERE rootConversationId = :rootId))
        """
    )
    suspend fun deleteOrphanedMessages(rootId: String): Int

    @Query("DELETE FROM orch_group_members WHERE groupId IN (SELECT id FROM orch_groups WHERE rootConversationId = :rootId)")
    suspend fun deleteAllGroupMembersForOrg(rootId: String): Int

    @Query("DELETE FROM orch_groups WHERE rootConversationId = :rootId")
    suspend fun deleteAllGroupsForOrg(rootId: String): Int

    @Query("DELETE FROM orch_messages WHERE rootConversationId = :rootId")
    suspend fun deleteAllMessagesForOrg(rootId: String): Int

    @Query("DELETE FROM orch_agents WHERE rootConversationId = :rootId")
    suspend fun deleteAllAgentsForOrg(rootId: String): Int

    @Query("DELETE FROM orch_orgs WHERE rootConversationId = :rootId")
    suspend fun deleteOrg(rootId: String): Int
}
