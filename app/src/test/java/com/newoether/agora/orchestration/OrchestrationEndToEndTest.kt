package com.newoether.agora.orchestration

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.newoether.agora.acp.AcpSessionPrincipal
import com.newoether.agora.acp.AcpToolBridgeBinding
import com.newoether.agora.acp.AcpToolBridgeRegistry
import com.newoether.agora.acp.AgoraLocalMcpServer
import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.automation.AutomationExecutionGate
import com.newoether.agora.automation.ConversationExecutionCoordinator
import com.newoether.agora.data.local.ChatDatabase
import com.newoether.agora.data.local.ChatEntity
import com.newoether.agora.model.ChatMessage
import com.newoether.agora.model.MessageSegment
import com.newoether.agora.model.MessageStatus
import com.newoether.agora.model.OrchAgentCapabilities
import com.newoether.agora.model.OrchAgentLifecycleState
import com.newoether.agora.model.OrchBudgetPolicy
import com.newoether.agora.model.OrchEventType
import com.newoether.agora.model.OrchMessagePriority
import com.newoether.agora.model.OrchResourceLockMode
import com.newoether.agora.model.OrchSteerMode
import com.newoether.agora.model.OrchTaskStatus
import com.newoether.agora.model.Participant
import com.newoether.agora.tool.OrchestrationTaskToolProvider
import com.newoether.agora.tool.OrchestrationToolProvider
import com.newoether.agora.tool.SessionToolGroup
import com.newoether.agora.tool.ToolExecutionResult
import com.newoether.agora.tool.featureEnabled
import com.newoether.agora.viewmodel.ConversationStateRegistry
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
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
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OrchestrationEndToEndTest {
    private lateinit var context: Application
    private lateinit var db: ChatDatabase
    private lateinit var registry: ConversationStateRegistry
    private lateinit var scope: CoroutineScope
    private lateinit var coordinator: OrchestrationCoordinator
    private val fakeClock = AtomicLong(1_000_000L)
    private val wokenEvents = mutableListOf<Triple<String, String, Long>>()
    private val stoppedAgents = mutableListOf<String>()

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ChatDatabase.DB_NAME)
        db = ChatDatabase.build(context)
        registry = ConversationStateRegistry(reclaimQueuedAttachments = {})
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        wokenEvents.clear()
        stoppedAgents.clear()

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
            enqueueRuntimeMessage = { agentId, text, epoch ->
                wokenEvents += Triple(agentId, text, epoch)
                true
            },
            stopRuntimeAgent = { agentId ->
                stoppedAgents += agentId
            },
            clock = { fakeClock.get() },
        )

        db.chatDao().upsertConversation(ChatEntity(id = "root-1", title = "Root Org 1", modelId = "test:m1"))
        db.chatDao().upsertConversation(ChatEntity(id = "root-2", title = "Root Org 2", modelId = "test:m1"))
        coordinator.ensureOrg("root-1", "Root 1", OrchBudgetPolicy(maxDepth = 3, orgBudgetTokens = 20_000L))
        coordinator.ensureOrg("root-2", "Root 2", OrchBudgetPolicy(maxDepth = 2))
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        context.deleteDatabase(ChatDatabase.DB_NAME)
    }

    @Test
    fun hierarchicalDynamicGroupsAndPrivilegeEscalationDenied(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val lead = coordinator.spawnAgent(
            parentAgentId = "root-1",
            name = "Backend Lead",
            role = "lead",
            modelId = "test:m1",
            task = "Lead backend work",
            requestedCapabilities = OrchAgentCapabilities(
                canSpawn = true,
                canInspectPeers = true,
                canSteerDescendants = true,
                allowedToolGroups = setOf("web", "terminal"),
                writablePathPrefixes = listOf("/repo/backend"),
            ),
            budgetTokens = 10_000L,
            parentContext = rootCtx,
            launchNow = false,
        )
        val group = coordinator.createGroup("root-1", lead.conversationId, "backend-squad", leadAgentId = lead.conversationId)

        // Lead spawns a depth-2 builder within narrowed capabilities
        val builder = coordinator.spawnAgent(
            parentAgentId = lead.conversationId,
            name = "Auth Builder",
            role = "builder",
            modelId = "test:m1",
            task = "Implement auth",
            requestedCapabilities = OrchAgentCapabilities(
                canSpawn = false,
                allowedToolGroups = setOf("terminal"),
                writablePathPrefixes = listOf("/repo/backend/auth"),
            ),
            groupId = group.id,
            budgetTokens = 4_000L,
            parentContext = rootCtx.copy(conversationId = lead.conversationId, orchestrationDepth = 1, orchestrationCanSpawn = true),
            launchNow = false,
        )
        assertEquals(2, builder.depth)
        assertEquals("root-1", builder.rootConversationId)

        // 1. Privilege escalation: Lead tries to grant tool group outside its own set ("phone")
        val toolEsc = runCatching {
            coordinator.spawnAgent(
                parentAgentId = lead.conversationId,
                name = "Rogue",
                role = "worker",
                modelId = "test:m1",
                task = "Bad",
                requestedCapabilities = OrchAgentCapabilities(allowedToolGroups = setOf("phone")),
                parentContext = rootCtx,
                launchNow = false,
            )
        }
        assertTrue(toolEsc.isFailure)

        // 2. Path escalation: Lead tries to grant /repo/frontend
        val pathEsc = runCatching {
            coordinator.spawnAgent(
                parentAgentId = lead.conversationId,
                name = "RoguePath",
                role = "worker",
                modelId = "test:m1",
                task = "Bad",
                requestedCapabilities = OrchAgentCapabilities(writablePathPrefixes = listOf("/repo/frontend")),
                parentContext = rootCtx,
                launchNow = false,
            )
        }
        assertTrue(pathEsc.isFailure)

        // 3. Budget escalation: Lead tries to grant 15_000 > its 10_000 budget
        val budgetEsc = runCatching {
            coordinator.spawnAgent(
                parentAgentId = lead.conversationId,
                name = "RogueBudget",
                role = "worker",
                modelId = "test:m1",
                task = "Bad",
                budgetTokens = 15_000L,
                parentContext = rootCtx,
                launchNow = false,
            )
        }
        assertTrue(budgetEsc.isFailure)

        // 4. Non-spawning builder cannot spawn children
        val childSpawn = runCatching {
            coordinator.spawnAgent(
                parentAgentId = builder.conversationId,
                name = "IllegalGrandchild",
                role = "worker",
                modelId = "test:m1",
                task = "Bad",
                parentContext = rootCtx,
                launchNow = false,
            )
        }
        assertTrue(childSpawn.isFailure)
    }

    @Test
    fun peerToPeerIdempotentOrderedMailboxAndRootIdleAutonomy(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val a = coordinator.spawnAgent("root-1", "PeerA", "builder", "test:m1", "work", parentContext = rootCtx, launchNow = false)
        val b = coordinator.spawnAgent("root-1", "PeerB", "reviewer", "test:m1", "review", parentContext = rootCtx, launchNow = false)
        val squad = coordinator.createGroup("root-1", "root-1", "review-squad", initialMemberIds = listOf(a.conversationId, b.conversationId))

        // Root is completely IDLE; PeerA messages PeerB directly with idempotencyKey
        assertEquals(OrchAgentLifecycleState.IDLE.name, db.orchestrationDao().getAgent("root-1")?.lifecycleState)
        val first = coordinator.messageBus.sendDirect(
            rootConversationId = "root-1",
            fromAgentId = a.conversationId,
            toAgentId = b.conversationId,
            body = "Please review auth diff",
            idempotencyKey = "msg-key-1",
        )
        assertFalse(first.deduplicated)
        assertEquals(listOf(b.conversationId), first.deliveredRecipients)

        // Duplicate send with same idempotencyKey is deduplicated
        val dup = coordinator.messageBus.sendDirect(
            rootConversationId = "root-1",
            fromAgentId = a.conversationId,
            toAgentId = b.conversationId,
            body = "Please review auth diff",
            idempotencyKey = "msg-key-1",
        )
        assertTrue(dup.deduplicated)
        assertEquals(first.messageIds, dup.messageIds)

        // Group fan-out reaches PeerB (excludes sender PeerA) with monotonic seq = 2
        val groupSend = coordinator.messageBus.sendToGroup(
            rootConversationId = "root-1",
            fromAgentId = a.conversationId,
            groupId = squad.id,
            body = "Status sync",
            priority = OrchMessagePriority.HIGH,
        )
        assertEquals(1, groupSend.messageIds.size)
        val inbox = coordinator.messageBus.readInbox(b.conversationId)
        assertEquals(2, inbox.size)
        assertEquals(1L, inbox[0].recipientSeq)
        assertEquals(2L, inbox[1].recipientSeq)
        assertTrue(coordinator.messageBus.ack(inbox[0].id, b.conversationId))
        assertEquals(1, coordinator.messageBus.readInbox(b.conversationId).size)
    }

    @Test
    fun sharedTaskDagLeasesExpiryReclamationAndSleepWakeup(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val w1 = coordinator.spawnAgent("root-1", "Worker1", "builder", "test:m1", "build", parentContext = rootCtx, launchNow = false)
        val w2 = coordinator.spawnAgent("root-1", "Worker2", "builder", "test:m1", "backup", parentContext = rootCtx, launchNow = false)
        val reviewer = coordinator.spawnAgent("root-1", "Reviewer", "reviewer", "test:m1", "wait", parentContext = rootCtx, launchNow = false)

        val taskA = coordinator.taskGraph.createTask("root-1", "root-1", "Build auth module", maxAttempts = 2)
        val taskB = coordinator.taskGraph.createTask("root-1", "root-1", "Review auth module", dependsOnIds = listOf(taskA.id))
        assertEquals(OrchTaskStatus.PENDING.name, taskA.status)
        assertEquals(OrchTaskStatus.BLOCKED.name, taskB.status)

        // Reviewer subscribes to TASK_UNBLOCKED for taskB and enters context-preserving SLEEPING
        coordinator.eventBus.subscribe(
            rootConversationId = "root-1",
            subscriberAgentId = reviewer.conversationId,
            eventTypes = setOf(OrchEventType.TASK_UNBLOCKED),
            filterTaskId = taskB.id,
            wakePrompt = "Task B is ready for review!",
            oneShot = true,
            enterSleep = true,
        )
        assertEquals(OrchAgentLifecycleState.SLEEPING.name, db.orchestrationDao().getAgent(reviewer.conversationId)?.lifecycleState)

        // Worker1 claims Task A with 10s lease, then stalls/dies -> clock advances 20s -> Watchdog reclaims Task A
        coordinator.taskGraph.claimTask("root-1", taskA.id, w1.conversationId, leaseMs = 10_000L)
        fakeClock.addAndGet(20_000L)
        val sweep = coordinator.watchdog.sweepOrg("root-1")
        assertEquals(listOf(taskA.id), sweep.reclaimedTaskIds)
        assertEquals(OrchTaskStatus.PENDING.name, db.orchestrationTaskDao().getTask(taskA.id)?.status)

        // Worker2 reclaims Task A, writes blackboard artifact, and completes Task A
        coordinator.taskGraph.claimTask("root-1", taskA.id, w2.conversationId)
        val art = coordinator.taskGraph.putArtifact("root-1", w2.conversationId, "diff/auth-v1", "diff --git a/auth.kt", "Auth diff")
        assertEquals(1L, art.version)
        val unblocked = coordinator.taskGraph.completeTask("root-1", taskA.id, w2.conversationId, "Implemented auth", art.artifactKey)
        assertEquals(listOf(taskB.id), unblocked)
        assertEquals(OrchTaskStatus.PENDING.name, db.orchestrationTaskDao().getTask(taskB.id)?.status)

        // Sleeping Reviewer was deterministically woken by TASK_UNBLOCKED!
        assertTrue(wokenEvents.any { it.first == reviewer.conversationId && it.second.contains("Task B is ready for review!") })
        assertEquals(OrchAgentLifecycleState.IDLE.name, db.orchestrationDao().getAgent(reviewer.conversationId)?.lifecycleState)
        assertEquals(1, db.orchestrationDao().getAgent(reviewer.conversationId)?.turnsUsed)
    }

    @Test
    fun liveIntrospectionRedactsSecretsAndBlocksCrossOrgAccess(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val worker = coordinator.spawnAgent("root-1", "Scout", "researcher", "test:m1", "scan", parentContext = rootCtx, launchNow = false)

        // Populate live streaming state with provider reasoning (thought) + live tool call containing secrets
        val state = registry.getOrCreate(worker.conversationId)
        state.streamUpdate(0L, ChatMessage(
            id = "live-1",
            text = "Checking endpoint with token Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9",
            participant = Participant.MODEL,
            status = MessageStatus.TOOL_CALLING,
            thoughts = "Reasoning: testing api_key=sk-proj-secret1234567890abcdef",
            segments = listOf(
                MessageSegment(type = "thought", content = "Using key sk-proj-secret1234567890abcdef"),
                MessageSegment(
                    type = "tool",
                    toolName = "shell_exec",
                    toolArgs = """{"cmd":"curl -H 'Authorization: Bearer supersecretTOKEN123456'"}""",
                    toolState = "running",
                    toolProgress = "HTTP 200 OK",
                ),
            ),
        ))

        val defaultSnap = coordinator.inspector.inspect(callerAgentId = "root-1", targetAgentId = worker.conversationId)
        assertNull(defaultSnap.liveThoughts)
        val snap = coordinator.inspector.inspect(callerAgentId = "root-1", targetAgentId = worker.conversationId, includeThoughts = true)
        assertNotNull(snap.liveThoughts)
        assertTrue(snap.liveThoughts!!.contains("[REDACTED]"))
        assertFalse(snap.liveThoughts!!.contains("sk-proj-secret"))
        assertTrue(snap.liveSegments.any { it.type == "tool" && it.toolName == "shell_exec" })
        assertTrue(snap.redactedCount >= 3)

        // Cross-org inspection from root-2 must fail closed
        val crossOrg = runCatching {
            coordinator.inspector.inspect(callerAgentId = "root-2", targetAgentId = worker.conversationId)
        }
        assertTrue(crossOrg.isFailure)
    }

    @Test
    fun resourceLocksSteeringDeadlockEStopAndCrashRecovery(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val w1 = coordinator.spawnAgent("root-1", "W1", "builder", "test:m1", "t1", parentContext = rootCtx, launchNow = false)
        val w2 = coordinator.spawnAgent("root-1", "W2", "builder", "test:m1", "t2", parentContext = rootCtx, launchNow = false)

        // Resource lock conflict prevention
        val lock1 = coordinator.resourceLocks.acquire("root-1", w1, "/repo/src/Auth.kt", OrchResourceLockMode.WRITE)
        assertTrue(lock1.acquired)
        val lockConflict = coordinator.resourceLocks.acquire("root-1", w2, "/repo/src", OrchResourceLockMode.WRITE)
        assertFalse(lockConflict.acquired)
        assertEquals(w1.conversationId, lockConflict.conflictOwnerId)

        // Wait-for deadlock cycle prevention
        coordinator.waitGraph.registerWait(w1.conversationId, setOf(w2.conversationId))
        val cycleAttempt = runCatching { coordinator.waitGraph.registerWait(w2.conversationId, setOf(w1.conversationId)) }
        assertTrue(cycleAttempt.isFailure)
        coordinator.waitGraph.clearWait(w1.conversationId)

        // Steering: root can steer descendant, sibling cannot
        val steerOk = coordinator.steerController.steer("root-1", w1.conversationId, "Switch to OAuth2", OrchSteerMode.SOFT_BOUNDARY)
        assertTrue(steerOk.accepted)
        val siblingSteer = runCatching {
            coordinator.steerController.steer(w2.conversationId, w1.conversationId, "Hijack", OrchSteerMode.HARD_PREEMPT)
        }
        assertTrue(siblingSteer.isFailure)

        // E-Stop latching prevents involuntary restarts from stale triggers
        val estopEpoch = coordinator.triggerEstop("root-1", "Emergency halt")
        assertEquals(1L, estopEpoch)
        assertTrue(db.orchestrationDao().getOrg("root-1")!!.estopped)
        assertEquals(0, coordinator.resourceLocks.listActive("root-1").size)
        val wokeCountBefore = wokenEvents.size
        coordinator.eventBus.publish("root-1", OrchEventType.TASK_UNBLOCKED, actorAgentId = "root-1")
        assertEquals(wokeCountBefore, wokenEvents.size)

        // Crash recovery reconciles orphaned RUNNING agents in non-estopped orgs only
        val wOrg2 = coordinator.spawnAgent("root-2", "Orphan", "builder", "test:m1", "t", parentContext = rootCtx.copy(conversationId = "root-2", orchestrationRootId = "root-2"), launchNow = false)
        db.orchestrationDao().setAgentState(wOrg2.conversationId, OrchAgentLifecycleState.RUNNING.name, null, fakeClock.get())
        val recovered = coordinator.watchdog.recoverAfterRestart()
        assertEquals(1, recovered)
        assertEquals(OrchAgentLifecycleState.IDLE.name, db.orchestrationDao().getAgent(wOrg2.conversationId)?.lifecycleState)
        assertEquals(OrchAgentLifecycleState.ESTOPPED.name, db.orchestrationDao().getAgent(w1.conversationId)?.lifecycleState)

        // Tool providers execute cleanly end-to-end
        val tp = OrchestrationToolProvider(coordinator)
        val taskTp = OrchestrationTaskToolProvider(coordinator)
        val resumeRes = tp.executeOneShotResult("orch_resume", "{}", rootCtx)
        assertFalse(resumeRes.isError)
        val listRes = taskTp.executeOneShotResult("orch_task_list", "{}", rootCtx)
        assertFalse(listRes.isError)
    }

    @Test
    fun acpLocalMcpEnforcesPerSessionBearerTokenIsolation(): Unit = runBlocking {
        val server = AgoraLocalMcpServer()
        try {
            server.ensureStarted()
            val b1 = AcpToolBridgeBinding(
                conversationId = "org1-worker",
                isAutomation = true,
                definitions = { listOf(ToolDefinition(function = ToolFunction("ping_org1", "p", ToolParameters(properties = emptyMap())))) },
                execute = { _, _ -> ToolExecutionResult("org1-ok") },
                principal = AcpSessionPrincipal("org1-worker", "root-1"),
            )
            val b2 = AcpToolBridgeBinding(
                conversationId = "org2-worker",
                isAutomation = true,
                definitions = { listOf(ToolDefinition(function = ToolFunction("ping_org2", "p", ToolParameters(properties = emptyMap())))) },
                execute = { _, _ -> ToolExecutionResult("org2-ok") },
                principal = AcpSessionPrincipal("org2-worker", "root-2"),
            )
            AcpToolBridgeRegistry.register("org1-worker", b1)
            AcpToolBridgeRegistry.register("org2-worker", b2)
            try {
                val http = OkHttpClient()
                val body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
                    .toRequestBody("application/json".toMediaType())

                // 1. org1 token accessing org1 endpoint -> 200 OK with only ping_org1
                val okResp = http.newCall(
                    Request.Builder()
                        .url(server.endpointUrl("org1-worker"))
                        .header("Authorization", "Bearer ${b1.sessionBearerToken}")
                        .post(body)
                        .build(),
                ).execute()
                assertEquals(200, okResp.code)
                val okBody = okResp.body?.string().orEmpty()
                assertTrue(okBody.contains("ping_org1"))
                assertFalse(okBody.contains("ping_org2"))

                // 2. org2 token trying to spoof org1 endpoint -> 401 Unauthorized
                val spoofResp = http.newCall(
                    Request.Builder()
                        .url(server.endpointUrl("org1-worker"))
                        .header("Authorization", "Bearer ${b2.sessionBearerToken}")
                        .post(body)
                        .build(),
                ).execute()
                assertEquals(401, spoofResp.code)

                // 3. Process legacy token cannot bypass principal-isolated session -> 401 Unauthorized
                val legacyResp = http.newCall(
                    Request.Builder()
                        .url(server.endpointUrl("org1-worker"))
                        .header("Authorization", "Bearer ${server.bearerToken}")
                        .post(body)
                        .build(),
                ).execute()
                assertEquals(401, legacyResp.code)
            } finally {
                AcpToolBridgeRegistry.unregister("org1-worker", b1)
                AcpToolBridgeRegistry.unregister("org2-worker", b2)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun childAgentWithoutCanSpawnSeesNativeOrchToolsAndCompletesAutonomousWorkflow(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val producer = coordinator.spawnAgent(
            parentAgentId = "root-1",
            name = "Producer",
            role = "builder",
            modelId = "test:m1",
            task = "produce",
            requestedCapabilities = OrchAgentCapabilities(canSpawn = false, canInspectPeers = false, canSteerDescendants = false),
            parentContext = rootCtx,
            launchNow = false,
        )
        val validator = coordinator.spawnAgent(
            parentAgentId = "root-1",
            name = "Validator",
            role = "reviewer",
            modelId = "test:m1",
            task = "validate",
            requestedCapabilities = OrchAgentCapabilities(canSpawn = false, canInspectPeers = false, canSteerDescendants = false),
            parentContext = rootCtx,
            launchNow = false,
        )

        // Build exact context used across spawn, mailbox wake, and event wake with external MCP disabled.
        val prodCtx = coordinator.buildAgentGenerationContext(
            producer.conversationId,
            GenerationContext(conversationId = producer.conversationId, mcpToolsEnabled = false),
        )!!
        assertFalse(SessionToolGroup.SUBAGENT.featureEnabled(prodCtx))
        assertTrue(SessionToolGroup.ORCHESTRATION.featureEnabled(prodCtx))

        val orchProvider = OrchestrationToolProvider(coordinator)
        val taskProvider = OrchestrationTaskToolProvider(coordinator)
        val orchToolNames = orchProvider.definitions(prodCtx).map { it.function.name }.toSet()
        val taskToolNames = taskProvider.definitions(prodCtx).map { it.function.name }.toSet()

        assertFalse("orch_agent_spawn" in orchToolNames)
        assertTrue("orch_read_inbox" in orchToolNames)
        assertTrue("orch_ack_message" in orchToolNames)
        assertTrue("orch_send_message" in orchToolNames)
        assertTrue("orch_task_claim" in taskToolNames)
        assertTrue("orch_task_complete" in taskToolNames)
        assertTrue("orch_artifact_put" in taskToolNames)

        // Root creates 2 dependent tasks, then steps back completely.
        val taskA = coordinator.taskGraph.createTask("root-1", "root-1", "Produce Spec", "draft")
        val taskB = coordinator.taskGraph.createTask("root-1", "root-1", "Validate Spec", "verify", dependsOnIds = listOf(taskA.id))

        // Producer executes natively via tool provider (zero root involvement).
        val claimRes = taskProvider.executeOneShotResult("orch_task_claim", """{"task_id":"${taskA.id}","lease_ms":5000}""", prodCtx)
        assertFalse(claimRes.isError)
        val leaseGenA = JSONObject(claimRes.text).getLong("lease_generation")
        val artRes = taskProvider.executeOneShotResult("orch_artifact_put", """{"artifact_key":"spec/v1","content":"spec body"}""", prodCtx)
        assertFalse(artRes.isError)
        // Omitting lease_generation must be rejected (Fix #3).
        val missingGenComp = taskProvider.executeOneShotResult("orch_task_complete", """{"task_id":"${taskA.id}","result_summary":"done"}""", prodCtx)
        assertTrue(missingGenComp.isError)
        val compRes = taskProvider.executeOneShotResult("orch_task_complete", """{"task_id":"${taskA.id}","lease_generation":$leaseGenA,"result_summary":"done","result_artifact_key":"spec/v1"}""", prodCtx)
        assertFalse(compRes.isError)

        // Validator natively claims unblocked Task B and completes it.
        val valCtx = coordinator.buildAgentGenerationContext(
            validator.conversationId,
            GenerationContext(conversationId = validator.conversationId, mcpToolsEnabled = false),
        )!!
        val claimB = taskProvider.executeOneShotResult("orch_task_claim", """{"task_id":"${taskB.id}","lease_ms":5000}""", valCtx)
        assertFalse(claimB.isError)
        val leaseGenB = JSONObject(claimB.text).getLong("lease_generation")
        val compB = taskProvider.executeOneShotResult("orch_task_complete", """{"task_id":"${taskB.id}","lease_generation":$leaseGenB,"result_summary":"verified"}""", valCtx)
        assertFalse(compB.isError)
        assertEquals(OrchTaskStatus.COMPLETED.name, db.orchestrationTaskDao().getTask(taskB.id)?.status)
    }

    @Test
    fun expiredLeaseRejectsCompleteFailRenewAndAllowsImmediateAtomicReclaim(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val workerA = coordinator.spawnAgent("root-1", "WorkerA", "builder", "test:m1", "a", parentContext = rootCtx, launchNow = false)
        val workerB = coordinator.spawnAgent("root-1", "WorkerB", "builder", "test:m1", "b", parentContext = rootCtx, launchNow = false)

        val task1 = coordinator.taskGraph.createTask("root-1", "root-1", "Short Lease Task", "work", maxAttempts = 3)
        val task2 = coordinator.taskGraph.createTask("root-1", "root-1", "Downstream Task", "after", dependsOnIds = listOf(task1.id))

        val claimed1 = coordinator.taskGraph.claimTask("root-1", task1.id, workerA.conversationId, leaseMs = 1200L)
        val gen1 = claimed1.version

        // Advance fake clock past TTL WITHOUT calling watchdog.
        fakeClock.addAndGet(1500L)

        // 1. Expired lease MUST reject complete, renew, and fail immediately.
        var completeRejected = false
        try {
            coordinator.taskGraph.completeTask("root-1", task1.id, workerA.conversationId, "late", expectedLeaseGeneration = gen1)
        } catch (_: IllegalStateException) {
            completeRejected = true
        }
        assertTrue(completeRejected)
        assertFalse(coordinator.taskGraph.renewLease("root-1", task1.id, workerA.conversationId, leaseMs = 5000L, expectedLeaseGeneration = gen1))
        assertNull(coordinator.taskGraph.releaseOrFailTask("root-1", task1.id, workerA.conversationId, "late fail", expectedLeaseGeneration = gen1))

        // 2. Worker B can IMMEDIATELY atomically reclaim the expired CLAIMED task without watchdog.
        val claimed2 = coordinator.taskGraph.claimTask("root-1", task1.id, workerB.conversationId, leaseMs = 5000L)
        assertEquals(workerB.conversationId, claimed2.leaseOwnerId)
        assertTrue(claimed2.version > gen1)

        // 3. Stale lease generation from Worker B's earlier turn is rejected if mismatched.
        var genMismatchRejected = false
        try {
            coordinator.taskGraph.completeTask("root-1", task1.id, workerB.conversationId, "wrong gen", expectedLeaseGeneration = gen1)
        } catch (_: IllegalStateException) {
            genMismatchRejected = true
        }
        assertTrue(genMismatchRejected)

        // 4. Exhaust remaining attempts -> terminal FAILED cascades downstream BLOCKED task2 to CANCELLED.
        val failed2 = coordinator.taskGraph.releaseOrFailTask("root-1", task1.id, workerB.conversationId, "boom2", expectedLeaseGeneration = claimed2.version)
        assertEquals(OrchTaskStatus.PENDING.name, failed2?.status)
        val claimed3 = coordinator.taskGraph.claimTask("root-1", task1.id, workerB.conversationId, leaseMs = 5000L)
        val failed3 = coordinator.taskGraph.releaseOrFailTask("root-1", task1.id, workerB.conversationId, "boom3", expectedLeaseGeneration = claimed3.version)
        assertEquals(OrchTaskStatus.FAILED.name, failed3?.status)
        assertEquals(OrchTaskStatus.CANCELLED.name, db.orchestrationTaskDao().getTask(task2.id)?.status)

        // 5. Blackboard artifact optimistic CAS rejects stale expectedVersion.
        val art1 = coordinator.taskGraph.putArtifact("root-1", workerA.conversationId, "board/key", "v1")
        assertEquals(1L, art1.version)
        val art2 = coordinator.taskGraph.putArtifact("root-1", workerB.conversationId, "board/key", "v2", expectedVersion = 1L)
        assertEquals(2L, art2.version)
        var casRejected = false
        try {
            coordinator.taskGraph.putArtifact("root-1", workerA.conversationId, "board/key", "stale", expectedVersion = 1L)
        } catch (_: IllegalStateException) {
            casRejected = true
        }
        assertTrue(casRejected)
    }

    @Test
    fun crossAgentResourceLockEnforcesWriteExclusionAndSharedRead(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val agentA = coordinator.spawnAgent("root-1", "AgentA", "builder", "test:m1", "a", parentContext = rootCtx, launchNow = false)
        val agentB = coordinator.spawnAgent("root-1", "AgentB", "builder", "test:m1", "b", parentContext = rootCtx, launchNow = false)

        // Agent A acquires WRITE on /workspace/src
        val lockA = coordinator.resourceLocks.acquire("root-1", agentA, "/workspace/src", OrchResourceLockMode.WRITE)
        assertTrue(lockA.acquired)
        assertNotNull(lockA.lockId)

        // Agent B is blocked on both READ and WRITE on child path /workspace/src/Main.kt
        val readConflict = coordinator.resourceLocks.acquire("root-1", agentB, "/workspace/src/Main.kt", OrchResourceLockMode.READ)
        assertFalse(readConflict.acquired)
        assertEquals(agentA.conversationId, readConflict.conflictOwnerId)
        val writeConflict = coordinator.resourceLocks.acquire("root-1", agentB, "/workspace/src/Main.kt", OrchResourceLockMode.WRITE)
        assertFalse(writeConflict.acquired)

        // Release Agent A's lock -> both Agent A and Agent B can hold shared READ concurrently.
        assertTrue(coordinator.resourceLocks.release(lockA.lockId!!, agentA.conversationId))
        val readA = coordinator.resourceLocks.acquire("root-1", agentA, "/workspace/src/Main.kt", OrchResourceLockMode.READ)
        val readB = coordinator.resourceLocks.acquire("root-1", agentB, "/workspace/src/Main.kt", OrchResourceLockMode.READ)
        assertTrue(readA.acquired)
        assertTrue(readB.acquired)
    }

    @Test
    fun lastAttemptExpiryReclaimsOnListAndRejectsFailedParentChild(): Unit = runBlocking {
        val rootCtx = GenerationContext(conversationId = "root-1", subagentToolsEnabled = true, orchestrationRootId = "root-1")
        val worker = coordinator.spawnAgent("root-1", "Worker", "builder", "test:m1", "w", parentContext = rootCtx, launchNow = false)

        val singleAttempt = coordinator.taskGraph.createTask("root-1", "root-1", "One Shot", "work", maxAttempts = 1)
        val childBefore = coordinator.taskGraph.createTask("root-1", "root-1", "Child Before", "dep", dependsOnIds = listOf(singleAttempt.id))
        coordinator.taskGraph.claimTask("root-1", singleAttempt.id, worker.conversationId, leaseMs = 1000L)

        // Expire TTL without running watchdog.
        fakeClock.addAndGet(1500L)

        // Fix #2: listTasks deterministically reclaims expired leases -> terminal FAILED + cascades child to CANCELLED.
        val listed = coordinator.taskGraph.listTasks("root-1")
        assertEquals(OrchTaskStatus.FAILED.name, listed.first { it.id == singleAttempt.id }.status)
        assertEquals(OrchTaskStatus.CANCELLED.name, listed.first { it.id == childBefore.id }.status)

        // Fix #4: Creating a new child depending on an already-FAILED parent throws instead of creating stuck BLOCKED row.
        var rejectedPostMortem = false
        try {
            coordinator.taskGraph.createTask("root-1", "root-1", "Late Child", "dep", dependsOnIds = listOf(singleAttempt.id))
        } catch (_: IllegalArgumentException) {
            rejectedPostMortem = true
        }
        assertTrue(rejectedPostMortem)

        // Fix #3 + #5: orch_task_fail requires lease_generation; orch_lock_acquire documents cooperative semantics.
        val taskProvider = OrchestrationTaskToolProvider(coordinator)
        val failNoGen = taskProvider.executeOneShotResult("orch_task_fail", """{"task_id":"${singleAttempt.id}","error":"err"}""", rootCtx)
        assertTrue(failNoGen.isError)
        val lockDef = taskProvider.definitions(rootCtx).first { it.function.name == "orch_lock_acquire" }
        assertTrue(lockDef.function.description.contains("cooperative", ignoreCase = true))
    }
}
