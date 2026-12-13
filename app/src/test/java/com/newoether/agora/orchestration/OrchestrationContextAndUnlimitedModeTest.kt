package com.newoether.agora.orchestration

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.newoether.agora.automation.AutomationExecutionGate
import com.newoether.agora.automation.ConversationExecutionCoordinator
import com.newoether.agora.data.local.ChatDatabase
import com.newoether.agora.data.local.ChatEntity
import com.newoether.agora.data.local.MessageEntity
import com.newoether.agora.data.local.RunEntity
import com.newoether.agora.model.RunEndReason
import com.newoether.agora.model.RunStatus
import com.newoether.agora.model.MessageStatus
import com.newoether.agora.model.OrchAgentCapabilities
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.MessageSegment
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchSteerMode
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.newoether.agora.model.OrchBudgetPolicy
import com.newoether.agora.model.Participant
import com.newoether.agora.viewmodel.ConversationStateRegistry
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OrchestrationContextAndUnlimitedModeTest {
    private lateinit var context: Application
    private lateinit var db: ChatDatabase
    private lateinit var registry: ConversationStateRegistry
    private lateinit var scope: CoroutineScope
    private lateinit var coordinator: OrchestrationCoordinator
    private val unlimitedFlag = AtomicBoolean(false)
    private val fakeClock = AtomicLong(2_000_000L)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = androidx.room.Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        registry = ConversationStateRegistry(reclaimQueuedAttachments = {})
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        coordinator = OrchestrationCoordinator(
            orchDao = db.orchestrationDao(),
            taskDao = db.orchestrationTaskDao(),
            chatDao = db.chatDao(),
            conversations = null,
            settings = null,
            engine = null,
            registry = registry,
            coordinator = ConversationExecutionCoordinator(),
            gate = AutomationExecutionGate(),
            scope = scope,
            enqueueRuntimeMessage = { _, _, _ -> true },
            stopRuntimeAgent = {},
            isUnlimitedBudgetMode = { unlimitedFlag.get() },
            clock = { fakeClock.incrementAndGet() },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun identityPromptInjectionCoversOrchSubagentRootClassicSubagentAndStandalone() = runBlocking {
        val standaloneId = "standalone-chat"
        db.chatDao().upsertConversation(ChatEntity(id = standaloneId, title = "Normal", modelId = "gpt-5"))
        assertNull(coordinator.buildAgentIdentityPrompt(standaloneId))

        val rootId = "root-chat"
        db.chatDao().upsertConversation(ChatEntity(id = rootId, title = "Root", modelId = "gpt-5"))
        coordinator.ensureOrg(rootId)
        val group = coordinator.createGroup(rootId, rootId, name = "Security Team")
        val child = coordinator.spawnAgent(
            parentAgentId = rootId,
            name = "scanner",
            role = "recon",
            modelId = "gpt-5",
            task = "Scan target",
            groupId = group.id,
            parentContext = GenerationContext(conversationId = rootId),
            launchNow = false,
        )

        val childPrompt = coordinator.buildAgentIdentityPrompt(child.conversationId)
        assertNotNull(childPrompt)
        assertTrue(childPrompt!!.contains("[AGORA ORCHESTRATION SUBAGENT CONTEXT]"))
        assertTrue(childPrompt.contains("agent_id: ${child.conversationId}"))
        assertTrue(childPrompt.contains("name: scanner"))
        assertTrue(childPrompt.contains("role: recon"))
        assertTrue(childPrompt.contains("Security Team (${group.id})"))
        assertTrue(childPrompt.contains("NOT chatting directly with the end user"))

        val rootPrompt = coordinator.buildAgentIdentityPrompt(rootId)
        assertNotNull(rootPrompt)
        assertTrue(rootPrompt!!.contains("[AGORA ORCHESTRATION ROOT CONTEXT]"))
        assertTrue(rootPrompt.contains("full_history=true"))

        val classicId = "classic-sub"
        db.chatDao().upsertConversation(
            ChatEntity(
                id = classicId,
                title = "Helper",
                modelId = "gpt-5",
                origin = "subagent",
                parentConversationId = standaloneId,
            ),
        )
        val classicPrompt = coordinator.buildAgentIdentityPrompt(classicId)
        assertNotNull(classicPrompt)
        assertTrue(classicPrompt!!.contains("[AGORA SUBAGENT CONTEXT]"))
        assertTrue(classicPrompt.contains("parent_conversation_id: $standaloneId"))
    }

    @Test
    fun unlimitedBudgetModeBypassesSpawnCapsAndWatchdogBudgetStops() = runBlocking {
        val rootId = "root-budget"
        db.chatDao().upsertConversation(ChatEntity(id = rootId, title = "Root", modelId = "gpt-5"))
        coordinator.ensureOrg(rootId, policy = OrchBudgetPolicy(orgBudgetTokens = 100L))
        val worker = coordinator.spawnAgent(
            parentAgentId = rootId,
            name = "worker-1",
            role = "coder",
            modelId = "gpt-5",
            task = "Do work",
            budgetTokens = 50L,
            maxTurns = 1,
            parentContext = GenerationContext(conversationId = rootId),
            launchNow = false,
        )
        coordinator.orchDao.setAgentState(worker.conversationId, OrchAgentLifecycleState.RUNNING.name, null, fakeClock.incrementAndGet())
        coordinator.recordUsage(worker.conversationId, tokenDelta = 500L, turnDelta = 3)

        // Enable Unlimited Budget Mode via per-org override
        coordinator.setUnlimitedBudgetOverride(rootId, true)
        assertTrue(coordinator.isUnlimitedBudget(rootId))

        // Watchdog should NOT stop worker for budget exhaustion when unlimited mode is active
        val sweep = coordinator.watchdog.sweepOrg(rootId)
        assertTrue(sweep.budgetStoppedAgentIds.isEmpty())

        // Spawning another child must succeed even though org spentTokens (500) > org budgetTokens (100)
        val worker2 = coordinator.spawnAgent(
            parentAgentId = rootId,
            name = "worker-2",
            role = "tester",
            modelId = "gpt-5",
            task = "Test work",
            budgetTokens = 200L,
            maxTurns = 5,
            parentContext = GenerationContext(conversationId = rootId),
            launchNow = false,
        )
        assertEquals(0L, worker2.budgetTokens)
        assertEquals(0, worker2.maxTurns)
    }

    @Test
    fun fullHistoryInspectReturnsAllMessagesWithoutTruncationAndRedactsSecrets() = runBlocking {
        val rootId = "root-inspect"
        db.chatDao().upsertConversation(ChatEntity(id = rootId, title = "Root", modelId = "gpt-5"))
        coordinator.ensureOrg(rootId)
        val worker = coordinator.spawnAgent(
            parentAgentId = rootId,
            name = "analyst",
            role = "research",
            modelId = "gpt-5",
            task = "Analyze",
            parentContext = GenerationContext(conversationId = rootId),
            launchNow = false,
        )

        val payloadChunk = "A".repeat(4_000)
        for (i in 1..4) {
            db.chatDao().upsertRun(
                RunEntity(
                    id = "run-$i",
                    conversationId = worker.conversationId,
                    parentRunId = null,
                    status = RunStatus.COMPLETED,
                    activeSlot = null,
                    startedAt = 1_000L + i,
                    lastCheckpointAt = 1_000L + i,
                    endedAt = 1_000L + i,
                    endReason = RunEndReason.MODEL_COMPLETED,
                ),
            )
            db.chatDao().upsertMessage(
                MessageEntity(
                    id = "msg-$i",
                    conversationId = worker.conversationId,
                    text = "Turn $i secret=sk-1234567890abcdef123456 $payloadChunk",
                    participant = if (i % 2 == 1) Participant.USER else Participant.MODEL,
                    status = MessageStatus.SUCCESS,
                    runId = "run-$i",
                    timestamp = 1_000L + i,
                    runSequence = i.toLong(),
                ),
            )
        }

        val snap = coordinator.inspector.inspect(
            callerAgentId = rootId,
            targetAgentId = worker.conversationId,
            includeHistory = true,
            fullHistory = true,
        )
        assertEquals(4, snap.history.size)
        assertFalse(snap.truncated)
        assertTrue(snap.redactedCount >= 4)
        assertEquals("msg-1", snap.history.first().messageId)
        assertEquals("msg-4", snap.history.last().messageId)
        assertTrue(snap.history.first().text.contains("[REDACTED]"))
        assertFalse(snap.history.first().text.contains("sk-1234567890abcdef123456"))
    }

    @Test
    fun orchestrationWorkerDefaultsToFullAccessAndErrorDoesNotLeakToolJson() = runBlocking {
        val rootId = "root-perm"
        db.chatDao().upsertConversation(ChatEntity(id = rootId, title = "Root", modelId = "gpt-5"))
        coordinator.ensureOrg(rootId)
        val group = coordinator.createGroup(rootId, rootId, name = "Pentest")

        // Even when parentCtx has ASK_ON_WRITE, background orchestration worker defaults to FULL_ACCESS
        val worker = coordinator.spawnAgent(
            parentAgentId = rootId,
            name = "pentester",
            role = "tester",
            modelId = "gpt-5",
            task = "Run scan",
            groupId = group.id,
            parentContext = GenerationContext(conversationId = rootId, permissionProfile = AgentPermissionProfile.ASK_ON_WRITE),
            launchNow = false,
            controlOverride = AgentControlOverride(resultArtifactKey = "scan-out"),
        )
        val ctrl = coordinator.agentControlStore.get(worker.conversationId)
        assertEquals(AgentPermissionProfile.FULL_ACCESS, ctrl?.permissionProfile)
        assertEquals("scan-out", ctrl?.resultArtifactKey)

        // Non-blocking steer returns immediately
        val steerRes = coordinator.steerController.steer(rootId, worker.conversationId, "Focus on port 443", OrchSteerMode.SOFT_BOUNDARY)
        assertTrue(steerRes.accepted)

        // Group wait (any) completes immediately when worker is IDLE
        val waitRes = coordinator.waiter.wait(rootId, groupId = group.id, waitMode = "any", timeoutMs = 1_000L, callerAgentId = rootId)
        assertTrue(waitRes.completed)
        assertEquals("group", waitRes.targetType)

        // Dry-run delete on nonexistent group returns cleanly without throwing
        val dryRes = coordinator.deleteGroup(rootId, rootId, "nonexistent-group", dryRun = true)
        assertTrue(dryRes.dryRun)
        assertFalse(dryRes.deleted)

        // Tool JSON in a SUCCESS message must NOT leak into error_text; must appear in lastToolActivity
        db.chatDao().upsertRun(
            RunEntity(
                id = "run-tool",
                conversationId = worker.conversationId,
                parentRunId = null,
                status = RunStatus.COMPLETED,
                activeSlot = null,
                startedAt = 5_000L,
                lastCheckpointAt = 5_000L,
                endedAt = 5_000L,
                endReason = RunEndReason.MODEL_COMPLETED,
            ),
        )
        val toolJson = Json.encodeToString(
            listOf(MessageSegment(type = "tool", toolName = "shell_exec", toolState = "done", toolResult = "uid=0(root)")),
        )
        db.chatDao().upsertMessage(
            MessageEntity(
                id = "msg-tool",
                conversationId = worker.conversationId,
                text = "{\"acquired\":true}",
                participant = Participant.MODEL,
                status = MessageStatus.SUCCESS,
                runId = "run-tool",
                runSequence = 1L,
                timestamp = 5_001L,
                toolCallJson = toolJson,
            ),
        )
        coordinator.orchDao.setAgentState(worker.conversationId, OrchAgentLifecycleState.FAILED.name, null, 5_002L)
        val failedWorker = coordinator.orchDao.getAgent(worker.conversationId)!!
        val (errText, _) = coordinator.resolveAgentError(failedWorker)
        assertNull(errText)
        val lastTool = coordinator.resolveLastToolActivity(worker.conversationId)
        assertEquals("shell_exec", lastTool.toolName)
        assertEquals("done", lastTool.toolState)
        assertEquals("uid=0(root)", lastTool.toolResult)
    }
}
