package com.newoether.agora.tool

import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import com.newoether.agora.model.OrchAgentCapabilities
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.model.OrchMessageKind
import com.newoether.agora.model.OrchMessagePriority
import com.newoether.agora.model.OrchSteerMode
import com.newoether.agora.orchestration.OrchestrationCoordinator
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Native multi-agent orchestration tool surface: dynamic groups, hierarchical spawning,
 * direct peer-to-peer messaging, live redacted introspection, two-mode steering,
 * dynamic event subscriptions (context-preserving sleep), and E-Stop control.
 */
class OrchestrationToolProvider(
    private val coordinator: OrchestrationCoordinator,
    private val isSubagentSystemPromptAllowed: () -> Boolean = { true },
    private val defaultIncludeThoughts: () -> Boolean = { false },
) : ToolProvider {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun handles(name: String): Boolean = BuiltInToolNames.canonical(name) in NAMES

    override fun definitions(ctx: GenerationContext): List<ToolDefinition> {
        val enabled = ctx.subagentToolsEnabled || ctx.orchestrationRootId != null
        if (!enabled || ctx.conversationId.isNullOrBlank()) return emptyList()
        val canSpawn = ctx.subagentToolsEnabled || ctx.orchestrationCanSpawn
        val models = ctx.subagentModelIds.orEmpty()
        return buildList {
            if (canSpawn) {
                add(
                    def(
                        "orch_agent_spawn",
                        "Spawn a persistent agent actor in this organization (supports multi-level hierarchy, groups, capability scoping, and token/turn budgets). Available model IDs: ${json.encodeToString(models)}",
                        mapOf(
                            "name" to ToolProperty("string", "Agent display name."),
                            "role" to ToolProperty("string", "Agent role (e.g. lead, builder, reviewer, researcher)."),
                            "model_id" to ToolProperty("string", "Exact allowed model ID."),
                            "task" to ToolProperty("string", "Initial mission/instructions."),
                            "group_id" to ToolProperty("string", "Optional group ID to join."),
                            "can_spawn" to ToolProperty("boolean", "Allow this child to spawn sub-agents (bounded by maxDepth)."),
                            "can_inspect_peers" to ToolProperty("boolean", "Allow peer live introspection."),
                            "can_steer_descendants" to ToolProperty("boolean", "Allow steering its own subtree."),
                            "budget_tokens" to ToolProperty("integer", "Optional token budget cap."),
                            "max_turns" to ToolProperty("integer", "Optional max turn cap."),
                            "result_artifact_key" to ToolProperty("string", "Optional artifact key; when set, final turn output is automatically saved as an artifact on success."),
                        ) + AgentPolicyArgParser.controlProperties(isSubagentSystemPromptAllowed()),
                        required = listOf("name", "model_id", "task"),
                    ),
                )
            }
            add(def("orch_agent_list", "List all agents, groups, budgets, and live states in this organization.", emptyMap()))
            if (canSpawn) {
                add(
                    def(
                        "orch_agent_configure",
                        "Root/ancestor full control: update a descendant agent's model, thinking level, permission profile, tool groups, MCP, or comm policy. Pass rerun=true to immediately wake the agent with the new config.",
                        mapOf(
                            "agent_id" to ToolProperty("string", "Target descendant agent ID."),
                            "model_id" to ToolProperty("string", "Optional new allowed model ID."),
                            "rerun" to ToolProperty("boolean", "If true, immediately rerun the agent with updated config (default false)."),
                            "instruction" to ToolProperty("string", "Optional instruction used when rerun=true."),
                        ) + AgentPolicyArgParser.controlProperties(isSubagentSystemPromptAllowed()),
                        required = listOf("agent_id"),
                    ),
                )
                add(
                    def(
                        "orch_agent_rerun",
                        "Rerun/wake a FAILED, STOPPED, or IDLE descendant agent with its existing context and current model/policy config.",
                        mapOf(
                            "agent_id" to ToolProperty("string", "Target descendant agent ID."),
                            "instruction" to ToolProperty("string", "Optional follow-up instruction for the rerun."),
                        ),
                        required = listOf("agent_id"),
                    ),
                )
                add(
                    def(
                        "orch_agent_cancel",
                        "Cancel a single descendant agent's live run without E-Stopping the whole group, setting it to STOPPED and releasing its task leases.",
                        mapOf(
                            "agent_id" to ToolProperty("string", "Target descendant agent ID."),
                            "reason" to ToolProperty("string", "Optional cancellation reason."),
                        ),
                        required = listOf("agent_id"),
                    ),
                )
                add(
                    def(
                        "orch_agent_delete",
                        "Permanently delete a single descendant agent, removing group memberships and releasing task leases. Rejected if RUNNING or has undelivered messages unless force=true.",
                        mapOf(
                            "agent_id" to ToolProperty("string", "Target descendant agent ID."),
                            "force" to ToolProperty("boolean", "Force stop & delete even if running or undelivered messages exist (default false)."),
                        ),
                        required = listOf("agent_id"),
                    ),
                )
            }
            add(
                def(
                    "orch_group_create",
                    "Create a dynamic agent group/squad within this organization.",
                    mapOf(
                        "name" to ToolProperty("string", "Unique group name."),
                        "description" to ToolProperty("string", "Group purpose."),
                        "lead_agent_id" to ToolProperty("string", "Optional lead agent ID."),
                        "member_ids" to ToolProperty("array", "Optional initial member agent IDs.", items = ToolProperty("string", "Agent ID")),
                        "budget_tokens" to ToolProperty("integer", "Optional group token budget."),
                    ),
                    required = listOf("name"),
                ),
            )
            add(
                def(
                    "orch_group_add_member",
                    "Add an agent to an existing group.",
                    mapOf(
                        "group_id" to ToolProperty("string", "Group ID."),
                        "agent_id" to ToolProperty("string", "Agent ID."),
                        "member_role" to ToolProperty("string", "Role in group: member or lead."),
                    ),
                    required = listOf("group_id", "agent_id"),
                ),
            )
            add(
                def(
                    "orch_group_delete",
                    "Delete a dynamic group from this organization, optionally stopping and deleting its non-root member agents.",
                    mapOf(
                        "group_id" to ToolProperty("string", "Group ID to delete."),
                        "delete_agents" to ToolProperty("boolean", "Also stop and delete non-root agents in this group (default false)."),
                        "purge" to ToolProperty("boolean", "Also purge tasks, artifacts, and subscriptions belonging to this group/deleted agents (defaults to delete_agents)."),
                    ),
                    required = listOf("group_id"),
                ),
            )
            add(
                def(
                    "orch_send_message",
                    "Send a durable, idempotent message directly to a peer agent (to_agent_id) or a dynamic group (to_group_id) without routing through root.",
                    mapOf(
                        "to_agent_id" to ToolProperty("string", "Target agent ID (mutually exclusive with to_group_id)."),
                        "to_group_id" to ToolProperty("string", "Target group ID for fan-out."),
                        "body" to ToolProperty("string", "Message content."),
                        "kind" to ToolProperty("string", "DIRECT, QUESTION, RESULT, HANDOFF, DECISION, or BROADCAST."),
                        "priority" to ToolProperty("string", "LOW, NORMAL, HIGH, or URGENT."),
                        "thread_id" to ToolProperty("string", "Optional thread ID."),
                        "idempotency_key" to ToolProperty("string", "Optional deduplication key."),
                    ),
                    required = listOf("body"),
                ),
            )
            add(
                def(
                    "orch_read_inbox",
                    "Read unacknowledged messages in this agent's durable inbox in monotonic sequence order.",
                    mapOf("limit" to ToolProperty("integer", "Max messages to return (1..100).")),
                ),
            )
            add(
                def(
                    "orch_ack_message",
                    "Acknowledge processing of an inbox message by ID.",
                    mapOf("message_id" to ToolProperty("string", "Message ID to acknowledge.")),
                    required = listOf("message_id"),
                ),
            )
            add(
                def(
                    "orch_inspect_agent",
                    "Pull-based, redacted live introspection of an agent's active streaming output, reasoning thoughts, tool calls, and paginated session history.",
                    mapOf(
                        "agent_id" to ToolProperty("string", "Target agent ID."),
                        "include_live" to ToolProperty("boolean", "Include live streaming state (default true)."),
                        "include_thoughts" to ToolProperty("boolean", "Include provider reasoning/thinking trace on demand (default false unless enabled in Settings; pass true to inspect thinking)."),
                        "include_tools" to ToolProperty("boolean", "Include live/historical tool calls (default true)."),
                        "include_history" to ToolProperty("boolean", "Include persisted history messages (default true)."),
                        "full_history" to ToolProperty("boolean", "Return all persisted chat messages in chronological order without pagination or character truncation (default false)."),
                        "history_limit" to ToolProperty("integer", "Max persisted messages when full_history=false (default 10, max 500)."),
                        "before_sequence" to ToolProperty("integer", "Pagination cursor runSequence."),
                        "max_chars" to ToolProperty("integer", "Character budget cap (default 6000; 0 or full_history=true for unlimited)."),
                    ),
                    required = listOf("agent_id"),
                ),
            )
            add(
                def(
                    "orch_steer_agent",
                    "Intervene and redirect a running or idle descendant agent using SOFT_BOUNDARY (yield at tool round) or HARD_PREEMPT (safe stop + redirect).",
                    mapOf(
                        "agent_id" to ToolProperty("string", "Target agent ID."),
                        "instruction" to ToolProperty("string", "Redirect/steering instruction."),
                        "mode" to ToolProperty("string", "SOFT_BOUNDARY or HARD_PREEMPT."),
                    ),
                    required = listOf("agent_id", "instruction"),
                ),
            )
            add(
                def(
                    "orch_subscribe",
                    "Subscribe to organization events and optionally enter context-preserving sleep (releasing concurrency slots) until a matching event wakes this agent.",
                    mapOf(
                        "event_types" to ToolProperty("array", "Event types (e.g. TASK_UNBLOCKED, TASK_COMPLETED, MESSAGE_RECEIVED, AGENT_TERMINAL, ARTIFACT_UPDATED).", items = ToolProperty("string", "EventType")),
                        "filter_task_id" to ToolProperty("string", "Optional task ID filter."),
                        "filter_group_id" to ToolProperty("string", "Optional group ID filter."),
                        "filter_sender_id" to ToolProperty("string", "Optional actor/sender ID filter."),
                        "filter_artifact_key" to ToolProperty("string", "Optional artifact key filter."),
                        "wake_prompt" to ToolProperty("string", "Optional reminder injected on wakeup."),
                        "one_shot" to ToolProperty("boolean", "Auto-deactivate after first match (default true)."),
                        "enter_sleep" to ToolProperty("boolean", "Transition to SLEEPING state (default true)."),
                    ),
                    required = listOf("event_types"),
                ),
            )
            add(
                def(
                    "orch_wait",
                    "Bounded wait for an agent turn to finish, a task to reach a terminal state, or a message to be acknowledged.",
                    mapOf(
                        "agent_id" to ToolProperty("string", "Optional agent ID to wait until idle/terminal."),
                        "group_id" to ToolProperty("string", "Optional group ID to wait on non-root members (any or all)."),
                        "wait_mode" to ToolProperty("string", "For group_id wait: any (default, returns on first finished member) or all."),
                        "task_id" to ToolProperty("string", "Optional task ID to wait until completed/failed/cancelled."),
                        "message_id" to ToolProperty("string", "Optional message ID to wait until acknowledged."),
                        "timeout_ms" to ToolProperty("integer", "Max wait in milliseconds (200..60000, default 15000)."),
                    ),
                ),
            )
            add(
                def(
                    "orch_budget_mode",
                    "Root-only: enable or disable Unlimited Budget Mode for this organization (bypasses token and turn budget caps while still tracking spent_tokens).",
                    mapOf("unlimited" to ToolProperty("boolean", "True to disable token/turn caps, false to re-enable bounded budgets.")),
                    required = listOf("unlimited"),
                ),
            )
            add(
                def(
                    "orch_estop",
                    "Emergency-stop all non-root agents in this organization (or only a specific group when group_id is provided).",
                    mapOf(
                        "reason" to ToolProperty("string", "Reason for E-Stop."),
                        "group_id" to ToolProperty("string", "Optional group ID to E-Stop only that group without affecting other agents."),
                    ),
                ),
            )
            add(
                def(
                    "orch_resume",
                    "Resume an E-Stopped organization (or a specific E-Stopped group when group_id is provided).",
                    mapOf(
                        "group_id" to ToolProperty("string", "Optional group ID to resume only that group."),
                    ),
                ),
            )
        }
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
            "orch_agent_spawn" -> handleSpawn(callerId, args, ctx)
            "orch_agent_configure" -> handleConfigure(rootId, callerId, args, ctx)
            "orch_agent_rerun" -> {
                val targetId = reqStr(args, "agent_id")
                val ok = coordinator.rerunAgent(rootId, callerId, targetId, optStr(args, "instruction"))
                """{"agent_id":"$targetId","rerun_started":$ok}"""
            }
            "orch_agent_cancel" -> {
                val targetId = reqStr(args, "agent_id")
                val ok = coordinator.cancelAgent(rootId, callerId, targetId, optStr(args, "reason"))
                """{"agent_id":"$targetId","cancelled":$ok,"state":"STOPPED"}"""
            }
            "orch_agent_delete" -> {
                val res = coordinator.deleteAgent(rootId, callerId, reqStr(args, "agent_id"), optBool(args, "force") ?: false)
                buildJsonObject {
                    put("agent_id", res.agentId)
                    put("deleted", true)
                    put("removed_from_groups", res.removedFromGroups)
                    put("released_tasks", res.releasedTasks)
                    put("deleted_messages", res.deletedMessages)
                    put("deleted_subscriptions", res.deletedSubscriptions)
                }.toString()
            }
            "orch_agent_list" -> handleList(rootId)
            "orch_group_create" -> handleGroupCreate(rootId, callerId, args)
            "orch_group_add_member" -> handleGroupAddMember(rootId, callerId, args)
            "orch_group_delete" -> handleGroupDelete(rootId, callerId, args)
            "orch_send_message" -> handleSendMessage(rootId, callerId, args)
            "orch_read_inbox" -> handleReadInbox(callerId, args)
            "orch_ack_message" -> {
                val ok = coordinator.messageBus.ack(reqStr(args, "message_id"), callerId)
                """{"acked":$ok}"""
            }
            "orch_inspect_agent" -> handleInspect(callerId, args)
            "orch_steer_agent" -> handleSteer(callerId, args)
            "orch_subscribe" -> handleSubscribe(rootId, callerId, args)
            "orch_wait" -> handleWait(rootId, callerId, args)
            "orch_budget_mode" -> {
                check(callerId == rootId) { "Only the root agent may change budget mode" }
                val unlimited = optBool(args, "unlimited") ?: error("unlimited is required")
                coordinator.setUnlimitedBudgetOverride(rootId, unlimited)
                """{"root_conversation_id":"$rootId","unlimited_budget_mode":$unlimited}"""
            }
            "orch_estop" -> {
                check(callerId == rootId) { "Only the root agent may trigger E-Stop" }
                val groupId = optStr(args, "group_id")
                if (groupId != null) {
                    val affected = coordinator.triggerGroupEstop(rootId, groupId, optStr(args, "reason"))
                    """{"estopped":true,"scope":"group","group_id":"$groupId","affected_agents":$affected}"""
                } else {
                    val epoch = coordinator.triggerEstop(rootId, optStr(args, "reason"))
                    """{"estopped":true,"scope":"organization","estop_epoch":$epoch}"""
                }
            }
            "orch_resume" -> {
                check(callerId == rootId) { "Only the root agent may resume E-Stop" }
                val groupId = optStr(args, "group_id")
                if (groupId != null) {
                    val resumed = coordinator.resumeGroup(rootId, groupId)
                    """{"estopped":false,"scope":"group","group_id":"$groupId","resumed_agents":$resumed}"""
                } else {
                    val epoch = coordinator.resumeOrg(rootId)
                    """{"estopped":false,"scope":"organization","estop_epoch":$epoch}"""
                }
            }
            else -> error("Unknown orchestration tool: $name")
        }
        ToolExecutionResult(out, structuredContent = out)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        ToolExecutionResult("Error: ${error.message ?: "Orchestration operation failed"}", isError = true)
    }

    private suspend fun handleSpawn(callerId: String, args: JsonObject, ctx: GenerationContext): String {
        val modelId = reqStr(args, "model_id")
        if (!ctx.subagentModelIds.isNullOrEmpty()) {
            require(modelId in ctx.subagentModelIds.orEmpty()) { "model_id '$modelId' is not allowed" }
        }
        val caps = OrchAgentCapabilities(
            canSpawn = optBool(args, "can_spawn") ?: false,
            canInspectPeers = optBool(args, "can_inspect_peers") ?: false,
            canSteerDescendants = optBool(args, "can_steer_descendants") ?: false,
        )
        val child = coordinator.spawnAgent(
            parentAgentId = callerId,
            name = reqStr(args, "name"),
            role = optStr(args, "role") ?: "worker",
            modelId = modelId,
            task = reqStr(args, "task"),
            requestedCapabilities = caps,
            groupId = optStr(args, "group_id"),
            budgetTokens = optLong(args, "budget_tokens") ?: 0L,
            maxTurns = optInt(args, "max_turns") ?: 0,
            parentContext = ctx,
            controlOverride = AgentPolicyArgParser.parseControlOverride(args, ctx, defaultMcpEnabled = false, allowFullAccessForBackground = true, allowCustomSystemPrompt = isSubagentSystemPromptAllowed()),
        )
        val ctrl = coordinator.agentControlStore.get(child.conversationId)
        return buildJsonObject {
            put("agent_id", child.conversationId)
            put("name", child.name)
            put("role", child.role)
            put("depth", child.depth)
            put("status", child.lifecycleState)
            ctrl?.permissionProfile?.let { put("effective_permission_profile", it.wireValue) }
            ctrl?.resultArtifactKey?.let { put("result_artifact_key", it) }
            put("has_custom_system_prompt", !ctrl?.customSystemPrompt.isNullOrBlank())
        }.toString()
    }

    private suspend fun handleConfigure(rootId: String, callerId: String, args: JsonObject, ctx: GenerationContext): String {
        val targetId = reqStr(args, "agent_id")
        val requestedModel = optStr(args, "model_id")
        if (requestedModel != null && !ctx.subagentModelIds.isNullOrEmpty()) {
            require(requestedModel in ctx.subagentModelIds.orEmpty()) { "model_id '$requestedModel' is not allowed" }
        }
        val override = AgentPolicyArgParser.parseControlOverride(args, ctx, defaultMcpEnabled = false, allowFullAccessForBackground = true, allowCustomSystemPrompt = isSubagentSystemPromptAllowed())
        val applied = coordinator.configureAgent(callerId, targetId, override, ctx)
        val rerun = optBool(args, "rerun") == true
        val rerunStarted = if (rerun) coordinator.rerunAgent(rootId, callerId, targetId, optStr(args, "instruction")) else false
        return buildJsonObject {
            put("agent_id", targetId)
            put("configured", true)
            put("config_dirty", !rerunStarted)
            if (rerun) put("rerun_started", rerunStarted)
            applied.modelId?.let { put("model_id", it) }
            applied.thinkingLevel?.let { put("thinking_level", it) }
            applied.permissionProfile?.let { put("permission_profile", it.wireValue); put("effective_permission_profile", it.wireValue) }
            applied.disabledToolGroups?.let { groups ->
                put("disabled_tool_groups", buildJsonArray { groups.sorted().forEach { add(JsonPrimitive(it)) } })
            }
            applied.mcpAccessPolicy?.let { put("mcp_enabled", it.enabled) }
            applied.commPolicy?.let { put("comm_policy", it.mode.name.lowercase()) }
            put("has_custom_system_prompt", !applied.customSystemPrompt.isNullOrBlank())
        }.toString()
    }

    private suspend fun handleList(rootId: String): String {
        val org = coordinator.orchDao.getOrg(rootId)
        val agents = coordinator.orchDao.listAgents(rootId)
        val groups = coordinator.orchDao.listGroups(rootId)
        return buildJsonObject {
            put("root_conversation_id", rootId)
            put("estopped", org?.estopped ?: false)
            put("estop_epoch", org?.estopEpoch ?: 0L)
            put("spent_tokens", org?.spentTokens ?: 0L)
            put("budget_tokens", org?.budgetTokens ?: 0L)
            put("unlimited_budget_mode", coordinator.isUnlimitedBudget(rootId))
            put("agents", buildJsonArray {
                agents.forEach { a ->
                    val (errText, errCode) = coordinator.resolveAgentError(a)
                    val lastTool = coordinator.resolveLastToolActivity(a.conversationId)
                    val ctrl = coordinator.agentControlStore.get(a.conversationId)
                    val undelivered = coordinator.orchDao.countUndeliveredMessages(a.conversationId)
                    add(buildJsonObject {
                        put("agent_id", a.conversationId)
                        put("parent_id", a.parentConversationId ?: "")
                        put("name", a.name)
                        put("role", a.role)
                        put("depth", a.depth)
                        put("state", a.lifecycleState)
                        put("can_spawn", a.canSpawn)
                        put("spent_tokens", a.spentTokens)
                        put("budget_tokens", a.budgetTokens)
                        put("turns_used", a.turnsUsed)
                        put("undelivered_messages", undelivered)
                        put("config_dirty", ctrl?.configDirty == true)
                        ctrl?.commPolicy?.let { put("comm_policy", it.mode.name.lowercase()) }
                        ctrl?.permissionProfile?.let { put("effective_permission_profile", it.wireValue) }
                        lastTool.toolName?.let { put("last_tool_name", it) }
                        lastTool.toolState?.let { put("last_tool_state", it) }
                        lastTool.toolAt?.let { put("last_tool_at", it) }
                        lastTool.toolResult?.let { put("last_tool_result", it) }
                        errText?.let { put("error_text", it) }
                        errCode?.let { put("error_code", it) }
                    })
                }
            })
            val agentsById = agents.associateBy { it.conversationId }
            put("groups", buildJsonArray {
                groups.forEach { g ->
                    val memberIds = coordinator.orchDao.listGroupMemberIds(g.id)
                    val nonRootMembers = memberIds.mapNotNull { agentsById[it] }.filter { it.depth > 0 }
                    val groupEstopped = nonRootMembers.isNotEmpty() &&
                        nonRootMembers.all { it.lifecycleState == "ESTOPPED" }
                    add(buildJsonObject {
                        put("group_id", g.id)
                        put("name", g.name)
                        put("lead_agent_id", g.leadAgentId ?: "")
                        put("estopped", groupEstopped)
                        put("member_ids", buildJsonArray { memberIds.forEach { add(JsonPrimitive(it)) } })
                    })
                }
            })
        }.toString()
    }

    private suspend fun handleGroupCreate(rootId: String, callerId: String, args: JsonObject): String {
        val members = ((args["member_ids"] ?: args["initial_member_ids"]) as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        val group = coordinator.createGroup(
            rootConversationId = rootId,
            actorAgentId = callerId,
            name = reqStr(args, "name"),
            description = optStr(args, "description").orEmpty(),
            leadAgentId = optStr(args, "lead_agent_id"),
            budgetTokens = optLong(args, "budget_tokens") ?: 0L,
            initialMemberIds = members,
        )
        return buildJsonObject {
            put("group_id", group.id)
            put("name", group.name)
        }.toString()
    }

    private suspend fun handleGroupAddMember(rootId: String, callerId: String, args: JsonObject): String {
        coordinator.addGroupMember(
            rootConversationId = rootId,
            actorAgentId = callerId,
            groupId = reqStr(args, "group_id"),
            agentId = reqStr(args, "agent_id"),
            memberRole = optStr(args, "member_role") ?: "member",
        )
        return """{"ok":true}"""
    }

    private suspend fun handleGroupDelete(rootId: String, callerId: String, args: JsonObject): String {
        val deleteAgents = optBool(args, "delete_agents") ?: false
        val res = coordinator.deleteGroup(
            rootConversationId = rootId,
            callerAgentId = callerId,
            groupId = reqStr(args, "group_id"),
            deleteAgents = deleteAgents,
            purge = optBool(args, "purge") ?: deleteAgents,
            dryRun = optBool(args, "dry_run") ?: false,
            purgeOrphaned = optBool(args, "purge_orphaned_messages") ?: false,
        )
        return buildJsonObject {
            put("group_id", res.groupId)
            put("deleted", res.deleted)
            put("dry_run", res.dryRun)
            put("deleted_agent_ids", buildJsonArray { res.deletedAgentIds.forEach { add(JsonPrimitive(it)) } })
            put("deleted_tasks", res.deletedTasks)
            put("deleted_artifacts", res.deletedArtifacts)
            put("deleted_subscriptions", res.deletedSubscriptions)
            put("deleted_messages", res.deletedMessages)
        }.toString()
    }

    private suspend fun handleWait(rootId: String, callerId: String, args: JsonObject): String {
        val res = coordinator.waiter.wait(
            rootConversationId = rootId,
            agentId = optStr(args, "agent_id"),
            groupId = optStr(args, "group_id"),
            waitMode = optStr(args, "wait_mode") ?: "any",
            taskId = optStr(args, "task_id"),
            messageId = optStr(args, "message_id"),
            timeoutMs = optLong(args, "timeout_ms") ?: 15_000L,
            callerAgentId = callerId,
        )
        return buildJsonObject {
            put("completed", res.completed)
            put("timed_out", res.timedOut)
            put("target_type", res.targetType)
            put("target_id", res.targetId)
            put("status", res.status)
            res.targetSucceeded?.let { put("target_succeeded", it) }
            put("wait_reason", res.waitReason)
            put("elapsed_ms", res.elapsedMs)
        }.toString()
    }

    private suspend fun handleSendMessage(rootId: String, callerId: String, args: JsonObject): String {
        val toAgent = optStr(args, "to_agent_id")
        val toGroup = optStr(args, "to_group_id")
        require((toAgent != null) xor (toGroup != null)) {
            "Specify exactly one of to_agent_id or to_group_id"
        }
        val kind = optStr(args, "kind")?.let { runCatching { OrchMessageKind.valueOf(it.uppercase()) }.getOrNull() }
            ?: if (toGroup != null) OrchMessageKind.BROADCAST else OrchMessageKind.DIRECT
        val priority = optStr(args, "priority")?.let { runCatching { OrchMessagePriority.valueOf(it.uppercase()) }.getOrNull() }
            ?: OrchMessagePriority.NORMAL
        val res = if (toAgent != null) {
            coordinator.messageBus.sendDirect(
                rootConversationId = rootId,
                fromAgentId = callerId,
                toAgentId = toAgent,
                body = reqStr(args, "body"),
                kind = kind,
                priority = priority,
                threadId = optStr(args, "thread_id"),
                idempotencyKey = optStr(args, "idempotency_key"),
            )
        } else {
            coordinator.messageBus.sendToGroup(
                rootConversationId = rootId,
                fromAgentId = callerId,
                groupId = checkNotNull(toGroup),
                body = reqStr(args, "body"),
                kind = kind,
                priority = priority,
                threadId = optStr(args, "thread_id"),
                idempotencyKey = optStr(args, "idempotency_key"),
            )
        }
        return buildJsonObject {
            put("message_ids", buildJsonArray { res.messageIds.forEach { add(JsonPrimitive(it)) } })
            put("deduplicated", res.deduplicated)
            put("delivered_recipients", buildJsonArray { res.deliveredRecipients.forEach { add(JsonPrimitive(it)) } })
            put("recipient_statuses", buildJsonArray {
                res.recipientStatuses.forEach { st ->
                    add(buildJsonObject {
                        put("agent_id", st.agentId)
                        put("message_id", st.messageId)
                        put("delivery_state", st.deliveryState)
                    })
                }
            })
        }.toString()
    }

    private suspend fun handleReadInbox(callerId: String, args: JsonObject): String {
        val msgs = coordinator.messageBus.readInbox(callerId, optInt(args, "limit") ?: 30)
        return buildJsonArray {
            msgs.forEach { m ->
                add(buildJsonObject {
                    put("message_id", m.id)
                    put("seq", m.recipientSeq)
                    put("from_agent_id", m.fromAgentId)
                    put("thread_id", m.threadId ?: "")
                    put("kind", m.kind)
                    put("priority", m.priority)
                    put("delivery_state", m.deliveryState)
                    put("body", m.body)
                })
            }
        }.toString()
    }

    private suspend fun handleInspect(callerId: String, args: JsonObject): String {
        val snap = coordinator.inspector.inspect(
            callerAgentId = callerId,
            targetAgentId = reqStr(args, "agent_id"),
            includeLive = optBool(args, "include_live") ?: true,
            includeThoughts = optBool(args, "include_thoughts") ?: optBool(args, "includeThoughts") ?: defaultIncludeThoughts(),
            includeTools = optBool(args, "include_tools") ?: true,
            includeHistory = optBool(args, "include_history") ?: true,
            fullHistory = optBool(args, "full_history") ?: false,
            historyLimit = optInt(args, "history_limit") ?: 10,
            beforeSequence = optLong(args, "before_sequence"),
            maxChars = optInt(args, "max_chars") ?: 6000,
        )
        return json.encodeToString(snap)
    }

    private suspend fun handleSteer(callerId: String, args: JsonObject): String {
        val mode = optStr(args, "mode")?.let { runCatching { OrchSteerMode.valueOf(it.uppercase()) }.getOrNull() }
            ?: OrchSteerMode.SOFT_BOUNDARY
        val res = coordinator.steerController.steer(
            callerAgentId = callerId,
            targetAgentId = reqStr(args, "agent_id"),
            instruction = reqStr(args, "instruction"),
            mode = mode,
        )
        return buildJsonObject {
            put("target_agent_id", res.targetAgentId)
            put("mode", res.mode.name)
            put("preempted_live_run", res.preemptedLiveRun)
            put("accepted", res.accepted)
        }.toString()
    }

    private suspend fun handleSubscribe(rootId: String, callerId: String, args: JsonObject): String {
        val rawTypes = (args["event_types"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        val types = rawTypes.map { OrchEventType.valueOf(it.uppercase()) }.toSet()
        val sub = coordinator.eventBus.subscribe(
            rootConversationId = rootId,
            subscriberAgentId = callerId,
            eventTypes = types,
            filterTaskId = optStr(args, "filter_task_id"),
            filterGroupId = optStr(args, "filter_group_id"),
            filterSenderId = optStr(args, "filter_sender_id"),
            filterArtifactKey = optStr(args, "filter_artifact_key"),
            wakePrompt = optStr(args, "wake_prompt"),
            oneShot = optBool(args, "one_shot") ?: true,
            enterSleep = optBool(args, "enter_sleep") ?: true,
        )
        return buildJsonObject {
            put("subscription_id", sub.id)
            put("active", sub.active)
            put("estop_epoch", sub.estopEpoch)
        }.toString()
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

    private fun optBool(args: JsonObject, key: String): Boolean? =
        (args[key] as? JsonPrimitive)?.booleanOrNull

    private fun optInt(args: JsonObject, key: String): Int? =
        (args[key] as? JsonPrimitive)?.intOrNull

    private fun optLong(args: JsonObject, key: String): Long? =
        (args[key] as? JsonPrimitive)?.longOrNull

    companion object {
        val NAMES = setOf(
            "orch_agent_spawn", "orch_agent_configure", "orch_agent_rerun", "orch_agent_cancel", "orch_agent_delete",
            "orch_agent_list",
            "orch_group_create",
            "orch_group_add_member",
            "orch_group_delete",
            "orch_send_message",
            "orch_read_inbox",
            "orch_ack_message",
            "orch_inspect_agent",
            "orch_steer_agent",
            "orch_subscribe",
            "orch_wait",
            "orch_budget_mode",
            "orch_estop",
            "orch_resume",
        )
    }
}
