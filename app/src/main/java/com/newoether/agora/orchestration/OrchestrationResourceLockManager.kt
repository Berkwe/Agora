package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchResourceLockEntity
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.model.OrchResourceLockMode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Runtime-enforced cooperative & lease-backed resource lock manager preventing
 * parallel agents from corrupting overlapping files or workspace paths.
 */
class OrchestrationResourceLockManager(
    private val taskDao: OrchestrationTaskDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    data class AcquireResult(
        val acquired: Boolean,
        val lockId: String? = null,
        val conflictOwnerId: String? = null,
        val conflictPath: String? = null,
        val conflictMode: String? = null,
        val leaseExpiresAt: Long? = null,
    )

    suspend fun acquire(
        rootConversationId: String,
        ownerAgent: OrchAgentEntity,
        rawPath: String,
        mode: OrchResourceLockMode,
        ttlMs: Long = DEFAULT_LOCK_TTL_MS,
    ): AcquireResult = mutex.withLock {
        val normalized = OrchestrationPolicy.normalizePath(rawPath)
        if (mode == OrchResourceLockMode.WRITE) {
            val allowedPrefixes = OrchestrationPolicy.decodeStringList(ownerAgent.writablePathPrefixesJson)
            if (allowedPrefixes.isNotEmpty()) {
                require(allowedPrefixes.any { OrchestrationPolicy.isSubpathOrSame(normalized, it) }) {
                    "Write denied: path '$normalized' is outside agent '${ownerAgent.name}' writable scope $allowedPrefixes"
                }
            }
        }
        val now = clock()
        taskDao.pruneExpiredResourceLocks(rootConversationId, now)
        val activeLocks = taskDao.listActiveResourceLocks(rootConversationId, now)
        val conflict = activeLocks.firstOrNull { existing ->
            existing.ownerAgentId != ownerAgent.conversationId &&
                OrchestrationPolicy.pathsConflict(existing.resourcePath, normalized) &&
                (mode == OrchResourceLockMode.WRITE || existing.mode == OrchResourceLockMode.WRITE.name)
        }
        if (conflict != null) {
            return@withLock AcquireResult(
                acquired = false,
                conflictOwnerId = conflict.ownerAgentId,
                conflictPath = conflict.resourcePath,
                conflictMode = conflict.mode,
                leaseExpiresAt = conflict.leaseExpiresAt,
            )
        }

        // Renew existing identical lock owned by the same agent, or insert a fresh one.
        val existingOwn = activeLocks.firstOrNull {
            it.ownerAgentId == ownerAgent.conversationId &&
                it.resourcePath == normalized &&
                it.mode == mode.name
        }
        val lockId = existingOwn?.id ?: UUID.randomUUID().toString()
        val expiresAt = now + ttlMs.coerceIn(5_000L, MAX_LOCK_TTL_MS)
        taskDao.insertResourceLock(
            OrchResourceLockEntity(
                id = lockId,
                rootConversationId = rootConversationId,
                resourcePath = normalized,
                mode = mode.name,
                ownerAgentId = ownerAgent.conversationId,
                leaseExpiresAt = expiresAt,
                acquiredAt = now,
            ),
        )
        AcquireResult(acquired = true, lockId = lockId, leaseExpiresAt = expiresAt)
    }

    suspend fun release(lockId: String, ownerAgentId: String): Boolean = mutex.withLock {
        taskDao.releaseResourceLock(lockId, ownerAgentId) > 0
    }

    suspend fun releaseAllForAgent(agentId: String): Int = mutex.withLock {
        taskDao.releaseAllAgentResourceLocks(agentId)
    }

    suspend fun listActive(rootConversationId: String): List<OrchResourceLockEntity> = mutex.withLock {
        val now = clock()
        taskDao.pruneExpiredResourceLocks(rootConversationId, now)
        taskDao.listActiveResourceLocks(rootConversationId, now)
    }

    companion object {
        const val DEFAULT_LOCK_TTL_MS = 120_000L
        const val MAX_LOCK_TTL_MS = 900_000L
    }
}
