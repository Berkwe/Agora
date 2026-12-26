package com.newoether.agora.orchestration

import com.newoether.agora.data.local.ChatDao
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.model.MessageSegment
import com.newoether.agora.model.OrchHistoryMessageSnapshot
import com.newoether.agora.model.OrchInspectSnapshot
import com.newoether.agora.model.OrchLiveSegmentSnapshot
import com.newoether.agora.viewmodel.ConversationStateRegistry
import kotlinx.serialization.json.Json

/**
 * Pull-based, authorization-checked, secret-redacted live introspection over any agent's
 * active streaming state (`ConversationGenerationState.streamingMessage`, including provider
 * reasoning `thought` segments and live `tool` calls) and paginated persisted Room history.
 */
class OrchestrationInspector(
    private val orchDao: OrchestrationDao,
    private val chatDao: ChatDao,
    private val registry: ConversationStateRegistry,
    private val agentControlStore: AgentControlConfigStore? = null,
    private val isUnlimitedBudget: (rootConversationId: String) -> Boolean = { false },
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun inspect(
        callerAgentId: String,
        targetAgentId: String,
        includeLive: Boolean = true,
        includeThoughts: Boolean = false,
        includeTools: Boolean = true,
        includeHistory: Boolean = true,
        fullHistory: Boolean = false,
        historyLimit: Int = 10,
        beforeSequence: Long? = null,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): OrchInspectSnapshot {
        val caller = checkNotNull(orchDao.getAgent(callerAgentId)) { "Caller agent '$callerAgentId' not found" }
        val target = checkNotNull(orchDao.getAgent(targetAgentId)) { "Target agent '$targetAgentId' not found" }
        check(caller.rootConversationId == target.rootConversationId) {
            "Cross-organization introspection denied"
        }
        check(isAuthorizedToInspect(caller, target)) {
            "Authorization denied: agent '${caller.name}' cannot inspect '${target.name}'"
        }

        val unboundedChars = fullHistory || maxChars <= 0
        val charBudget = if (unboundedChars) Int.MAX_VALUE else maxChars.coerceIn(512, MAX_CHARS_CAP)
        var remainingChars = charBudget
        var truncated = false
        var totalRedacted = 0

        fun sanitizeAndBound(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            val redacted = OrchestrationPolicy.redactSensitive(raw)
            totalRedacted += redacted.redactedCount
            val text = redacted.text
            if (unboundedChars) return text
            if (remainingChars <= 0) {
                truncated = true
                return ""
            }
            return if (text.length <= remainingChars) {
                remainingChars -= text.length
                text
            } else {
                truncated = true
                val slice = text.take(remainingChars)
                remainingChars = 0
                "$slice...[truncated]"
            }
        }

        fun projectSegments(segments: List<MessageSegment>): List<OrchLiveSegmentSnapshot> =
            segments.mapNotNull { seg ->
                when (seg.type) {
                    "thought" -> if (!includeThoughts) null else OrchLiveSegmentSnapshot(
                        type = "thought",
                        content = sanitizeAndBound(seg.content),
                        durationMs = seg.durationMs,
                    )
                    "tool" -> if (!includeTools) null else OrchLiveSegmentSnapshot(
                        type = "tool",
                        toolName = seg.toolName,
                        toolArgs = sanitizeAndBound(seg.toolArgs),
                        toolState = seg.toolState,
                        toolProgress = sanitizeAndBound(seg.toolProgress),
                        toolResult = sanitizeAndBound(seg.toolResult),
                        durationMs = seg.durationMs,
                        errorCode = seg.errorCode,
                    )
                    "answer", "error" -> OrchLiveSegmentSnapshot(
                        type = seg.type,
                        content = sanitizeAndBound(seg.content),
                        errorCode = seg.errorCode,
                    )
                    else -> null
                }
            }

        fun extractRawThoughts(raw: String?, segments: List<MessageSegment>): String? {
            raw?.takeIf(String::isNotBlank)?.let { return it }
            val joined = segments.asSequence()
                .filter { it.type == "thought" && !it.content.isNullOrBlank() }
                .mapNotNull { it.content }
                .joinToString("\n\n")
            return joined.takeIf(String::isNotBlank)
        }

        var hasAnyThoughts = false
        val liveState = registry.get(targetAgentId)
        val liveMsg = if (includeLive) liveState?.streamingMessage?.value else null
        val liveText = liveMsg?.text?.takeIf(String::isNotBlank)?.let(::sanitizeAndBound)
        val rawLiveThoughts = liveMsg?.let { extractRawThoughts(it.thoughts, it.segments.orEmpty()) }
        if (rawLiveThoughts != null) hasAnyThoughts = true
        val liveThoughts = if (includeThoughts) {
            rawLiveThoughts?.let(::sanitizeAndBound)
        } else {
            null
        }
        val liveSegments = liveMsg?.segments?.let(::projectSegments).orEmpty()

        val historySnapshots = mutableListOf<OrchHistoryMessageSnapshot>()
        var nextCursor: Long? = null
        if (includeHistory) {
            val page = if (fullHistory) {
                chatDao.getAllMessagesForConversation(targetAgentId)
            } else {
                val clampedLimit = historyLimit.coerceIn(1, 500)
                val persisted = chatDao.getRecentMessagesForConversation(
                    conversationId = targetAgentId,
                    beforeSequence = beforeSequence,
                    limit = clampedLimit + 1,
                )
                val p = persisted.take(clampedLimit).reversed()
                if (persisted.size > clampedLimit) {
                    nextCursor = p.firstOrNull()?.runSequence
                }
                p
            }
            for (msg in page) {
                val decodedSegments = msg.toolCallJson?.let { raw ->
                    runCatching { json.decodeFromString<List<MessageSegment>>(raw) }.getOrNull()
                }.orEmpty()
                val rawMsgThoughts = extractRawThoughts(msg.thoughts, decodedSegments)
                if (rawMsgThoughts != null) hasAnyThoughts = true
                historySnapshots += OrchHistoryMessageSnapshot(
                    messageId = msg.id,
                    runId = msg.runId,
                    runSequence = msg.runSequence,
                    participant = msg.participant.name,
                    status = msg.status.name,
                    text = sanitizeAndBound(msg.text),
                    thoughts = if (includeThoughts) rawMsgThoughts?.let(::sanitizeAndBound) else null,
                    segments = projectSegments(decodedSegments),
                    timestamp = msg.timestamp,
                )
            }
        }

        val targetChat = chatDao.getConversation(targetAgentId)
        val control = agentControlStore?.get(targetAgentId)
        val undeliveredCount = orchDao.countUndeliveredMessages(targetAgentId)
        val errText = control?.lastErrorText
            ?: target.sleepReason?.takeIf { target.lifecycleState == com.newoether.agora.model.OrchAgentLifecycleState.FAILED.name && it.isNotBlank() }
            ?: if (target.lifecycleState == com.newoether.agora.model.OrchAgentLifecycleState.FAILED.name) {
                historySnapshots.lastOrNull { it.status == "ERROR" || it.segments.any { seg -> seg.type == "error" } }
                    ?.let { msg -> msg.segments.lastOrNull { it.type == "error" }?.content?.ifBlank { msg.text } ?: msg.text }
                    ?.takeIf(String::isNotBlank)
            } else null
        val errCode = control?.lastErrorCode
            ?: if (target.lifecycleState == com.newoether.agora.model.OrchAgentLifecycleState.FAILED.name) {
                historySnapshots.lastOrNull()?.segments?.lastOrNull { !it.errorCode.isNullOrBlank() }?.errorCode
            } else null
        return OrchInspectSnapshot(
            agentId = target.conversationId,
            rootConversationId = target.rootConversationId,
            parentConversationId = target.parentConversationId,
            name = target.name,
            role = target.role,
            depth = target.depth,
            lifecycleState = target.lifecycleState,
            isLiveGenerating = liveState?.generating?.value == true,
            effectiveModelId = control?.modelId ?: targetChat?.modelId,
            effectiveThinkingLevel = control?.thinkingLevel,
            effectivePermissionProfile = control?.permissionProfile?.name,
            disabledToolGroups = control?.disabledToolGroups?.sorted().orEmpty(),
            mcpEnabled = control?.mcpAccessPolicy?.enabled == true,
            errorText = errText,
            errorCode = errCode,
            undeliveredMessages = undeliveredCount,
            configDirty = control?.configDirty == true,
            commPolicy = control?.commPolicy?.mode?.name,
            currentRunId = liveState?.currentRunId(),
            spentTokens = target.spentTokens,
            budgetTokens = target.budgetTokens,
            unlimitedBudgetMode = isUnlimitedBudget(target.rootConversationId),
            turnsUsed = target.turnsUsed,
            maxTurns = target.maxTurns,
            lastHeartbeatAt = target.lastHeartbeatAt,
            liveText = liveText,
            liveThoughts = liveThoughts,
            liveSegments = liveSegments,
            history = historySnapshots,
            nextCursorSequence = nextCursor,
            thoughtsIncluded = includeThoughts,
            hasHiddenThoughts = !includeThoughts && hasAnyThoughts,
            truncated = truncated,
            redactedCount = totalRedacted,
        )
    }

    private suspend fun isAuthorizedToInspect(caller: OrchAgentEntity, target: OrchAgentEntity): Boolean {
        if (caller.conversationId == target.conversationId) return true
        if (caller.depth == 0) return true
        if (caller.canInspectPeers) return true
        var cursorId = target.parentConversationId
        var guard = 0
        while (cursorId != null && guard++ < 16) {
            if (cursorId == caller.conversationId) return true
            cursorId = orchDao.getAgent(cursorId)?.parentConversationId
        }
        return false
    }

    companion object {
        const val DEFAULT_MAX_CHARS = 6_000
        const val MAX_CHARS_CAP = 250_000
    }
}
