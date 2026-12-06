package com.newoether.agora.automation

import com.newoether.agora.api.captureProviderRequest
import com.newoether.agora.api.openai.OpenAiProvider
import com.newoether.agora.data.AgentToolPermissions
import com.newoether.agora.data.ConversationSettings
import com.newoether.agora.data.SubagentThinkingSettings
import com.newoether.agora.data.local.ConversationSettingsTransferEntity
import com.newoether.agora.data.repository.ConversationSettingsTransferCoordinator
import com.newoether.agora.model.ChatMessage
import com.newoether.agora.model.Participant
import com.newoether.agora.util.Constants
import com.newoether.agora.viewmodel.GenerationApiPathBuilder
import com.newoether.agora.viewmodel.GenerationApiPathRequest
import com.newoether.agora.viewmodel.RequestBuilderFixture
import io.mockk.coEvery
import io.mockk.every
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubagentThinkingWireTest {
    @Test
    fun spawnTransfersTheSelectedThinkingIntoAnActualProviderRequest() = runTest {
        val worker = SubagentManagerTest.Fixture(backgroundScope)
        every { worker.settings.agentToolPermissions } returns MutableStateFlow(AgentToolPermissions())
        val parent = ConversationSettings(
            thinkingLevel = "low", thinkingBudgetEnabled = true, thinkingBudgetTokens = 8192,
            codeExecutionEnabled = false, googleSearchEnabled = false, openAiWebSearchEnabled = false,
            shellEnabled = false, webSearchEnabled = false, disabledToolGroups = setOf("shell"),
        )
        val parentSettings = MutableStateFlow(mapOf("parent" to parent))
        every { worker.settings.conversationSettings } returns parentSettings
        val transfer = slot<ConversationSettingsTransferEntity>()
        coEvery { worker.dao.upsertConversationSettingsTransfer(capture(transfer)) } returns Unit
        val thinking = SubagentThinkingSettings(effort = "high")
        worker.thinking.value = mapOf("Provider:model" to thinking)
        val child = worker.spawn()
        val capturedTransfer = transfer.captured
        assertEquals(child, capturedTransfer.conversationId)
        // Later edits cannot change the snapshot already admitted for this child.
        worker.thinking.value = emptyMap()

        val fixture = RequestBuilderFixture(Constants.PROVIDER_OPENAI, false)
        val childSettings = MutableStateFlow(emptyMap<String, ConversationSettings>())
        every { fixture.settings.conversationSettings } returns childSettings
        every { fixture.settings.agentToolPermissions } returns MutableStateFlow(AgentToolPermissions())
        coEvery { worker.dao.getConversationSettingsTransfer(child) } returns capturedTransfer
        coEvery { fixture.settings.setConversationSettingsAndAwait(child, any()) } coAnswers {
            childSettings.value = mapOf(child to checkNotNull(secondArg<ConversationSettings?>()))
        }
        ConversationSettingsTransferCoordinator(worker.repository, fixture.settings).complete(child)
        assertEquals(parent.copy(
            thinkingEnabled = true, thinkingLevel = "high", thinkingBudgetEnabled = false, thinkingBudgetTokens = 4096,
        ), childSettings.value[child]?.copy(delegatedToolCeiling = null))
        assertEquals(parent, parentSettings.value["parent"])

        coEvery { fixture.conversations.getConversation(child) } returns worker.children[child]
        val admitted = fixture.builder.captureAdmissionSnapshot(child, "run", fixture.modelId)
        assertFalse(admitted.context.subagentToolsEnabled)
        assertFalse(admitted.context.accessPastConversations)
        assertFalse(admitted.context.shellEnabled)
        assertFalse(admitted.context.webSearchEnabled)
        val path = GenerationApiPathBuilder(fixture.conversations, { it }, toolDefinitions = { emptyList() })
            .build(GenerationApiPathRequest(null, child, admitted.config, admitted.context, emptyList()))
        val body = captureProviderRequest(
            OpenAiProvider(),
            listOf(ChatMessage(id = "task", text = "Task", participant = Participant.USER)),
            path.providerConfig,
        )
        assertEquals("high", body["reasoning_effort"]?.jsonPrimitive?.content)
        assertTrue(body["tools"] == null || body["tools"] == JsonArray(emptyList()))
    }

    @Test
    fun noPreferenceLeavesLegacyThinkingFieldsUnset() = runTest {
        val worker = SubagentManagerTest.Fixture(backgroundScope)
        every { worker.settings.agentToolPermissions } returns MutableStateFlow(AgentToolPermissions())
        val transfer = slot<ConversationSettingsTransferEntity>()
        coEvery { worker.dao.upsertConversationSettingsTransfer(capture(transfer)) } returns Unit
        assertEquals(worker.spawn(), transfer.captured.conversationId)
        val legacy = transfer.captured.settingsJson?.let { Json.decodeFromString<ConversationSettings>(it) }
        assertNull(legacy?.thinkingEnabled)
        assertNull(legacy?.thinkingLevel)
        assertNull(legacy?.thinkingBudgetEnabled)
        assertNull(legacy?.thinkingBudgetTokens)
    }
}
