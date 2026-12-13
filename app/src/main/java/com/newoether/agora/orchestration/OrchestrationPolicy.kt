package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.model.OrchAgentCapabilities
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Runtime-enforced security, privilege-escalation, budget, deadlock, and redaction policies
 * for multi-agent orchestration.
 */
object OrchestrationPolicy {
    private val json = Json { ignoreUnknownKeys = true }

    private val secretPatterns: List<Regex> = listOf(
        Regex("""(?i)(authorization\s*[:=]\s*bearer\s+)[A-Za-z0-9._\-+/=]{8,}"""),
        Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-+/=]{16,}"""),
        Regex("""\bsk-[A-Za-z0-9_\-]{16,}"""),
        Regex("""\bAIza[0-9A-Za-z_\-]{20,}"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}"""),
        Regex("""(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|passwd)\s*[:=]\s*["']?[^\s"',;}{]{6,}["']?"""),
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----"""),
    )

    data class RedactionResult(
        val text: String,
        val redactedCount: Int,
    )

    fun redactSensitive(input: String): RedactionResult {
        if (input.isBlank()) return RedactionResult(input, 0)
        var current = input
        var count = 0
        for (pattern in secretPatterns) {
            current = pattern.replace(current) {
                count += 1
                "[REDACTED]"
            }
        }
        return RedactionResult(current, count)
    }

    fun decodeStringSet(raw: String?): Set<String> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { json.decodeFromString<List<String>>(it).toSet() }.getOrNull()
        }.orEmpty()

    fun decodeStringList(raw: String?): List<String> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { json.decodeFromString<List<String>>(it) }.getOrNull()
        }.orEmpty()

    fun encodeStrings(items: Collection<String>): String =
        json.encodeToString(items.distinct().sorted())

    /**
     * Enforces strict downward privilege monotonicity: a child can NEVER receive more
     * capabilities, depth, path write scope, or budget than its parent holds.
     */
    fun deriveChildCapabilities(
        org: OrchOrgEntity,
        parent: OrchAgentEntity,
        requested: OrchAgentCapabilities,
        requestedBudgetTokens: Long,
        unlimitedBudget: Boolean = false,
    ): Pair<OrchAgentCapabilities, Long> {
        val nextDepth = parent.depth + 1
        require(parent.depth == 0 || parent.canSpawn) {
            "Privilege violation: agent '${parent.name}' is not authorized to spawn children"
        }
        require(nextDepth <= org.maxDepth) {
            "Hierarchy depth limit exceeded: depth $nextDepth > maxDepth ${org.maxDepth}"
        }

        val parentTools = decodeStringSet(parent.allowedToolGroupsJson)
        val effectiveTools = when {
            parent.depth == 0 && parentTools.isEmpty() -> requested.allowedToolGroups
            requested.allowedToolGroups.isEmpty() -> parentTools
            else -> {
                val escalated = requested.allowedToolGroups - parentTools
                require(escalated.isEmpty()) {
                    "Privilege escalation denied: tool groups $escalated exceed parent's allowed set $parentTools"
                }
                requested.allowedToolGroups.intersect(parentTools)
            }
        }

        val parentPaths = decodeStringList(parent.writablePathPrefixesJson).map(::normalizePath)
        val requestedPaths = requested.writablePathPrefixes.map(::normalizePath)
        val effectivePaths = when {
            parentPaths.isEmpty() -> requestedPaths
            requestedPaths.isEmpty() -> parentPaths
            else -> {
                requestedPaths.forEach { childPath ->
                    require(parentPaths.any { isSubpathOrSame(childPath, it) }) {
                        "Privilege escalation denied: path '$childPath' is outside parent writable scope $parentPaths"
                    }
                }
                requestedPaths
            }
        }

        val effectiveCanSpawn = requested.canSpawn && nextDepth < org.maxDepth && (parent.depth == 0 || parent.canSpawn)
        val effectiveCanInspect = requested.canInspectPeers && (parent.depth == 0 || parent.canInspectPeers)
        val effectiveCanSteer = requested.canSteerDescendants && (parent.depth == 0 || parent.canSteerDescendants)

        // Budget clamping / validation against org and parent remaining budgets
        require(requestedBudgetTokens >= 0L) { "budget_tokens must be non-negative" }
        var effectiveBudget = if (unlimitedBudget) 0L else requestedBudgetTokens
        if (!unlimitedBudget && parent.budgetTokens > 0L) {
            val parentRemaining = (parent.budgetTokens - parent.spentTokens).coerceAtLeast(0L)
            require(parentRemaining > 0L) { "Parent agent '${parent.name}' has exhausted its token budget" }
            if (effectiveBudget == 0L || effectiveBudget > parentRemaining) {
                require(requestedBudgetTokens <= parentRemaining) {
                    "Budget escalation denied: requested $requestedBudgetTokens > parent remaining $parentRemaining"
                }
                effectiveBudget = parentRemaining
            }
        }
        if (!unlimitedBudget && org.budgetTokens > 0L) {
            val orgRemaining = (org.budgetTokens - org.spentTokens).coerceAtLeast(0L)
            require(orgRemaining > 0L) { "Organization token budget (${org.budgetTokens}) is exhausted" }
            if (effectiveBudget > orgRemaining) {
                require(requestedBudgetTokens <= orgRemaining) {
                    "Budget escalation denied: requested $requestedBudgetTokens > org remaining $orgRemaining"
                }
                effectiveBudget = orgRemaining
            }
        }

        return OrchAgentCapabilities(
            canSpawn = effectiveCanSpawn,
            canInspectPeers = effectiveCanInspect,
            canSteerDescendants = effectiveCanSteer,
            allowedToolGroups = effectiveTools,
            writablePathPrefixes = effectivePaths,
        ) to effectiveBudget
    }

    fun normalizePath(raw: String): String {
        val trimmed = raw.trim().replace('\\', '/')
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return trimmed.trimEnd('/')
    }

    fun isSubpathOrSame(candidate: String, prefix: String): Boolean {
        val c = normalizePath(candidate)
        val p = normalizePath(prefix)
        if (p == "/") return true
        return c == p || c.startsWith("$p/")
    }

    fun pathsConflict(pathA: String, pathB: String): Boolean {
        val a = normalizePath(pathA)
        val b = normalizePath(pathB)
        return isSubpathOrSame(a, b) || isSubpathOrSame(b, a)
    }
}

/**
 * In-memory wait-for graph preventing mutual-wait deadlocks across agents
 * (e.g., A waits on B while B waits on A, or 3-agent wait cycles).
 */
class WaitGraphGuard {
    private val lock = Any()
    private val waitingOn = mutableMapOf<String, Set<String>>()

    fun registerWait(waiterId: String, targetIds: Set<String>) {
        if (targetIds.isEmpty()) return
        synchronized(lock) {
            require(waiterId !in targetIds) { "Deadlock prevented: agent '$waiterId' cannot wait on itself" }
            val proposed = waitingOn.toMutableMap()
            proposed[waiterId] = (proposed[waiterId].orEmpty() + targetIds)
            if (hasCycleFrom(waiterId, proposed)) {
                throw IllegalStateException(
                    "Deadlock prevented: waiting on $targetIds from '$waiterId' creates a wait-for cycle",
                )
            }
            waitingOn[waiterId] = proposed.getValue(waiterId)
        }
    }

    fun clearWait(waiterId: String) {
        synchronized(lock) {
            waitingOn.remove(waiterId)
        }
    }

    private fun hasCycleFrom(start: String, edges: Map<String, Set<String>>): Boolean {
        val visited = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        edges[start]?.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (node == start) return true
            if (visited.add(node)) {
                edges[node]?.forEach(stack::addLast)
            }
        }
        return false
    }
}
