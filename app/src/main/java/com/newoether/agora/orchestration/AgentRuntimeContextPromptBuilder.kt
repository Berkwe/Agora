package com.newoether.agora.orchestration

import com.newoether.agora.data.local.ChatDao
import com.newoether.agora.data.local.OrchestrationDao

/**
 * Builds automatic runtime identity and orchestration context injected into the system prompt
 * for orchestration agents and classic subagents. Returns null for ordinary standalone user chats
 * when orchestration is disabled.
 */
class AgentRuntimeContextPromptBuilder(
    private val orchDao: OrchestrationDao,
    private val chatDao: ChatDao,
    private val agentControlStore: AgentControlConfigStore,
    private val isUnlimitedBudgetMode: (rootConversationId: String) -> Boolean,
) {
    suspend fun buildForConversation(
        conversationId: String,
        orchestrationEnabled: Boolean = false,
        antigravityMode: Boolean = false,
    ): String? {
        fun rootGuides(): String? = buildList {
            if (orchestrationEnabled) add(ORCHESTRATION_ROOT_GUIDE)
            if (antigravityMode) add(ANTIGRAVITY_ROOT_GUIDE)
        }.takeIf { it.isNotEmpty() }?.joinToString("\n\n")

        val orchAgent = orchDao.getAgent(conversationId)
        if (orchAgent != null) {
            val org = orchDao.getOrg(orchAgent.rootConversationId) ?: return rootGuides()
            val unlimited = isUnlimitedBudgetMode(orchAgent.rootConversationId)
            if (orchAgent.depth == 0) {
                val workerCount = orchDao.countNonRootAgents(orchAgent.rootConversationId)
                if (workerCount <= 0) return rootGuides()
                val budgetLine = if (unlimited || org.budgetTokens <= 0L) "UNLIMITED" else "${org.spentTokens}/${org.budgetTokens} tokens"
                return buildString {
                    appendLine("[AGORA ORCHESTRATION ROOT CONTEXT]")
                    appendLine("You are the Root orchestrator (agent_id=${orchAgent.conversationId}, active_subagents=$workerCount, max_depth=${org.maxDepth}, budget_mode=$budgetLine).")
                    appendLine("You can read any subagent's full chat transcript via orch_inspect_agent(agent_id=..., full_history=true) — pass include_thoughts=true whenever you also want to inspect the model's reasoning/thinking trace (hidden by default) — toggle unlimited mode via orch_budget_mode, and control subagents via orch_agent_configure / orch_agent_rerun / orch_agent_cancel / orch_agent_delete.")
                    rootGuides()?.let {
                        appendLine()
                        append(it)
                    }
                }.trim()
            }
            val parent = orchAgent.parentConversationId?.let { orchDao.getAgent(it) }
            val groupIds = orchDao.listAgentGroupIds(conversationId).toSet()
            val groups = if (groupIds.isEmpty()) {
                emptyList()
            } else {
                orchDao.listGroups(orchAgent.rootConversationId).filter { it.id in groupIds }
            }
            val control = agentControlStore.get(conversationId)
            val commPolicy = control?.commPolicy?.mode?.name ?: "ALL"
            val budgetDesc = when {
                unlimited -> "UNLIMITED (no token or turn cap)"
                orchAgent.budgetTokens <= 0L && orchAgent.maxTurns <= 0 -> "UNLIMITED (no token or turn cap)"
                else -> buildList {
                    if (orchAgent.budgetTokens > 0L) add("tokens=${orchAgent.spentTokens}/${orchAgent.budgetTokens}")
                    if (orchAgent.maxTurns > 0) add("turns=${orchAgent.turnsUsed}/${orchAgent.maxTurns}")
                }.joinToString(", ")
            }
            val groupDesc = if (groups.isEmpty()) {
                "none"
            } else {
                groups.joinToString(", ") { "${it.name} (${it.id})" }
            }
            return buildString {
                appendLine("[AGORA ORCHESTRATION SUBAGENT CONTEXT]")
                appendLine("You are a subagent operating inside an Agora multi-agent orchestration. You are NOT chatting directly with the end user; your parent/root supervisor coordinates your work and reads your outputs.")
                appendLine("- agent_id: ${orchAgent.conversationId}")
                appendLine("- name: ${orchAgent.name}")
                appendLine("- role: ${orchAgent.role}")
                appendLine("- depth: ${orchAgent.depth} / ${org.maxDepth}")
                appendLine("- root_agent_id: ${orchAgent.rootConversationId}")
                appendLine("- parent_agent_id: ${orchAgent.parentConversationId ?: orchAgent.rootConversationId}${parent?.let { " (${it.name})" }.orEmpty()}")
                appendLine("- groups: $groupDesc")
                appendLine("- capabilities: can_spawn=${orchAgent.canSpawn}, can_inspect_peers=${orchAgent.canInspectPeers}, can_steer_descendants=${orchAgent.canSteerDescendants}")
                appendLine("- communication_policy: $commPolicy")
                appendLine("- budget_mode: $budgetDesc")
                appendLine("Operational guidance: Focus on your assigned task, coordinate via orch_send_message / orch_read_inbox / orch_task_update / orch_artifact_put when appropriate, and return concrete, self-contained results for your supervisor.")
                if (antigravityMode) {
                    appendLine(ANTIGRAVITY_SUBAGENT_GUIDE)
                }
            }.trim()
        }

        val chat = chatDao.getConversation(conversationId)
        if (chat != null && (chat.origin == "subagent" || chat.parentConversationId != null)) {
            return buildString {
                appendLine("[AGORA SUBAGENT CONTEXT]")
                appendLine("You are an isolated subagent spawned by a parent agent. You are NOT chatting directly with the end user.")
                appendLine("- agent_id: ${chat.id}")
                appendLine("- name: ${chat.title}")
                chat.parentConversationId?.let { appendLine("- parent_conversation_id: $it") }
                appendLine("Operational guidance: Complete your assigned task thoroughly and return a clear, self-contained report for your parent agent.")
                if (antigravityMode) {
                    appendLine(ANTIGRAVITY_SUBAGENT_GUIDE)
                }
            }.trim()
        }

        return rootGuides()
    }

    companion object {
        internal const val ORCHESTRATION_ROOT_GUIDE =
            "## Orchestration\n" +
                "Multi-agent orchestration is enabled. For complex, multi-part, or parallelizable tasks, delegate bounded work to subagents via `orch_spawn` (or `orch_group_create` + `orch_group_spawn` for teams) and track dependencies with `orch_task_create` / `orch_artifact_put`.\n" +
                "Coordinate via `orch_send_message`, `orch_read_inbox`, and `orch_wait`, and inspect or steer running subagents with `orch_inspect_agent` / `orch_agent_configure` / `orch_agent_cancel`.\n" +
                "For straightforward single-step requests, answer directly without spawning subagents."

        internal const val ANTIGRAVITY_ROOT_GUIDE =
            "## Antigravity Mode (Mission & Progressive Checklist Workflow)\n" +
                "Antigravity UI Mode is active. The user sees a clean Mission Plan card that tracks your goal and checks off steps in real time, while raw thinking, tool traces, and inter-agent messages stay collapsed.\n" +
                "1. **Plan first**: For any multi-step task (3+ actions), immediately set a crisp goal (`goal_set` if enabled) and publish an ordered checklist of 3–8 short, plain-language imperative steps via `todo_write` (and `orch_task_create` for delegated tasks) before executing.\n" +
                "2. **Check off progressively**: Keep active step(s) marked `in_progress` and update each step to `completed` via `todo_write` as soon as it finishes so the user watches steady progress.\n" +
                "3. **Delegate cleanly**: Give subagents clear ownership and completion criteria; keep intermediate coordination inside orchestration tools rather than narrating raw `[ORCH_MAIL]` payloads or tool logs.\n" +
                "4. **Deliver a crisp completion message**: Once all steps are checked off, write one clean, well-structured final response summarizing outcomes, verified results, and any next steps. For trivial 1-step questions, answer directly without creating a plan."

        internal const val ANTIGRAVITY_SUBAGENT_GUIDE =
            "Antigravity Mode: Keep outputs concise and structured (findings, changes, verification, blockers). Update your assigned `orch_task_update` status cleanly and avoid verbose filler."
    }
}
