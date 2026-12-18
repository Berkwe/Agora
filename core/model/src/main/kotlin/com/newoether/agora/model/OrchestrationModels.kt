package com.newoether.agora.model

import kotlinx.serialization.Serializable

enum class OrchSteerMode {
    SOFT_BOUNDARY,
    HARD_PREEMPT,
}

enum class OrchAgentLifecycleState {
    IDLE,
    RUNNING,
    SLEEPING,
    STALLED,
    COMPLETED,
    FAILED,
    STOPPED,
    ESTOPPED,
}

enum class OrchMessageKind {
    DIRECT,
    QUESTION,
    RESULT,
    HANDOFF,
    DECISION,
    BROADCAST,
    STEERING,
    EVENT,
    WATCHDOG,
}

enum class OrchMessagePriority(val rank: Int) {
    LOW(0),
    NORMAL(1),
    HIGH(2),
    URGENT(3),
}

enum class OrchMessageDeliveryState {
    PENDING,
    LEASED,
    DELIVERED,
    ACKED,
    DEAD_LETTER,
}

enum class OrchTaskStatus {
    PENDING,
    CLAIMED,
    IN_PROGRESS,
    BLOCKED,
    COMPLETED,
    FAILED,
    CANCELLED,
}

enum class OrchEventType {
    AGENT_SPAWNED,
    AGENT_TERMINAL,
    AGENT_STALLED,
    MESSAGE_RECEIVED,
    TASK_CREATED,
    TASK_UNBLOCKED,
    TASK_CLAIMED,
    TASK_COMPLETED,
    TASK_FAILED,
    TASK_RECLAIMED,
    ARTIFACT_UPDATED,
    GROUP_UPDATED,
    BUDGET_WARNING,
    BUDGET_EXCEEDED,
    ESTOP_TRIGGERED,
    ORG_RESUMED,
}

enum class OrchResourceLockMode {
    READ,
    WRITE,
}

@Serializable
data class OrchBudgetPolicy(
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    val maxTotalAgents: Int = DEFAULT_MAX_TOTAL_AGENTS,
    val orgBudgetTokens: Long = 0L,
    val defaultAgentBudgetTokens: Long = 0L,
    val defaultMaxTurns: Int = 0,
    val defaultTaskLeaseMs: Long = DEFAULT_TASK_LEASE_MS,
    val defaultStallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_MAX_DEPTH = 3
        const val DEFAULT_MAX_CONCURRENT = 4
        const val DEFAULT_MAX_TOTAL_AGENTS = 16
        const val DEFAULT_TASK_LEASE_MS = 180_000L
        const val DEFAULT_STALL_TIMEOUT_MS = 120_000L
    }
}

@Serializable
data class OrchAgentCapabilities(
    val canSpawn: Boolean = false,
    val canInspectPeers: Boolean = false,
    val canSteerDescendants: Boolean = false,
    val allowedToolGroups: Set<String> = emptySet(),
    val writablePathPrefixes: List<String> = emptyList(),
)

@Serializable
data class OrchLiveSegmentSnapshot(
    val type: String,
    val content: String = "",
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolState: String? = null,
    val toolProgress: String? = null,
    val toolResult: String? = null,
    val durationMs: Long? = null,
    val errorCode: String? = null,
)

@Serializable
data class OrchHistoryMessageSnapshot(
    val messageId: String,
    val runId: String,
    val runSequence: Long,
    val participant: String,
    val status: String,
    val text: String,
    val thoughts: String? = null,
    val segments: List<OrchLiveSegmentSnapshot> = emptyList(),
    val timestamp: Long,
)

@Serializable
data class OrchInspectSnapshot(
    val agentId: String,
    val rootConversationId: String,
    val parentConversationId: String?,
    val name: String,
    val role: String,
    val depth: Int,
    val lifecycleState: String,
    val isLiveGenerating: Boolean,
    val effectiveModelId: String? = null,
    val effectiveThinkingLevel: String? = null,
    val effectivePermissionProfile: String? = null,
    val disabledToolGroups: List<String> = emptyList(),
    val mcpEnabled: Boolean = false,
    val errorText: String? = null,
    val errorCode: String? = null,
    val undeliveredMessages: Int = 0,
    val configDirty: Boolean = false,
    val commPolicy: String? = null,
    val currentRunId: String? = null,
    val spentTokens: Long = 0L,
    val budgetTokens: Long = 0L,
    val unlimitedBudgetMode: Boolean = false,
    val turnsUsed: Int = 0,
    val maxTurns: Int = 0,
    val lastHeartbeatAt: Long = 0L,
    val liveText: String? = null,
    val liveThoughts: String? = null,
    val liveSegments: List<OrchLiveSegmentSnapshot> = emptyList(),
    val history: List<OrchHistoryMessageSnapshot> = emptyList(),
    val nextCursorSequence: Long? = null,
    val thoughtsIncluded: Boolean = false,
    val hasHiddenThoughts: Boolean = false,
    val truncated: Boolean = false,
    val redactedCount: Int = 0,
)
