package com.newoether.agora.orchestration

import com.newoether.agora.data.local.ChatDao
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.data.local.OrchTaskEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.model.ChatMessage
import com.newoether.agora.model.ConversationTodoItem
import com.newoether.agora.model.MessageSegment
import com.newoether.agora.model.MessageSource
import com.newoether.agora.model.Participant
import com.newoether.agora.model.PlanGoal
import com.newoether.agora.model.ToolExecutionStates
import com.newoether.agora.ui.chat.interaction.AntigravityStepStatus
import com.newoether.agora.ui.chat.interaction.buildAntigravityMissionState
import com.newoether.agora.ui.chat.message.isAntigravityFoldableAgentMessage
import com.newoether.agora.ui.chat.message.summarizeAntigravityTurn
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AntigravityModeTest {

    @Test
    fun `prompt builder injects Antigravity root and subagent guidance only when enabled`() = runTest {
        val orchDao = mockk<OrchestrationDao>(relaxed = true)
        val chatDao = mockk<ChatDao>(relaxed = true)
        val controlStore = AgentControlConfigStore()
        val builder = AgentRuntimeContextPromptBuilder(orchDao, chatDao, controlStore) { false }

        coEvery { orchDao.getAgent("standalone") } returns null
        coEvery { chatDao.getConversation("standalone") } returns null

        val offPrompt = builder.buildForConversation("standalone", orchestrationEnabled = true, antigravityMode = false)
        assertNotNull(offPrompt)
        assertFalse(offPrompt!!.contains("Antigravity UI Mode"))

        val onPrompt = builder.buildForConversation("standalone", orchestrationEnabled = true, antigravityMode = true)
        assertNotNull(onPrompt)
        assertTrue(onPrompt!!.contains("Antigravity Mode"))
        assertTrue(onPrompt.contains("todo_write"))

        val worker = OrchAgentEntity(
            conversationId = "worker-1",
            rootConversationId = "root-1",
            parentConversationId = "root-1",
            name = "Worker",
            role = "analyst",
            depth = 1,
            createdAt = 1L,
            updatedAt = 1L,
        )
        coEvery { orchDao.getAgent("worker-1") } returns worker
        coEvery { orchDao.getOrg("root-1") } returns OrchOrgEntity(rootConversationId = "root-1", createdAt = 1L, updatedAt = 1L)
        coEvery { orchDao.getAgent("root-1") } returns null
        coEvery { orchDao.listAgentGroupIds("worker-1") } returns emptyList()

        val workerPrompt = builder.buildForConversation("worker-1", orchestrationEnabled = true, antigravityMode = true)
        assertNotNull(workerPrompt)
        assertTrue(workerPrompt!!.contains("Antigravity Mode:"))
    }

    @Test
    fun `mission state merges todos and orchestration tasks with deduplication and progress`() {
        val goal = PlanGoal(objective = "Refactor auth pipeline", status = "active")
        val todos = listOf(
            ConversationTodoItem("Audit token refresh", "completed"),
            ConversationTodoItem("Implement retry lock", "in_progress"),
            ConversationTodoItem("Verify unit tests", "pending"),
        )
        val orchTasks = listOf(
            // Duplicate of todo title (case-insensitive) should not be doubled.
            OrchTaskEntity(
                id = "t1",
                rootConversationId = "root",
                title = "audit token refresh",
                status = "COMPLETED",
                createdByAgentId = "root",
                createdAt = 1L,
                updatedAt = 1L,
            ),
            OrchTaskEntity(
                id = "t2",
                rootConversationId = "root",
                title = "Run security scan",
                status = "IN_PROGRESS",
                assigneeAgentId = "agent-sec",
                createdByAgentId = "root",
                createdAt = 2L,
                updatedAt = 2L,
            ),
        )
        val agents = listOf(
            OrchAgentEntity(
                conversationId = "root",
                rootConversationId = "root",
                name = "Root",
                depth = 0,
                lifecycleState = "RUNNING",
                createdAt = 1L,
                updatedAt = 1L,
            ),
            OrchAgentEntity(
                conversationId = "agent-sec",
                rootConversationId = "root",
                parentConversationId = "root",
                name = "Security",
                depth = 1,
                lifecycleState = "RUNNING",
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )

        val state = buildAntigravityMissionState(goal, todos, orchTasks, agents, emptyList())
        assertEquals("Refactor auth pipeline", state.goalTitle)
        assertEquals(4, state.totalCount)
        assertEquals(1, state.completedCount)
        assertEquals(1, state.runningAgentCount)
        assertEquals("Implement retry lock", state.activeFocusTitle)
        assertFalse(state.allCompleted)
        assertEquals("Security", state.steps.last().assigneeName)
        assertEquals(AntigravityStepStatus.IN_PROGRESS, state.steps.last().status)
    }

    @Test
    fun `turn summary and agent message folding classify thinking, tools, and orchestration envelopes`() {
        val segments = listOf(
            MessageSegment(type = "thought", content = "Analyzing layout"),
            MessageSegment(type = "tool", toolName = "file_read", toolState = ToolExecutionStates.SUCCEEDED),
            MessageSegment(type = "tool", toolName = "shell_exec", toolState = ToolExecutionStates.RUNNING),
        )
        val summary = summarizeAntigravityTurn(segments, legacyThoughts = null)
        assertTrue(summary.hasActivity)
        assertTrue(summary.hasThoughts)
        assertEquals(2, summary.toolCount)
        assertEquals("shell_exec", summary.activeToolName)
        assertFalse(summary.isActivelyThinking)

        val orchMail = ChatMessage(
            id = "m1",
            text = "[ORCH_MAIL id=abc seq=1 from=w1 kind=RESULT priority=NORMAL]\nDone",
            participant = Participant.USER,
            source = MessageSource(MessageSource.Kind.ORCHESTRATION),
        )
        val normalUser = ChatMessage(
            id = "m2",
            text = "Please run the tests",
            participant = Participant.USER,
        )
        assertTrue(isAntigravityFoldableAgentMessage(orchMail))
        assertFalse(isAntigravityFoldableAgentMessage(normalUser))
    }
}
