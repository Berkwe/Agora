package com.newoether.agora.automation

import com.newoether.agora.data.local.ChatEntity
import com.newoether.agora.data.repository.*
import com.newoether.agora.model.RunEffectIdentity
import com.newoether.agora.model.SubagentCompletion
import com.newoether.agora.data.ConversationSettings
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.SubagentSummary
import com.newoether.agora.orchestration.AgentControlConfigStore
import com.newoether.agora.orchestration.AgentControlOverride
import com.newoether.agora.orchestration.OrchestrationPolicy
import com.newoether.agora.model.MessageSegment
import kotlinx.serialization.json.*
import com.newoether.agora.util.DebugLog
import com.newoether.agora.viewmodel.ConversationStateRegistry
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** Owns delegation and the result outbox; the ordinary engine/mailbox still owns every Run. */
class SubagentManager(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val transfers: ConversationSettingsTransferCoordinator,
    private val engine: TaskExecutionEngine,
    private val registry: ConversationStateRegistry,
    private val coordinator: ConversationExecutionCoordinator,
    private val gate: AutomationExecutionGate,
    private val scope: CoroutineScope,
    private val enqueueCompletions: suspend (String) -> Unit,
    private val enqueueMessage: suspend (String, String, GenerationContext) -> String,
    private val stopLoop: suspend (String) -> Unit = {},
    /** Canonical lifecycle deletion of an idle child (child ID, parent ID); false when rejected. */
    private val deleteIdleChild: suspend (String, String) -> Boolean = { _, _ -> false },
) {
    init {
        conversations.onSubagentTerminal = ::conversationIdle
        conversations.prepareConversationDeletion = { id ->
            val children = conversations.getSubagentIds(id)
            val owned = children + id
            synchronized(deliveryMonitor) {
                owned.forEach { deliveries[it]?.cancel(); dirtyParents.remove(it) }
            }
            owned.forEach { child -> cancel(child); stopLoop(child); registry.remove(child) }
        }
    }

    private val jobs = conversations.subagentJobs
    internal val controlStore = AgentControlConfigStore()
    private val deliveryMonitor = Any()
    private val deliveries = mutableMapOf<String, Job>()
    private val dirtyParents = mutableSetOf<String>()

    suspend fun spawn(
        name: String,
        modelId: String,
        task: String,
        ctx: GenerationContext,
        controlOverride: AgentControlOverride? = null,
    ): String {
        val identity = authorized(ctx)
        require(name.isNotBlank() && task.isNotBlank()) { "name and task are required" }
        require(modelId in ctx.subagentModelIds.orEmpty()) {
            "model_id must be an allowed enabled model ID from this request"
        }
        settings.awaitInitialLoad()
        require(modelId in settings.getSubagentModelIds()) {
            "The selected model is no longer enabled or allowed for subagents"
        }
        val parent = checkNotNull(conversations.getConversation(identity.conversationId))
        val id = UUID.randomUUID().toString()
        val child = ChatEntity(
            id = id, title = name.trim(), modelId = modelId,
            systemPromptId = parent.systemPromptId, origin = "subagent",
            parentConversationId = parent.id,
        )
        val releaseAdmission = coordinator.reserveSubagentGeneration(parent.id, id)
        try {
            scope.coroutineContext.ensureActive()
            val policies = runCatching { settings.agentPolicies }.getOrNull()
            val baseChildSettings = settings.conversationSettings.value[parent.id] ?: ConversationSettings()
            val effectiveThinking = controlOverride?.thinkingLevel
                ?: runCatching { policies?.subagentThinkingLevel?.value }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
            val effectiveChildSettings = baseChildSettings.copy(
                thinkingLevel = effectiveThinking ?: baseChildSettings.thinkingLevel,
                thinkingEnabled = effectiveThinking?.let { !it.equals("off", ignoreCase = true) }
                    ?: baseChildSettings.thinkingEnabled,
                disabledToolGroups = controlOverride?.disabledToolGroups?.let {
                    baseChildSettings.disabledToolGroups.orEmpty() + it
                } ?: baseChildSettings.disabledToolGroups,
            )
            val hasMcpScope = ctx.mcpToolsEnabled || ctx.mcpAccessPolicy != null || controlOverride?.mcpAccessPolicy != null
            val effectiveMcp: AgentMcpPolicy? = if (hasMcpScope) {
                val parentMcp = ctx.mcpAccessPolicy
                    ?: runCatching { policies?.effectiveMainMcpPolicy() }.getOrNull()
                    ?: AgentMcpPolicy(enabled = ctx.mcpToolsEnabled)
                controlOverride?.mcpAccessPolicy?.let {
                    AgentMcpPolicy.restrictByParent(parentMcp, it)
                } ?: runCatching { policies?.effectiveSubagentMcpPolicy() }.getOrNull()
                    ?: AgentMcpPolicy.DISABLED
            } else {
                null
            }
            val defaultSubPerm = runCatching { policies?.subagentPermissionProfile?.value }.getOrNull()
                ?.takeIf { it in AgentPermissionProfile.entries }
                ?: ctx.permissionProfile
            val effectivePermission = controlOverride?.permissionProfile?.let {
                AgentPermissionProfile.restrictByParent(ctx.permissionProfile, it)
            } ?: AgentPermissionProfile.restrictByParent(ctx.permissionProfile, defaultSubPerm)
            val childCtx = ctx.copy(
                thinkingLevelOverride = effectiveThinking ?: ctx.thinkingLevelOverride,
                permissionProfile = effectivePermission,
                disabledToolGroups = effectiveChildSettings.disabledToolGroups ?: ctx.disabledToolGroups,
                mcpAccessPolicy = effectiveMcp,
                mcpToolsEnabled = ctx.mcpToolsEnabled && (effectiveMcp?.enabled == true),
            )
            if (controlOverride != null || effectiveThinking != null || effectiveMcp != null || effectivePermission != ctx.permissionProfile) {
                controlStore.set(
                    id,
                    AgentControlOverride(
                        modelId = modelId,
                        thinkingLevel = effectiveThinking,
                        permissionProfile = effectivePermission,
                        disabledToolGroups = effectiveChildSettings.disabledToolGroups,
                        mcpAccessPolicy = effectiveMcp,
                        customSystemPrompt = controlOverride?.customSystemPrompt,
                    ),
                )
            }
            conversations.createSubagent(
                identity, child,
                Json.encodeToString(effectiveChildSettings),
                maxSubagents = settings.getSubagentMaxTotal(),
            )
            currentCoroutineContext().ensureActive()
            launch(child, task, childCtx, releaseAdmission)
        } catch (error: Throwable) {
            releaseAdmission()
            throw error
        }
        return id
    }

    suspend fun send(id: String, text: String, ctx: GenerationContext): String {
        val identity = authorized(ctx)
        require(text.isNotBlank()) { "message is required" }
        ownedChild(identity, id)
        val override = controlStore.get(id)
        val effectiveCtx = if (override != null) {
            val hasMcpScope = ctx.mcpToolsEnabled || ctx.mcpAccessPolicy != null || override.mcpAccessPolicy != null
            val effectiveMcp = if (hasMcpScope) {
                val baseMcp = ctx.mcpAccessPolicy
                    ?: runCatching { settings.agentPolicies.effectiveMainMcpPolicy() }.getOrNull()
                    ?: AgentMcpPolicy(enabled = ctx.mcpToolsEnabled)
                override.mcpAccessPolicy?.let { AgentMcpPolicy.restrictByParent(baseMcp, it) }
                    ?: runCatching { settings.agentPolicies.effectiveSubagentMcpPolicy() }.getOrNull()
                    ?: AgentMcpPolicy.DISABLED
            } else {
                null
            }
            ctx.copy(
                thinkingLevelOverride = override.thinkingLevel ?: ctx.thinkingLevelOverride,
                permissionProfile = override.permissionProfile?.let {
                    AgentPermissionProfile.restrictByParent(ctx.permissionProfile, it)
                } ?: ctx.permissionProfile,
                disabledToolGroups = override.disabledToolGroups ?: ctx.disabledToolGroups,
                mcpAccessPolicy = effectiveMcp,
                mcpToolsEnabled = ctx.mcpToolsEnabled && (effectiveMcp?.enabled == true),
            )
        } else ctx
        return enqueueMessage(id, text, effectiveCtx)
    }

    /** Root-only configuration update for an owned subagent (model, thinking, tools, MCP, permissions). */
    suspend fun configure(
        id: String,
        override: AgentControlOverride,
        ctx: GenerationContext,
    ): AgentControlOverride {
        val identity = authorized(ctx)
        val child = ownedChild(identity, id)
        if (override.modelId != null) {
            require(override.modelId in ctx.subagentModelIds.orEmpty()) {
                "model_id '${override.modelId}' is not allowed for subagents"
            }
            conversations.updateConversationModel(child.id, override.modelId)
        }
        val merged = controlStore.update(id) { existing ->
            val parentMcp = ctx.mcpAccessPolicy ?: settings.agentPolicies.effectiveMainMcpPolicy()
            val nextMcp = (override.mcpAccessPolicy ?: existing.mcpAccessPolicy)?.let {
                AgentMcpPolicy.restrictByParent(parentMcp, it)
            }
            val nextPerm = (override.permissionProfile ?: existing.permissionProfile)?.let {
                AgentPermissionProfile.restrictByParent(ctx.permissionProfile, it)
            }
            existing.copy(
                modelId = override.modelId ?: existing.modelId,
                thinkingLevel = override.thinkingLevel ?: existing.thinkingLevel,
                permissionProfile = nextPerm,
                disabledToolGroups = override.disabledToolGroups ?: existing.disabledToolGroups,
                mcpAccessPolicy = nextMcp,
                customSystemPrompt = AgentControlConfigStore.resolveCustomSystemPrompt(existing.customSystemPrompt, override),
            )
        }
        if (merged.thinkingLevel != null || merged.disabledToolGroups != null) {
            settings.updateConversationSettings(id) { cur ->
                cur.copy(
                    thinkingLevel = merged.thinkingLevel ?: cur.thinkingLevel,
                    thinkingEnabled = merged.thinkingLevel?.let { !it.equals("off", ignoreCase = true) }
                        ?: cur.thinkingEnabled,
                    disabledToolGroups = merged.disabledToolGroups ?: cur.disabledToolGroups,
                )
            }
        }
        return merged
    }

    private fun launch(
        child: ChatEntity, task: String, ctx: GenerationContext, releaseAdmission: () -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var completion: SubagentCompletion? = null
            var previousMessageId: String? = null
            try {
                gate.withExecution {
                    coordinator.withAutomationConversationLock(child.id) {
                        transfers.complete(child.id)
                        conversations.recoverConversationRuntime(child.id)
                        previousMessageId = registry.get(child.id)?.streamingMessage?.value?.id
                        val result = engine.runOnceWithAutomationGuardsHeld(
                            conversationId = child.id, userText = task, modelId = child.modelId,
                            requestKind = "subagent", contextOverride = ctx,
                        )
                        completion = terminalCompletion(child.id, result, previousMessageId)
                        completion?.let {
                            conversations.recordSubagentCompletion(child.id, checkNotNull(child.parentConversationId), it)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    if (completion == null && conversations.getLiveRun(child.id) == null) {
                        completion = SubagentCompletion(UUID.randomUUID().toString(), "stopped", "Subagent stopped")
                    }
                    completion?.let {
                        conversations.recordSubagentCompletion(child.id, checkNotNull(child.parentConversationId), it)
                    }
                }
                throw cancelled
            } catch (error: Exception) {
                // A failure after terminal settlement must not replace that exact result.
                if (completion == null && conversations.getLiveRun(child.id) == null) {
                    val detail = error.message ?: "Subagent failed"
                    completion = SubagentCompletion(UUID.randomUUID().toString(), "failed", detail,
                        errorText = detail)
                }
                completion?.let {
                    conversations.recordSubagentCompletion(child.id, checkNotNull(child.parentConversationId), it)
                }
            } finally {
                if (completion != null) requestDelivery(checkNotNull(child.parentConversationId))
            }
        }
        val previous = jobs.getAndUpdate { current ->
            if (child.id in current) current else current + (child.id to job)
        }
        check(child.id !in previous) {
            job.cancel()
            "Subagent is already running"
        }
        job.invokeOnCompletion {
            jobs.update { current -> if (current[child.id] === job) current - child.id else current }
            // Completion also covers cancellation before the lazy body ever starts.
            releaseAdmission()
        }
        check(job.start()) { "Subagent could not start because execution was cancelled" }
    }

    /** Returns all (or bounded recent) chat messages and live streaming state of an owned subagent. */
    suspend fun readMessages(
        id: String,
        ctx: GenerationContext,
        includeLive: Boolean = true,
        includeThoughts: Boolean = false,
        includeTools: Boolean = true,
        fullHistory: Boolean = true,
        limit: Int = 200,
    ): String {
        val identity = authorized(ctx)
        val child = ownedChild(identity, id)
        val json = Json { ignoreUnknownKeys = true }
        val messages = if (fullHistory) {
            conversations.chatDao.getAllMessagesForConversation(id)
        } else {
            conversations.chatDao.getRecentMessagesForConversation(id, limit = limit.coerceIn(1, 500)).reversed()
        }
        val liveState = registry.get(id)
        val liveMsg = if (includeLive) liveState?.streamingMessage?.value else null
        return buildJsonObject {
            put("agent_id", child.id)
            put("name", child.title)
            put("model_id", child.modelId)
            put("is_live_generating", liveState?.generating?.value == true)
            liveMsg?.text?.takeIf(String::isNotBlank)?.let {
                put("live_text", OrchestrationPolicy.redactSensitive(it).text)
            }
            var hasAnyThoughts = false
            val rawLiveThoughts = liveMsg?.thoughts?.takeIf(String::isNotBlank)
                ?: liveMsg?.segments.orEmpty()
                    .filter { it.type == "thought" && !it.content.isNullOrBlank() }
                    .mapNotNull { it.content }
                    .joinToString("\n\n")
                    .takeIf(String::isNotBlank)
            if (rawLiveThoughts != null) hasAnyThoughts = true
            if (includeThoughts && rawLiveThoughts != null) {
                put("live_thoughts", OrchestrationPolicy.redactSensitive(rawLiveThoughts).text)
            }
            put("message_count", messages.size)
            putJsonArray("messages") {
                messages.forEach { msg ->
                    val segs = msg.toolCallJson?.let { raw ->
                        runCatching { json.decodeFromString<List<MessageSegment>>(raw) }.getOrNull()
                    }.orEmpty()
                    add(buildJsonObject {
                        put("message_id", msg.id)
                        put("participant", msg.participant.name)
                        put("status", msg.status.name)
                        put("timestamp", msg.timestamp)
                        put("text", OrchestrationPolicy.redactSensitive(msg.text).text)
                        val rawMsgThoughts = msg.thoughts?.takeIf(String::isNotBlank)
                            ?: segs.filter { it.type == "thought" && !it.content.isNullOrBlank() }
                                .mapNotNull { it.content }
                                .joinToString("\n\n")
                                .takeIf(String::isNotBlank)
                        if (rawMsgThoughts != null) hasAnyThoughts = true
                        if (includeThoughts && rawMsgThoughts != null) {
                            put("thoughts", OrchestrationPolicy.redactSensitive(rawMsgThoughts).text)
                        }
                        if (includeTools && segs.isNotEmpty()) {
                            putJsonArray("tool_calls") {
                                segs.filter { it.type == "tool" }.forEach { seg ->
                                    add(buildJsonObject {
                                        seg.toolName?.let { put("tool_name", it) }
                                        seg.toolState?.let { put("tool_state", it) }
                                        seg.toolArgs?.let { put("tool_args", OrchestrationPolicy.redactSensitive(it).text) }
                                        seg.toolResult?.let { put("tool_result", OrchestrationPolicy.redactSensitive(it).text) }
                                        seg.errorCode?.let { put("error_code", it) }
                                    })
                                }
                            }
                        }
                    })
                }
            }
            put("thoughts_included", includeThoughts)
            put("has_hidden_thoughts", !includeThoughts && hasAnyThoughts)
        }.toString()
    }

    suspend fun list(ctx: GenerationContext): List<SubagentSummary> {
        val identity = authorized(ctx)
        return conversations.observeSubagents(identity.conversationId).first().map { child ->
            if (child.status != "failed") return@map child
            val completion = conversations.subagentFailureDetail(identity.conversationId, child.id)
            child.copy(errorText = completion?.errorText, errorCode = completion?.errorCode)
        }
    }

    suspend fun wait(ids: List<String>, timeoutMs: Long, ctx: GenerationContext): List<Pair<String, SubagentCompletion>> {
        val identity = authorized(ctx)
        val selected = ids.ifEmpty { conversations.getSubagentIds(identity.conversationId) }.distinct()
        selected.forEach { ownedChild(identity, it) }
        withTimeoutOrNull(timeoutMs.coerceIn(1, 300_000)) {
            selected.forEach { id ->
                jobs.value[id]?.join()
                registry.get(id)?.awaitSendAvailable()
                coordinator.admittedGenerationIds.first { id !in it }
            }
        }
        authorized(ctx)
        val results = conversations.pendingSubagentResults(identity.conversationId)
            .filter { it.id in selected && jobs.value[it.id] == null && it.id !in coordinator.admittedGenerationIds.value }
            .map { it.id to checkNotNull(SubagentCompletion.decode(it.resultJson)) }
        // Receipts are acknowledged only when the ordinary tool round commits its result rows.
        return results
    }

    suspend fun stop(id: String, ctx: GenerationContext) {
        val identity = authorized(ctx)
        ownedChild(identity, id)
        cancel(id)
        authorized(ctx)
    }

    /**
     * Deletes one owned child only while it is idle and holds no undelivered completion, so the
     * parent never loses a result or interrupts work. Deleting frees its total-capacity slot.
     */
    suspend fun delete(id: String, ctx: GenerationContext) {
        val identity = authorized(ctx)
        check(ctx.subagentDeleteEnabled) { "Deleting subagents is disabled in Settings" }
        val child = ownedChild(identity, id)
        val state = registry.get(id)
        check(id !in coordinator.admittedGenerationIds.value &&
            jobs.value[id] == null && !registry.isActive(id) && conversations.getLiveRun(id) == null &&
            state?.queuedSends?.value.isNullOrEmpty()) {
            "Subagent is running or has queued messages; stop it or wait for it first"
        }
        check(child.subagentResultId == null || child.subagentResultId == child.subagentDeliveredResultId) {
            "Subagent has an undelivered result; call agent_wait first"
        }
        check(deleteIdleChild(id, identity.conversationId)) {
            "Subagent could not be deleted because it is busy or already changed"
        }
    }

    suspend fun cancel(id: String) {
        val job = jobs.value[id]
        job?.cancel()
        engine.stopConversationAndAwait(id)
        job?.join()
    }

    /** Only the explicitly opened owner or a process-admitted idle event may activate delivery. */
    fun conversationOpened(id: String) = requestDelivery(id)

    fun conversationIdle(id: String) {
        if (!scope.isActive) return
        scope.launch {
            if (jobs.value[id] != null) return@launch
            val child = conversations.getConversation(id) ?: return@launch
            val parent = child.parentConversationId
            if (parent == null) {
                requestDelivery(id)
            } else if (child.subagentResultId != null && child.subagentResultId != child.subagentDeliveredResultId) {
                requestDelivery(parent)
            }
        }
    }

    private suspend fun terminalCompletion(
        id: String, result: TaskExecutionEngine.Result, previousMessageId: String?,
    ): SubagentCompletion? {
        if (conversations.getLiveRun(id) != null) return null
        return when (result) {
            is TaskExecutionEngine.Result.Success ->
                conversations.subagentTerminalCompletion(id, result.modelMessageId)
            is TaskExecutionEngine.Result.Failure -> {
                val messageId = result.modelMessageId ?: registry.get(id)?.streamingMessage?.value?.id
                val terminal = messageId?.takeUnless { it == previousMessageId }
                    ?.let { conversations.subagentTerminalCompletion(id, it) }
                terminal ?: SubagentCompletion(UUID.randomUUID().toString(), "failed", result.reason,
                    errorText = result.reason)
            }
            is TaskExecutionEngine.Result.Busy -> null
        }
    }

    private fun requestDelivery(parentId: String) {
        synchronized(deliveryMonitor) {
            if (!scope.isActive) return
            dirtyParents += parentId
            if (parentId in deliveries) return
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (synchronized(deliveryMonitor) { dirtyParents.remove(parentId) }) {
                        deliver(parentId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DebugLog.w("SubagentManager", "Result delivery deferred for $parentId", error)
                }
            }
            deliveries[parentId] = job
            job.invokeOnCompletion {
                synchronized(deliveryMonitor) {
                    deliveries.remove(parentId, job)
                    if (scope.isActive && parentId in dirtyParents) requestDelivery(parentId)
                }
            }
            job.start()
        }
    }

    private suspend fun deliver(parentId: String) {
        // Queue admission is legal while the parent is busy. The ordinary drain owns availability,
        // recovery, fresh Run admission and every execution guard; there is no direct fallback.
        enqueueCompletions(parentId)
    }

    private suspend fun authorized(ctx: GenerationContext): RunEffectIdentity {
        check(ctx.subagentToolsEnabled) { "Subagent tools are unavailable in this context" }
        val identity = checkNotNull(ctx.toolEffectIdentity) { "An active tool effect is required" }
        check(identity.conversationId == ctx.conversationId)
        conversations.requireSubagentToolOwner(identity)
        return identity
    }

    private suspend fun ownedChild(identity: RunEffectIdentity, id: String): ChatEntity =
        checkNotNull(conversations.getConversation(id)?.takeIf { it.parentConversationId == identity.conversationId }) {
            "Subagent does not belong to the current conversation"
        }
}
