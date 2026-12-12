package com.newoether.agora.tool

import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import com.newoether.agora.model.OrchBudgetPolicy
import com.newoether.agora.model.OrchResourceLockMode
import com.newoether.agora.orchestration.OrchestrationCoordinator
import com.newoether.agora.orchestration.OrchestrationResourceLockManager
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Shared Task DAG (lease-based claim/renew/complete/fail + automatic dependency unblock),
 * versioned Blackboard Artifacts, and Resource Lock tools for multi-agent teams.
 */
class OrchestrationTaskToolProvider(
    private val coordinator: OrchestrationCoordinator,
) : ToolProvider {
    private val json = Json { ignoreUnknownKeys = true }

    override fun handles(name: String): Boolean = BuiltInToolNames.canonical(name) in NAMES

    override fun definitions(ctx: GenerationContext): List<ToolDefinition> {
        val enabled = ctx.subagentToolsEnabled || ctx.orchestrationRootId != null
        if (!enabled || ctx.conversationId.isNullOrBlank()) return emptyList()
        return listOf(
            def(
                "orch_task_create",
                "Create a task in the shared organization DAG with optional dependency task IDs and acceptance criteria.",
                mapOf(
                    "title" to ToolProperty("string", "Concise task title."),
                    "description" to ToolProperty("string", "Detailed requirements."),
                    "group_id" to ToolProperty("string", "Optional owning group ID."),
                    "acceptance_criteria" to ToolProperty("string", "Verifiable completion criteria."),
                    "depends_on" to ToolProperty("array", "Task IDs that must complete before this task unblocks.", items = ToolProperty("string", "Task ID")),
                    "max_attempts" to ToolProperty("integer", "Max lease attempts before marking FAILED (default 3)."),
                ),
                required = listOf("title"),
            ),
            def(
                "orch_task_claim",
                "Atomically claim a PENDING task with a time-bounded ownership lease.",
                mapOf(
                    "task_id" to ToolProperty("string", "Task ID to claim."),
                    "lease_ms" to ToolProperty("integer", "Lease duration in ms (default 180000)."),
                ),
                required = listOf("task_id"),
            ),
            def(
                "orch_task_complete",
                "Mark a leased task COMPLETED and automatically unblock downstream dependent tasks.",
                mapOf(
                    "task_id" to ToolProperty("string", "Task ID."),
                    "result_summary" to ToolProperty("string", "Concise result summary."),
                    "result_artifact_key" to ToolProperty("string", "Optional blackboard artifact key."),
                    "lease_generation" to ToolProperty("integer", "Required lease_generation returned by orch_task_claim to fence stale turns."),
                ),
                required = listOf("task_id", "lease_generation"),
            ),
            def(
                "orch_task_fail",
                "Release or fail a leased task so another agent can reclaim it (until max_attempts).",
                mapOf(
                    "task_id" to ToolProperty("string", "Task ID."),
                    "error" to ToolProperty("string", "Failure reason."),
                    "lease_generation" to ToolProperty("integer", "Required lease_generation returned by orch_task_claim to fence stale turns."),
                ),
                required = listOf("task_id", "lease_generation"),
            ),
            def(
                "orch_task_release",
                "Release a CLAIMED/IN_PROGRESS task lease back to PENDING so another agent can claim it (useful when an agent fails or stops).",
                mapOf(
                    "task_id" to ToolProperty("string", "Task ID to release."),
                    "reason" to ToolProperty("string", "Optional reason for releasing the lease."),
                ),
                required = listOf("task_id"),
            ),
            def(
                "orch_task_list",
                "List tasks in the shared organization DAG, optionally filtered by group_id.",
                mapOf("group_id" to ToolProperty("string", "Optional group ID filter.")),
            ),
            def(
                "orch_artifact_put",
                "Store or update a versioned shared blackboard artifact so peers exchange keys instead of dumping raw text into context.",
                mapOf(
                    "artifact_key" to ToolProperty("string", "Unique key (e.g. 'spec/auth-v1')."),
                    "content" to ToolProperty("string", "Artifact body."),
                    "summary" to ToolProperty("string", "Short 1-2 line summary."),
                    "group_id" to ToolProperty("string", "Optional group ID."),
                    "expected_version" to ToolProperty("integer", "Optional expected version for optimistic CAS write."),
                ),
                required = listOf("artifact_key", "content"),
            ),
            def(
                "orch_artifact_get",
                "Read a shared blackboard artifact by key.",
                mapOf("artifact_key" to ToolProperty("string", "Artifact key.")),
                required = listOf("artifact_key"),
            ),
            def(
                "orch_lock_acquire",
                "Acquire a cooperative (advisory) READ or WRITE path-prefix lease to coordinate concurrent agents (same-owner reentrant; cross-agent WRITE-exclusive / READ-shared; does not intercept raw OS filesystem syscalls).",
                mapOf(
                    "path" to ToolProperty("string", "File or directory path."),
                    "mode" to ToolProperty("string", "READ or WRITE (default WRITE)."),
                    "ttl_ms" to ToolProperty("integer", "Lock TTL in ms (default 120000)."),
                ),
                required = listOf("path"),
            ),
            def(
                "orch_lock_release",
                "Release a previously acquired resource lock.",
                mapOf("lock_id" to ToolProperty("string", "Lock ID.")),
                required = listOf("lock_id"),
            ),
        )
    }

    override suspend fun execute(name: String, arguments: String, ctx: GenerationContext): String =
        executeOneShotResult(name, arguments, ctx).text

    override suspend fun executeOneShotResult(
        name: String,
        arguments: String,
        ctx: GenerationContext,
    ): ToolExecutionResult = try {
        val callerId = requireNotNull(ctx.conversationId?.takeIf(String::isNotBlank)) { "conversationId is required" }
        val rootId = ctx.orchestrationRootId ?: callerId
        coordinator.ensureOrg(rootId)
        val args = json.parseToJsonElement(arguments.ifBlank { "{}" }).jsonObject
        val out = when (BuiltInToolNames.canonical(name)) {
            "orch_task_create" -> {
                val deps = (args["depends_on"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
                val task = coordinator.taskGraph.createTask(
                    rootConversationId = rootId,
                    createdByAgentId = callerId,
                    title = reqStr(args, "title"),
                    description = optStr(args, "description").orEmpty(),
                    groupId = optStr(args, "group_id"),
                    acceptanceCriteria = optStr(args, "acceptance_criteria"),
                    dependsOnIds = deps,
                    maxAttempts = optInt(args, "max_attempts") ?: 3,
                )
                buildJsonObject {
                    put("task_id", task.id)
                    put("status", task.status)
                }.toString()
            }
            "orch_task_claim" -> {
                val task = coordinator.taskGraph.claimTask(
                    rootConversationId = rootId,
                    taskId = reqStr(args, "task_id"),
                    agentId = callerId,
                    leaseMs = optLong(args, "lease_ms") ?: OrchBudgetPolicy.DEFAULT_TASK_LEASE_MS,
                )
                buildJsonObject {
                    put("task_id", task.id)
                    put("status", task.status)
                    put("lease_expires_at", task.leaseExpiresAt ?: 0L)
                    put("attempt", task.attemptCount)
                    put("lease_generation", task.version)
                }.toString()
            }
            "orch_task_complete" -> {
                val unblocked = coordinator.taskGraph.completeTask(
                    rootConversationId = rootId,
                    taskId = reqStr(args, "task_id"),
                    agentId = callerId,
                    resultSummary = optStr(args, "result_summary"),
                    resultArtifactKey = optStr(args, "result_artifact_key"),
                    expectedLeaseGeneration = reqLong(args, "lease_generation"),
                )
                buildJsonObject {
                    put("completed", true)
                    put("unblocked_task_ids", buildJsonArray { unblocked.forEach { add(JsonPrimitive(it)) } })
                }.toString()
            }
            "orch_task_fail" -> {
                val updated = coordinator.taskGraph.releaseOrFailTask(
                    rootConversationId = rootId,
                    taskId = reqStr(args, "task_id"),
                    agentId = callerId,
                    errorText = optStr(args, "error"),
                    expectedLeaseGeneration = reqLong(args, "lease_generation"),
                )
                buildJsonObject {
                    put("status", updated?.status ?: "UNCHANGED")
                }.toString()
            }
            "orch_task_release" -> {
                val released = coordinator.taskGraph.releaseTask(
                    rootConversationId = rootId,
                    taskId = reqStr(args, "task_id"),
                    callerAgentId = callerId,
                    reason = optStr(args, "reason"),
                )
                buildJsonObject {
                    put("task_id", released.id)
                    put("status", released.status)
                    put("released", true)
                }.toString()
            }
            "orch_task_list" -> {
                val tasks = coordinator.taskGraph.listTasks(rootId, optStr(args, "group_id"))
                buildJsonArray {
                    tasks.forEach { t ->
                        add(buildJsonObject {
                            put("task_id", t.id)
                            put("title", t.title)
                            put("status", t.status)
                            put("assignee_id", t.assigneeAgentId ?: "")
                            put("group_id", t.groupId ?: "")
                            put("attempt", t.attemptCount)
                            put("max_attempts", t.maxAttempts)
                            put("result_artifact_key", t.resultArtifactKey ?: "")
                        })
                    }
                }.toString()
            }
            "orch_artifact_put" -> {
                val art = coordinator.taskGraph.putArtifact(
                    rootConversationId = rootId,
                    authorAgentId = callerId,
                    key = reqStr(args, "artifact_key"),
                    content = reqStr(args, "content"),
                    summary = optStr(args, "summary").orEmpty(),
                    groupId = optStr(args, "group_id"),
                    expectedVersion = optLong(args, "expected_version"),
                )
                buildJsonObject {
                    put("artifact_key", art.artifactKey)
                    put("version", art.version)
                }.toString()
            }
            "orch_artifact_get" -> {
                val art = coordinator.taskGraph.getArtifact(rootId, reqStr(args, "artifact_key"))
                    ?: error("Artifact not found")
                buildJsonObject {
                    put("artifact_key", art.artifactKey)
                    put("version", art.version)
                    put("author_agent_id", art.authorAgentId)
                    put("summary", art.summary)
                    put("content", art.content)
                }.toString()
            }
            "orch_lock_acquire" -> {
                val owner = checkNotNull(coordinator.orchDao.getAgent(callerId)) { "Agent not registered" }
                val mode = optStr(args, "mode")?.let { runCatching { OrchResourceLockMode.valueOf(it.uppercase()) }.getOrNull() }
                    ?: OrchResourceLockMode.WRITE
                val res = coordinator.resourceLocks.acquire(
                    rootConversationId = rootId,
                    ownerAgent = owner,
                    rawPath = reqStr(args, "path"),
                    mode = mode,
                    ttlMs = optLong(args, "ttl_ms") ?: OrchestrationResourceLockManager.DEFAULT_LOCK_TTL_MS,
                )
                buildJsonObject {
                    put("acquired", res.acquired)
                    res.lockId?.let { put("lock_id", it) }
                    res.conflictOwnerId?.let { put("conflict_owner_id", it) }
                    res.conflictPath?.let { put("conflict_path", it) }
                }.toString()
            }
            "orch_lock_release" -> {
                val ok = coordinator.resourceLocks.release(reqStr(args, "lock_id"), callerId)
                """{"released":$ok}"""
            }
            else -> error("Unknown orchestration task tool: $name")
        }
        ToolExecutionResult(out, structuredContent = out)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        ToolExecutionResult("Error: ${error.message ?: "Task/artifact operation failed"}", isError = true)
    }

    private fun def(
        name: String,
        description: String,
        properties: Map<String, ToolProperty>,
        required: List<String> = emptyList(),
    ) = ToolDefinition(function = ToolFunction(name, description, ToolParameters(properties = properties, required = required)))

    private fun reqStr(args: JsonObject, key: String): String =
        optStr(args, key) ?: error("$key is required")

    private fun optStr(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

    private fun optInt(args: JsonObject, key: String): Int? =
        (args[key] as? JsonPrimitive)?.intOrNull

    private fun reqLong(args: JsonObject, key: String): Long =
        optLong(args, key) ?: error("$key is required")

    private fun optLong(args: JsonObject, key: String): Long? =
        (args[key] as? JsonPrimitive)?.longOrNull

    companion object {
        val NAMES = setOf(
            "orch_task_create",
            "orch_task_claim",
            "orch_task_complete",
            "orch_task_fail",
            "orch_task_release",
            "orch_task_list",
            "orch_artifact_put",
            "orch_artifact_get",
            "orch_lock_acquire",
            "orch_lock_release",
        )
    }
}
