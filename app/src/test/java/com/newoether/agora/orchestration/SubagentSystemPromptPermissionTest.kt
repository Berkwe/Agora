package com.newoether.agora.orchestration

import com.newoether.agora.tool.AgentPolicyArgParser
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SubagentSystemPromptPermissionTest {

    private val parentCtx = GenerationContext(conversationId = "root-1")

    @Test
    fun `system_prompt schema is exposed only when permission is enabled`() {
        assertTrue("system_prompt" in AgentPolicyArgParser.controlProperties(allowSystemPrompt = true))
        assertFalse("system_prompt" in AgentPolicyArgParser.controlProperties(allowSystemPrompt = false))
    }

    @Test
    fun `parseControlOverride rejects system_prompt when disabled in Settings`() {
        val args = JsonObject(mapOf("system_prompt" to JsonPrimitive("You are a SQLi specialist.")))
        try {
            AgentPolicyArgParser.parseControlOverride(args, parentCtx, allowCustomSystemPrompt = false)
            fail("Expected IllegalStateException when disabled")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("disabled in Settings"))
        }
    }

    @Test
    fun `parseControlOverride sets and clears customSystemPrompt when enabled`() {
        val setArgs = JsonObject(mapOf("system_prompt" to JsonPrimitive("  Focused pentest worker  ")))
        val setOverride = AgentPolicyArgParser.parseControlOverride(setArgs, parentCtx, allowCustomSystemPrompt = true)
        assertEquals("Focused pentest worker", setOverride.customSystemPrompt)
        assertFalse(setOverride.clearCustomSystemPrompt)

        val resolvedAfterSet = AgentControlConfigStore.resolveCustomSystemPrompt(null, setOverride)
        assertEquals("Focused pentest worker", resolvedAfterSet)

        // Omitting system_prompt preserves existing value
        val keepOverride = AgentPolicyArgParser.parseControlOverride(JsonObject(emptyMap()), parentCtx, allowCustomSystemPrompt = true)
        assertEquals("Focused pentest worker", AgentControlConfigStore.resolveCustomSystemPrompt(resolvedAfterSet, keepOverride))

        // Passing blank string clears existing custom system prompt
        val clearArgs = JsonObject(mapOf("system_prompt" to JsonPrimitive("")))
        val clearOverride = AgentPolicyArgParser.parseControlOverride(clearArgs, parentCtx, allowCustomSystemPrompt = true)
        assertTrue(clearOverride.clearCustomSystemPrompt)
        assertNull(AgentControlConfigStore.resolveCustomSystemPrompt(resolvedAfterSet, clearOverride))
    }
}
