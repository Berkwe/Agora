package com.newoether.agora.data

import com.newoether.agora.model.ModelThinkingCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentThinkingSettingsTest {
    @Test
    fun inheritedSettingsRemainUnchangedWithoutAnOverride() {
        val inherited = ConversationSettings(thinkingLevel = "low", shellEnabled = false)
        assertSame(inherited, subagentConversationSettings(inherited, null))
        assertNull(subagentConversationSettings(null, null))
    }

    @Test
    fun modelCapabilityKeepsForcedThinkingOnAndUsesTheLowestEffort() {
        val capability = ModelThinkingCapabilities.forProvider("OpenAI", "gpt-6-astra")
        val displayed = SubagentThinkingSettings(enabled = false, effort = "high", budgetEnabled = true)
            .forCapability(capability)
        assertTrue(displayed.enabled)
        assertEquals("low", displayed.effort)
        assertFalse(displayed.budgetEnabled)
    }

    @Test
    fun budgetIsClampedWhenTheSelectedModelHasABudgetCeiling() {
        val capability = ModelThinkingCapabilities.forProvider("Qwen", "qwen-plus")
        val displayed = SubagentThinkingSettings(budgetEnabled = true, budgetTokens = Int.MAX_VALUE)
            .forCapability(capability)
        assertTrue(displayed.budgetEnabled)
        assertEquals(32768, displayed.budgetTokens)
    }
}
