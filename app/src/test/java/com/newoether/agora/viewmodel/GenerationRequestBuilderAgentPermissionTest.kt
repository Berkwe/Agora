package com.newoether.agora.viewmodel

import com.newoether.agora.data.local.ChatEntity
import com.newoether.agora.util.Constants
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationRequestBuilderAgentPermissionTest {
    @Test
    fun childPermissionsRemainRestrictedUnderEveryGlobalToggleCombination() = runTest {
        val fixture = RequestBuilderFixture(Constants.PROVIDER_OPENAI, false)
        val todoEnabled = MutableStateFlow(true)
        val subagentEnabled = MutableStateFlow(true)
        every { fixture.settings.todoEnabled } returns todoEnabled
        every { fixture.settings.subagentToolsEnabled } returns subagentEnabled
        coEvery { fixture.conversations.getConversation("conversation") } returns
            ChatEntity("conversation", "Child", parentConversationId = "parent")
        for (todo in listOf(false, true)) {
            for (subagent in listOf(false, true)) {
                todoEnabled.value = todo
                subagentEnabled.value = subagent
                val admitted = fixture.builder.captureAdmissionSnapshot("conversation", "run", fixture.modelId)
                val projected = fixture.builder.captureContextProjectionSnapshot("conversation", fixture.modelId)
                for (context in listOf(admitted.context, projected.context)) {
                    assertEquals(todo, context.todoEnabled)
                    assertFalse(context.subagentToolsEnabled)
                    assertFalse(context.accessPastConversations)
                    assertTrue(context.shellEnabled)
                    assertTrue(context.skillReadAccess)
                }
            }
        }
        coVerify(exactly = 0) { fixture.conversations.getConversation("parent") }
    }

    @Test
    fun subagentAdmissionAndContextProjectionDisableDelegationAndHistoryButKeepOtherTools() = runTest {
        val fixture = RequestBuilderFixture(Constants.PROVIDER_OPENAI, false)
        coEvery { fixture.conversations.getConversation("conversation") } returns
            ChatEntity("conversation", "Child", parentConversationId = "parent")
        val admitted = fixture.builder.captureAdmissionSnapshot("conversation", "run", fixture.modelId)
        val projected = fixture.builder.captureContextProjectionSnapshot("conversation", fixture.modelId)
        for (context in listOf(admitted.context, projected.context)) {
            assertFalse(context.subagentToolsEnabled)
            assertFalse(context.accessPastConversations)
            assertTrue(context.shellEnabled)
            assertTrue(context.skillReadAccess)
            assertTrue(context.subagentCaller)
            assertFalse(context.agentToolCeiling.hasMcpScope())
            assertEquals(listOf(fixture.modelId), context.enabledModelIds)
        }
        coVerify(exactly = 0) { fixture.conversations.getConversation("parent") }
    }
}
