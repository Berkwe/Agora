package com.newoether.agora.orchestration

import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchestrationDao
import com.newoether.agora.data.local.OrchestrationTaskDao
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.ui.chat.message.parseOrchestrationEnvelope
import com.newoether.agora.viewmodel.ConversationStateRegistry
import com.newoether.agora.viewmodel.QueuedSend
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingDeliveryAndMcpPillTest {

    @Test
    fun `orch_wait wakes immediately when caller has queued incoming send`() = runTest {
        val orchDao = mockk<OrchestrationDao>(relaxed = true)
        val taskDao = mockk<OrchestrationTaskDao>(relaxed = true)
        val registry = ConversationStateRegistry(reclaimQueuedAttachments = {})
        val rootId = "root-1"
        val workerId = "worker-1"

        coEvery { orchDao.getAgent(workerId) } returns OrchAgentEntity(
            conversationId = workerId,
            rootConversationId = rootId,
            parentConversationId = rootId,
            depth = 1,
            name = "scanner",
            lifecycleState = OrchAgentLifecycleState.RUNNING.name,
            createdAt = 1L,
            updatedAt = 1L,
        )
        coEvery { orchDao.countUndeliveredMessages(rootId) } returns 0

        // Simulate an incoming MCP event or subagent message enqueued on the busy root agent.
        val rootState = registry.getOrCreate(rootId)
        rootState.enqueueSend(
            QueuedSend(
                id = "q-1",
                text = "[MCP Resource Event]\nServer: pentest\nResource URI: mcp://findings/1",
                modelId = "gpt-5",
                attachments = emptyList(),
                runId = "run-1",
            ),
        )

        val waiter = OrchestrationWaiter(orchDao, taskDao, registry)
        val res = waiter.wait(
            rootConversationId = rootId,
            agentId = workerId,
            timeoutMs = 15_000L,
            callerAgentId = rootId,
        )

        assertTrue(res.completed)
        assertFalse(res.timedOut)
        assertEquals("INTERRUPTED", res.status)
        assertEquals(OrchestrationWaiter.REASON_INCOMING, res.waitReason)
    }

    @Test
    fun `orch_wait wakes immediately when caller has undelivered orchestration mail`() = runTest {
        val orchDao = mockk<OrchestrationDao>(relaxed = true)
        val taskDao = mockk<OrchestrationTaskDao>(relaxed = true)
        val registry = ConversationStateRegistry(reclaimQueuedAttachments = {})
        val rootId = "root-2"
        val workerId = "worker-2"

        coEvery { orchDao.getAgent(workerId) } returns OrchAgentEntity(
            conversationId = workerId,
            rootConversationId = rootId,
            parentConversationId = rootId,
            depth = 1,
            name = "scanner",
            lifecycleState = OrchAgentLifecycleState.RUNNING.name,
            createdAt = 1L,
            updatedAt = 1L,
        )
        coEvery { orchDao.countUndeliveredMessages(rootId) } returns 1

        val waiter = OrchestrationWaiter(orchDao, taskDao, registry)
        val res = waiter.wait(
            rootConversationId = rootId,
            agentId = workerId,
            timeoutMs = 15_000L,
            callerAgentId = rootId,
        )

        assertTrue(res.completed)
        assertFalse(res.timedOut)
        assertEquals("INTERRUPTED", res.status)
        assertEquals(OrchestrationWaiter.REASON_INCOMING, res.waitReason)
    }

    @Test
    fun `parseOrchestrationEnvelope compacts MCP resource notifications`() {
        val raw = """
            [MCP Resource Event]
            Server: BurpSuite
            Resource URI: burp://alerts/sqli-42
            Event: Resource state changed.

            Current state:
            SQLi confirmed on /api/v1/login
            Extra trace line 2

            Previous state:
            Idle
        """.trimIndent()

        val parsed = parseOrchestrationEnvelope(raw)
        assertNotNull(parsed)
        assertEquals("MCP", parsed!!.badge)
        assertTrue(parsed.compactInline)
        assertEquals("burp://alerts/sqli-42 · SQLi confirmed on /api/v1/login", parsed.summary)
        assertTrue(parsed.body.contains("Server: BurpSuite"))
        assertTrue(parsed.body.contains("Previous state:"))
    }
}
