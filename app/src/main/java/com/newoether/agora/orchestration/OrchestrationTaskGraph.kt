package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchArtifactEntity
import com.newoether.agora.data.local.OrchTaskEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.model.OrchBudgetPolicy
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.model.OrchTaskStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Shared DAG Task Graph + Lease-Based Ownership + Versioned Blackboard Artifacts.
 *
 * Guarantees acyclic dependencies, atomic CAS claiming with lease expiry, automatic
 * reclamation of failed/crashed agents' tasks, and transactional dependency unblocking
 * that deterministically wakes subscribed agents via [OrchestrationEventBus].
 */
class OrchestrationTaskGraph(
    private val orchDao: OrchestrationDao,
    private val taskDao: OrchestrationTaskDao,
    private val eventBus: OrchestrationEventBus,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val graphMutex = Mutex()

    suspend fun createTask(
        rootConversationId: String,
        createdByAgentId: String,
        title: String,
        description: String = "",
        groupId: String? = null,
        acceptanceCriteria: String? = null,
        dependsOnIds: List<String> = emptyList(),
        maxAttempts: Int = 3,
    ): OrchTaskEntity = graphMutex.withLock {
        require(title.isNotBlank()) { "Task title is required" }
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped" }

        val existing = taskDao.listTasks(rootConversationId).associateBy { it.id }
        val deps = dependsOnIds.map(String::trim).filter(String::isNotBlank).distinct()
        deps.forEach { depId ->
            val dep = existing[depId]
                ?: throw IllegalArgumentException("Dependency task '$depId' does not exist in this organization")
            require(dep.status != OrchTaskStatus.FAILED.name && dep.status != OrchTaskStatus.CANCELLED.name) {
                "Cannot create task depending on terminal ${dep.status} task '$depId'"
            }
        }

        val id = UUID.randomUUID().toString()
        val allDepsDone = deps.all { existing.getValue(it).status == OrchTaskStatus.COMPLETED.name }
        val initialStatus = if (allDepsDone) OrchTaskStatus.PENDING.name else OrchTaskStatus.BLOCKED.name
        val now = clock()

        val task = OrchTaskEntity(
            id = id,
            rootConversationId = rootConversationId,
            groupId = groupId?.takeIf(String::isNotBlank),
            title = title.trim(),
            description = description.trim(),
            acceptanceCriteria = acceptanceCriteria?.takeIf(String::isNotBlank),
            status = initialStatus,
            attemptCount = 0,
            maxAttempts = maxAttempts.coerceIn(1, 10),
            dependsOnJson = OrchestrationPolicy.encodeStrings(deps),
            createdByAgentId = createdByAgentId,
            createdAt = now,
            updatedAt = now,
        )
        taskDao.insertTask(task)
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.TASK_CREATED,
            actorAgentId = createdByAgentId,
            groupId = task.groupId,
            taskId = task.id,
            payloadJson = """{"title":${quote(task.title)},"status":"${task.status}"}""",
        )
        if (allDepsDone) {
            eventBus.publish(
                rootConversationId = rootConversationId,
                eventType = OrchEventType.TASK_UNBLOCKED,
                actorAgentId = createdByAgentId,
                groupId = task.groupId,
                taskId = task.id,
                payloadJson = """{"title":${quote(task.title)}}""",
            )
        }
        task
    }

    suspend fun claimTask(
        rootConversationId: String,
        taskId: String,
        agentId: String,
        leaseMs: Long = OrchBudgetPolicy.DEFAULT_TASK_LEASE_MS,
    ): OrchTaskEntity = graphMutex.withLock {
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped" }
        val task = checkNotNull(taskDao.getTask(taskId)) { "Task '$taskId' not found" }
        check(task.rootConversationId == rootConversationId) { "Task belongs to another organization" }
        val now = clock()
        val existingLeaseExpiry = task.leaseExpiresAt
        val leaseExpired = task.status in setOf(OrchTaskStatus.CLAIMED.name, OrchTaskStatus.IN_PROGRESS.name) &&
            existingLeaseExpiry != null && existingLeaseExpiry <= now
        if (leaseExpired && task.attemptCount >= task.maxAttempts) {
            reclaimExpiredTaskLocked(rootConversationId, task, now)
            throw IllegalStateException("Task '$taskId' lease expired on final attempt (${task.attemptCount}/${task.maxAttempts}) and transitioned to FAILED")
        }
        check(task.status == OrchTaskStatus.PENDING.name || leaseExpired) {
            "Task '$taskId' cannot be claimed in status ${task.status}"
        }
        val expiresAt = now + leaseMs.coerceIn(500L, 1_800_000L)
        val updated = taskDao.claimTaskCas(
            taskId = taskId,
            rootId = rootConversationId,
            agentId = agentId,
            leaseExpiresAt = expiresAt,
            expectedVersion = task.version,
            at = now,
        )
        check(updated == 1) { "Task '$taskId' claim conflict (already claimed or max attempts reached)" }
        val claimed = checkNotNull(taskDao.getTask(taskId))
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.TASK_CLAIMED,
            actorAgentId = agentId,
            groupId = claimed.groupId,
            taskId = claimed.id,
            payloadJson = """{"lease_expires_at":$expiresAt,"attempt":${claimed.attemptCount},"lease_generation":${claimed.version}}""",
        )
        claimed
    }

    suspend fun renewLease(
        rootConversationId: String,
        taskId: String,
        agentId: String,
        inProgress: Boolean = true,
        leaseMs: Long = OrchBudgetPolicy.DEFAULT_TASK_LEASE_MS,
        expectedLeaseGeneration: Long? = null,
    ): Boolean = graphMutex.withLock {
        val org = orchDao.getOrg(rootConversationId) ?: return@withLock false
        if (org.estopped) return@withLock false
        val now = clock()
        val nextStatus = if (inProgress) OrchTaskStatus.IN_PROGRESS.name else OrchTaskStatus.CLAIMED.name
        taskDao.renewTaskLeaseCas(
            taskId = taskId,
            rootId = rootConversationId,
            agentId = agentId,
            nextStatus = nextStatus,
            newLeaseExpiresAt = now + leaseMs.coerceIn(500L, 1_800_000L),
            expectedVersion = expectedLeaseGeneration,
            at = now,
        ) == 1
    }

    suspend fun completeTask(
        rootConversationId: String,
        taskId: String,
        agentId: String,
        resultSummary: String?,
        resultArtifactKey: String? = null,
        expectedLeaseGeneration: Long? = null,
    ): List<String> = graphMutex.withLock {
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped" }
        val now = clock()
        val updated = taskDao.completeTaskCas(
            taskId = taskId,
            rootId = rootConversationId,
            agentId = agentId,
            resultSummary = resultSummary,
            artifactKey = resultArtifactKey?.takeIf(String::isNotBlank),
            expectedVersion = expectedLeaseGeneration,
            at = now,
        )
        check(updated == 1) {
            "Task '$taskId' could not be completed by '$agentId' (lease expired, generation mismatch, or not lease owner)"
        }

        val completedTask = checkNotNull(taskDao.getTask(taskId))
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.TASK_COMPLETED,
            actorAgentId = agentId,
            groupId = completedTask.groupId,
            taskId = taskId,
            artifactKey = completedTask.resultArtifactKey,
            payloadJson = """{"title":${quote(completedTask.title)},"summary":${quote(resultSummary.orEmpty())}}""",
        )

        // Deterministically unblock any BLOCKED downstream tasks whose dependencies are now all COMPLETED.
        val allTasks = taskDao.listTasks(rootConversationId)
        val byId = allTasks.associateBy { it.id }
        val unblocked = mutableListOf<OrchTaskEntity>()
        for (candidate in allTasks) {
            if (candidate.status != OrchTaskStatus.BLOCKED.name) continue
            val deps = OrchestrationPolicy.decodeStringList(candidate.dependsOnJson)
            if (deps.isNotEmpty() && deps.all { byId[it]?.status == OrchTaskStatus.COMPLETED.name }) {
                if (taskDao.unblockTaskCas(candidate.id, rootConversationId, now) == 1) {
                    unblocked += candidate
                }
            }
        }
        for (ready in unblocked) {
            eventBus.publish(
                rootConversationId = rootConversationId,
                eventType = OrchEventType.TASK_UNBLOCKED,
                actorAgentId = agentId,
                groupId = ready.groupId,
                taskId = ready.id,
                payloadJson = """{"title":${quote(ready.title)},"unblocked_by":"$taskId"}""",
            )
        }
        unblocked.map { it.id }
    }

    suspend fun releaseOrFailTask(
        rootConversationId: String,
        taskId: String,
        agentId: String?,
        errorText: String?,
        forceReclaim: Boolean = false,
        expectedLeaseGeneration: Long? = null,
    ): OrchTaskEntity? = graphMutex.withLock {
        if (!forceReclaim) {
            val org = orchDao.getOrg(rootConversationId) ?: return@withLock null
            if (org.estopped) return@withLock null
        }
        val now = clock()
        val updated = taskDao.releaseOrFailTaskCas(
            taskId = taskId,
            rootId = rootConversationId,
            agentId = agentId,
            errorText = errorText,
            forceReclaim = if (forceReclaim) 1 else 0,
            expectedVersion = expectedLeaseGeneration,
            at = now,
        )
        if (updated != 1) return@withLock null
        val after = taskDao.getTask(taskId) ?: return@withLock null
        val eventType = if (after.status == OrchTaskStatus.FAILED.name) {
            OrchEventType.TASK_FAILED
        } else {
            OrchEventType.TASK_RECLAIMED
        }
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = eventType,
            actorAgentId = agentId,
            groupId = after.groupId,
            taskId = after.id,
            payloadJson = """{"status":"${after.status}","attempt":${after.attemptCount},"error":${quote(errorText.orEmpty())}}""",
        )
        if (after.status == OrchTaskStatus.PENDING.name) {
            eventBus.publish(
                rootConversationId = rootConversationId,
                eventType = OrchEventType.TASK_UNBLOCKED,
                actorAgentId = agentId,
                groupId = after.groupId,
                taskId = after.id,
                payloadJson = """{"title":${quote(after.title)},"reclaimed":true}""",
            )
        } else if (after.status == OrchTaskStatus.FAILED.name) {
            // Deterministically cancel downstream BLOCKED dependents so they never hang forever.
            val allTasks = taskDao.listTasks(rootConversationId)
            val failedIds = mutableSetOf(after.id)
            var changed = true
            while (changed) {
                changed = false
                for (candidate in allTasks) {
                    if (candidate.status != OrchTaskStatus.BLOCKED.name || candidate.id in failedIds) continue
                    val deps = OrchestrationPolicy.decodeStringList(candidate.dependsOnJson)
                    if (deps.any { it in failedIds }) {
                        if (taskDao.cancelBlockedTaskCas(candidate.id, rootConversationId, "Upstream task failed: ${after.id}", now) == 1) {
                            failedIds += candidate.id
                            changed = true
                            eventBus.publish(
                                rootConversationId = rootConversationId,
                                eventType = OrchEventType.TASK_FAILED,
                                actorAgentId = agentId,
                                groupId = candidate.groupId,
                                taskId = candidate.id,
                                payloadJson = """{"status":"CANCELLED","upstream_failed":"${after.id}"}""",
                            )
                        }
                    }
                }
            }
        }
        after
    }

    suspend fun reclaimExpiredLeases(rootConversationId: String): List<OrchTaskEntity> {
        val expired = taskDao.findExpiredLeaseTasks(rootConversationId, clock())
        val reclaimed = mutableListOf<OrchTaskEntity>()
        for (task in expired) {
            releaseOrFailTask(
                rootConversationId = rootConversationId,
                taskId = task.id,
                agentId = task.leaseOwnerId,
                errorText = "Lease expired for owner '${task.leaseOwnerId}'",
                forceReclaim = true,
            )?.let(reclaimed::add)
        }
        return reclaimed
    }

    private suspend fun reclaimExpiredTaskLocked(
        rootConversationId: String,
        task: OrchTaskEntity,
        now: Long,
    ): OrchTaskEntity? {
        val updated = taskDao.releaseOrFailTaskCas(
            taskId = task.id,
            rootId = rootConversationId,
            agentId = task.leaseOwnerId,
            errorText = "Lease expired for owner '${task.leaseOwnerId}'",
            forceReclaim = 1,
            expectedVersion = null,
            at = now,
        )
        if (updated != 1) return null
        val after = taskDao.getTask(task.id) ?: return null
        val eventType = if (after.status == OrchTaskStatus.FAILED.name) {
            OrchEventType.TASK_FAILED
        } else {
            OrchEventType.TASK_RECLAIMED
        }
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = eventType,
            actorAgentId = task.leaseOwnerId,
            groupId = after.groupId,
            taskId = after.id,
            payloadJson = """{"status":"${after.status}","attempt":${after.attemptCount},"expired":true}""",
        )
        if (after.status == OrchTaskStatus.PENDING.name) {
            eventBus.publish(
                rootConversationId = rootConversationId,
                eventType = OrchEventType.TASK_UNBLOCKED,
                actorAgentId = task.leaseOwnerId,
                groupId = after.groupId,
                taskId = after.id,
                payloadJson = """{"title":${quote(after.title)},"reclaimed":true}""",
            )
        } else if (after.status == OrchTaskStatus.FAILED.name) {
            val allTasks = taskDao.listTasks(rootConversationId)
            val failedIds = mutableSetOf(after.id)
            var changed = true
            while (changed) {
                changed = false
                for (candidate in allTasks) {
                    if (candidate.status != OrchTaskStatus.BLOCKED.name || candidate.id in failedIds) continue
                    val deps = OrchestrationPolicy.decodeStringList(candidate.dependsOnJson)
                    if (deps.any { it in failedIds }) {
                        if (taskDao.cancelBlockedTaskCas(candidate.id, rootConversationId, "Upstream task failed: ${after.id}", now) == 1) {
                            failedIds += candidate.id
                            changed = true
                        }
                    }
                }
            }
        }
        return after
    }

    suspend fun releaseTask(
        rootConversationId: String,
        taskId: String,
        callerAgentId: String,
        reason: String? = null,
    ): OrchTaskEntity = graphMutex.withLock {
        val task = checkNotNull(taskDao.getTask(taskId)) { "Task '$taskId' not found" }
        check(task.rootConversationId == rootConversationId) { "Task belongs to another organization" }
        check(task.status in setOf(OrchTaskStatus.CLAIMED.name, OrchTaskStatus.IN_PROGRESS.name)) {
            "Task '$taskId' is not leased (status=${task.status})"
        }
        val caller = orchDao.getAgent(callerAgentId)
        val isOwner = task.leaseOwnerId == callerAgentId || task.assigneeAgentId == callerAgentId
        val isSupervisor = caller != null && (caller.depth == 0 || caller.canSteerDescendants)
        check(isOwner || isSupervisor) {
            "Authorization denied: '$callerAgentId' cannot release task '$taskId' owned by '${task.leaseOwnerId}'"
        }
        val now = clock()
        val updated = taskDao.releaseTaskLeaseCas(
            taskId = taskId,
            rootId = rootConversationId,
            reason = reason?.takeIf(String::isNotBlank) ?: "Released by $callerAgentId",
            at = now,
        )
        check(updated == 1) { "Task '$taskId' could not be released" }
        val released = checkNotNull(taskDao.getTask(taskId))
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.TASK_RECLAIMED,
            actorAgentId = callerAgentId,
            groupId = released.groupId,
            taskId = released.id,
            payloadJson = """{"reason":${quote(reason.orEmpty())},"status":"PENDING"}""",
        )
        released
    }

    suspend fun releaseAllAgentTasks(
        rootConversationId: String,
        agentId: String,
        reason: String? = null,
    ): Int = graphMutex.withLock {
        val active = taskDao.listActiveTasksByAgent(rootConversationId, agentId)
        if (active.isEmpty()) return@withLock 0
        val now = clock()
        var releasedCount = 0
        for (task in active) {
            val updated = taskDao.releaseTaskLeaseCas(
                taskId = task.id,
                rootId = rootConversationId,
                reason = reason ?: "Agent '$agentId' unavailable",
                at = now,
            )
            if (updated == 1) {
                releasedCount++
                eventBus.publish(
                    rootConversationId = rootConversationId,
                    eventType = OrchEventType.TASK_RECLAIMED,
                    actorAgentId = agentId,
                    groupId = task.groupId,
                    taskId = task.id,
                    payloadJson = """{"reason":${quote(reason.orEmpty())},"status":"PENDING"}""",
                )
            }
        }
        releasedCount
    }

    suspend fun listTasks(rootConversationId: String, groupId: String? = null): List<OrchTaskEntity> {
        reclaimExpiredLeases(rootConversationId)
        return taskDao.listTasks(rootConversationId).let { all ->
            if (groupId.isNullOrBlank()) all else all.filter { it.groupId == groupId }
        }
    }

    // ── Versioned Blackboard Artifacts ──────────────────────────────────────────────────────

    suspend fun putArtifact(
        rootConversationId: String,
        authorAgentId: String,
        key: String,
        content: String,
        summary: String = "",
        groupId: String? = null,
        contentType: String = "text/markdown",
        expectedVersion: Long? = null,
    ): OrchArtifactEntity = graphMutex.withLock {
        require(key.isNotBlank()) { "artifact_key is required" }
        val org = checkNotNull(orchDao.getOrg(rootConversationId)) { "Organization not found" }
        check(!org.estopped) { "Organization is E-Stopped" }
        val existing = taskDao.getArtifact(rootConversationId, key.trim())
        val currentVersion = existing?.version ?: 0L
        if (expectedVersion != null) {
            check(currentVersion == expectedVersion) {
                "Artifact '$key' version conflict: expected $expectedVersion but found $currentVersion"
            }
        }
        val nextVersion = currentVersion + 1L
        val artifact = OrchArtifactEntity(
            rootConversationId = rootConversationId,
            artifactKey = key.trim(),
            version = nextVersion,
            authorAgentId = authorAgentId,
            groupId = groupId?.takeIf(String::isNotBlank),
            contentType = contentType,
            content = content,
            summary = summary.ifBlank { content.take(240) },
            updatedAt = clock(),
        )
        taskDao.upsertArtifact(artifact)
        eventBus.publish(
            rootConversationId = rootConversationId,
            eventType = OrchEventType.ARTIFACT_UPDATED,
            actorAgentId = authorAgentId,
            groupId = artifact.groupId,
            artifactKey = artifact.artifactKey,
            payloadJson = """{"version":$nextVersion,"summary":${quote(artifact.summary)}}""",
        )
        artifact
    }

    suspend fun getArtifact(rootConversationId: String, key: String): OrchArtifactEntity? =
        taskDao.getArtifact(rootConversationId, key.trim())

    suspend fun listArtifacts(rootConversationId: String): List<OrchArtifactEntity> =
        taskDao.listArtifacts(rootConversationId)

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}
