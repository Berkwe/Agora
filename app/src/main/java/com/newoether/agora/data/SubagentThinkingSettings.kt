package com.newoether.agora.data

import com.newoether.agora.model.ModelThinkingCapability
import com.newoether.agora.model.ThinkingLevels
import com.newoether.agora.model.ThinkingResolution
import kotlinx.serialization.Serializable

/** A user preference, not a permission or a model-supplied spawn argument. */
@Serializable
internal data class SubagentThinkingSettings(
    val enabled: Boolean = true,
    val effort: String = ThinkingLevels.DefaultEffort,
    val budgetEnabled: Boolean = false,
    val budgetTokens: Int = ThinkingLevels.DefaultBudgetTokens,
) {
    fun normalized() = copy(
        effort = ThinkingLevels.normalize(effort),
        budgetTokens = budgetTokens.coerceAtLeast(1),
    )

    /** Project the same accepted controls shown by the UI; providers resolve again at the wire. */
    fun forCapability(capability: ModelThinkingCapability): SubagentThinkingSettings {
        val resolved = ThinkingResolution.resolve(capability, enabled, effort, budgetEnabled, budgetTokens)
        return copy(
            enabled = resolved.enabled,
            effort = resolved.effort ?: capability.nearestEffort(effort) ?: ThinkingLevels.DefaultEffort,
            budgetEnabled = resolved.budgetTokens != null,
            budgetTokens = resolved.budgetTokens ?: if (capability.supportsThinkingBudget) {
                capability.clampBudget(budgetTokens)
            } else ThinkingLevels.DefaultBudgetTokens,
        )
    }
}

/** Keep null/partial inherited settings exactly as before when the user has no override. */
internal fun subagentConversationSettings(
    inherited: ConversationSettings?,
    thinking: SubagentThinkingSettings?,
): ConversationSettings? = thinking?.let {
    (inherited ?: ConversationSettings()).copy(
        thinkingEnabled = it.enabled,
        thinkingLevel = it.effort,
        thinkingBudgetEnabled = it.budgetEnabled,
        thinkingBudgetTokens = it.budgetTokens,
    )
} ?: inherited
