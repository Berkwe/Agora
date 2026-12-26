package com.newoether.agora.tool

import com.newoether.agora.automation.applyOrchestrationRuntimeOverlay
import com.newoether.agora.automation.applyTaskContextOverrides
import com.newoether.agora.data.DEFAULT_SUBAGENT_MCP_ENABLED
import com.newoether.agora.data.ShellDeviceConfig
import com.newoether.agora.data.buildMainAgentMcpPolicy
import com.newoether.agora.data.buildSubagentMcpPolicy
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.McpPolicyAction
import com.newoether.agora.model.MessageSource
import com.newoether.agora.orchestration.AgentControlOverride
import com.newoether.agora.ui.chat.message.parseOrchestrationEnvelope
import com.newoether.agora.viewmodel.AutomaticCompactConfig
import com.newoether.agora.viewmodel.CompactRequest
import com.newoether.agora.viewmodel.GenerationAdmissionSnapshot
import com.newoether.agora.viewmodel.GenerationConfig
import com.newoether.agora.viewmodel.GenerationContext
import com.newoether.agora.viewmodel.automaticMessageApiText
import kotlinx.coroutines.runBlocking
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPolicyAndThinkingTest {

    @Test
    fun readOnlyProfileDisablesGeneralShellAndMutatingFileToolsAtDiscoveryAndExecution() = runBlocking {
        val provider = ShellToolProvider(sandboxFactory = null)
        val readOnlyCtx = GenerationContext(
            shellEnabled = true,
            sandboxEnabled = true,
            permissionProfile = AgentPermissionProfile.READ_ONLY,
        )

        val defs = provider.definitions(readOnlyCtx).map { it.function.name }.toSet()
        assertFalse("shell_exec must be disabled in READ_ONLY", "shell_exec" in defs)
        assertFalse("file_write must be disabled in READ_ONLY", "file_write" in defs)
        assertFalse("file_edit must be disabled in READ_ONLY", "file_edit" in defs)
        assertFalse("file_multi_edit must be disabled in READ_ONLY", "file_multi_edit" in defs)
        assertFalse("file_transfer must be disabled in READ_ONLY", "file_transfer" in defs)
        assertTrue("file_read remains available in READ_ONLY", "file_read" in defs)

        // Direct unauthorized execution attempt must also be rejected in the execution layer.
        val shellResult = provider.execute("shell_exec", """{"command":"rm -rf /tmp/x","timeout_ms":5000}""", readOnlyCtx)
        assertTrue(shellResult.contains("permission_denied"))
        val writeResult = provider.execute("file_write", """{"path":"/tmp/a","content":"hi"}""", readOnlyCtx)
        assertTrue(writeResult.contains("permission_denied"))
    }

    @Test
    fun childPermissionProfileCannotExceedParent() {
        assertEquals(
            AgentPermissionProfile.READ_ONLY,
            AgentPermissionProfile.restrictByParent(
                parent = AgentPermissionProfile.READ_ONLY,
                requested = AgentPermissionProfile.FULL_ACCESS,
            ),
        )
        assertEquals(
            AgentPermissionProfile.ASK_ON_WRITE,
            AgentPermissionProfile.restrictByParent(
                parent = AgentPermissionProfile.ASK_ON_WRITE,
                requested = AgentPermissionProfile.FULL_ACCESS,
            ),
        )
        assertEquals(
            AgentPermissionProfile.READ_ONLY,
            AgentPermissionProfile.restrictByParent(
                parent = AgentPermissionProfile.FULL_ACCESS,
                requested = AgentPermissionProfile.READ_ONLY,
            ),
        )
    }

    @Test
    fun subagentMcpIsDisabledByDefaultAndChildCannotExceedParentPolicy() {
        assertFalse("Subagent MCP must be OFF by default", DEFAULT_SUBAGENT_MCP_ENABLED)

        val parentPolicy = buildMainAgentMcpPolicy(
            mcpToolsEnabled = true,
            serverPolicies = mapOf(
                "proton" to McpPolicyAction.ASK,
                "blocked_srv" to McpPolicyAction.DENY,
            ),
            toolPolicies = mapOf(
                AgentMcpPolicy.toolKey("proton", "disconnect") to McpPolicyAction.DENY,
            ),
        )

        // Child attempts to escalate everything to ALLOW.
        val childPolicy = buildSubagentMcpPolicy(
            parentPolicy = parentPolicy,
            subagentMcpEnabled = true,
            serverPolicies = mapOf(
                "proton" to McpPolicyAction.ALLOW,
                "blocked_srv" to McpPolicyAction.ALLOW,
            ),
            toolPolicies = mapOf(
                AgentMcpPolicy.toolKey("proton", "disconnect") to McpPolicyAction.ALLOW,
                AgentMcpPolicy.toolKey("proton", "status") to McpPolicyAction.ALLOW,
            ),
        )

        // Server DENY cannot be escalated.
        assertEquals(McpPolicyAction.DENY, childPolicy.resolveServerAction("blocked_srv"))
        assertFalse(childPolicy.isServerDiscoverable("blocked_srv"))

        // Server ASK cannot be escalated to ALLOW.
        assertEquals(McpPolicyAction.ASK, childPolicy.resolveServerAction("proton"))
        assertEquals(McpPolicyAction.ASK, childPolicy.resolveToolAction("proton", "status"))

        // Tool DENY cannot be escalated to ALLOW.
        assertEquals(McpPolicyAction.DENY, childPolicy.resolveToolAction("proton", "disconnect"))
        assertFalse(childPolicy.isToolDiscoverable("proton", "disconnect"))
    }

    @Test
    fun thinkingLevelOverridePropagatesIntoProviderGenerationConfig() {
        val baseConfig = GenerationConfig(
            providerName = "openai",
            modelId = "o3",
            apiKey = "test-key",
            effectiveSystemPrompt = null,
            codeExecutionEnabled = false,
            googleSearchEnabled = false,
            baseUrl = null,
            thinkingEnabled = false,
            thinkingLevel = "low",
        )
        val baseCtx = GenerationContext(
            conversationId = "child-1",
            permissionProfile = AgentPermissionProfile.ASK_ON_WRITE,
            mcpToolsEnabled = true,
            mcpAccessPolicy = AgentMcpPolicy(enabled = true),
        )
        val snapshot = GenerationAdmissionSnapshot(
            conversationId = "child-1",
            runId = "run-1",
            selectedModelId = "openai:o3",
            config = baseConfig,
            context = baseCtx,
            providerInstances = mapOf("openai" to mockk(relaxed = true)),
            automaticCompact = AutomaticCompactConfig(
                enabled = false,
                thresholdPercent = 80,
                request = CompactRequest(model = "openai:o3", prompt = "", retainLogicalMessages = 4),
                providerName = "openai",
                apiKey = "test-key",
                baseUrl = null,
                responsesApiEnabled = true,
                provider = null,
                configured = true,
                generationConfig = baseConfig,
                providerInstances = emptyMap(),
                generationContext = baseCtx,
                mainModelId = baseConfig.modelId,
            ),
            titleGenerationEnabled = false,
        )

        val overrideCtx = baseCtx.copy(
            thinkingLevelOverride = "high",
            permissionProfile = AgentPermissionProfile.FULL_ACCESS, // parent-validated override takes precedence
            mcpAccessPolicy = AgentMcpPolicy.DISABLED,
        )

        val applied = applyTaskContextOverrides(
            captured = snapshot,
            conversationId = "child-1",
            contextOverride = overrideCtx,
            foregroundServiceManagedExternally = false,
        )

        assertTrue(applied.config.thinkingEnabled)
        assertEquals("high", applied.config.thinkingLevel)
        assertEquals("high", applied.automaticCompact.generationConfig.thinkingLevel)
        assertEquals(AgentPermissionProfile.FULL_ACCESS, applied.context.permissionProfile)
        assertFalse(applied.context.mcpToolsEnabled)
    }

    @Test
    fun orchestrationMailPillParsesEnvelopeAndApiProjectionPreservesRawBody() {
        val raw = "[ORCH_MAIL id=3f53feed-5213-4c82-892d-63e4adbb3ea9 seq=2 from=619815cd thread=07328c77 kind=RESULT priority=HIGH]\nT1 consumer result: ok"
        val parsed = parseOrchestrationEnvelope(raw)
        assertNotNull(parsed)
        assertEquals("RESULT", parsed!!.badge)
        assertEquals("HIGH", parsed.priority)
        assertEquals("T1 consumer result: ok", parsed.summary)
        assertFalse(parsed.summary.contains("3f53feed"))

        val apiText = automaticMessageApiText(MessageSource.ORCHESTRATION, raw)
        assertTrue(apiText.startsWith("<agent_channel>"))
        assertTrue(apiText.contains("3f53feed-5213-4c82-892d-63e4adbb3ea9"))
    }

    private fun testAdmissionSnapshot(
        conversationId: String,
        context: GenerationContext,
    ): GenerationAdmissionSnapshot {
        val baseConfig = GenerationConfig(
            providerName = "openai",
            modelId = "o3",
            apiKey = "test-key",
            effectiveSystemPrompt = null,
            codeExecutionEnabled = false,
            googleSearchEnabled = false,
            baseUrl = null,
            thinkingEnabled = false,
            thinkingLevel = "low",
        )
        return GenerationAdmissionSnapshot(
            conversationId = conversationId,
            runId = "run-orch-1",
            selectedModelId = "openai:o3",
            config = baseConfig,
            context = context,
            providerInstances = mapOf("openai" to mockk(relaxed = true)),
            automaticCompact = AutomaticCompactConfig(
                enabled = false,
                thresholdPercent = 80,
                request = CompactRequest(model = "openai:o3", prompt = "", retainLogicalMessages = 4),
                providerName = "openai",
                apiKey = "test-key",
                baseUrl = null,
                responsesApiEnabled = true,
                provider = null,
                configured = true,
                generationConfig = baseConfig,
                providerInstances = emptyMap(),
                generationContext = context,
                mainModelId = baseConfig.modelId,
            ),
            titleGenerationEnabled = false,
        )
    }

    @Test
    fun orchestrationRuntimeOverlayPreservesShellCapabilitiesAndAuthorizesShellExecOnWake() {
        val sshServer = ShellDeviceConfig(name = "kali", type = "ssh", sshHost = "10.0.0.5")
        val captured = testAdmissionSnapshot(
            conversationId = "worker-kuzey",
            context = GenerationContext(
                conversationId = "worker-kuzey",
                shellEnabled = true,
                shellDevices = listOf(sshServer),
                sandboxEnabled = true,
                webSearchEnabled = true,
                // Simulate subagentPermissionProfile defaulting to READ_ONLY in Settings while Root has FULL_ACCESS.
                permissionProfile = AgentPermissionProfile.READ_ONLY,
                disabledToolGroups = emptySet(),
            ),
        )
        val org = OrchOrgEntity(rootConversationId = "root-1", maxDepth = 3, createdAt = 1L, updatedAt = 1L)
        val worker = OrchAgentEntity(
            conversationId = "worker-kuzey",
            rootConversationId = "root-1",
            parentConversationId = "root-1",
            name = "Kuzey",
            role = "worker",
            depth = 1,
            canSpawn = false,
            createdAt = 1L,
            updatedAt = 1L,
        )

        // Worker wakes up with control=null (or permissionProfile=null) and empty disabledToolGroups.
        val overlaid = applyOrchestrationRuntimeOverlay(
            captured = captured,
            agent = worker,
            org = org,
            control = AgentControlOverride(permissionProfile = null, disabledToolGroups = emptySet()),
            rootPermissionProfile = AgentPermissionProfile.FULL_ACCESS,
            globalMcpToolsEnabled = true,
            defaultSubagentMcpPolicy = AgentMcpPolicy.DISABLED,
            subagentModelIds = listOf("openai:o3"),
        )

        assertTrue("shellEnabled must survive orchestration wake", overlaid.context.shellEnabled)
        assertEquals(listOf(sshServer), overlaid.context.shellDevices)
        assertTrue("sandboxEnabled must survive orchestration wake", overlaid.context.sandboxEnabled)
        assertTrue("webSearchEnabled must survive orchestration wake", overlaid.context.webSearchEnabled)
        assertEquals(AgentPermissionProfile.FULL_ACCESS, overlaid.context.permissionProfile)
        assertEquals("root-1", overlaid.context.orchestrationRootId)
        assertEquals(1, overlaid.context.orchestrationDepth)

        val shellDefs = ShellToolDefinitions.build(overlaid.context).map { it.function.name }.toSet()
        assertTrue("shell_exec must be authorized on provider pass after orchestration wake", "shell_exec" in shellDefs)
        assertTrue("shell_list must be authorized on provider pass after orchestration wake", "shell_list" in shellDefs)
    }

    @Test
    fun orchestrationRuntimeOverlayHonorsExplicitReadOnlyAndRootReadOnlyCeiling() {
        val captured = testAdmissionSnapshot(
            conversationId = "worker-bora",
            context = GenerationContext(
                conversationId = "worker-bora",
                shellEnabled = true,
                sandboxEnabled = true,
                permissionProfile = AgentPermissionProfile.FULL_ACCESS,
            ),
        )
        val org = OrchOrgEntity(rootConversationId = "root-1", maxDepth = 3, createdAt = 1L, updatedAt = 1L)
        val worker = OrchAgentEntity(
            conversationId = "worker-bora",
            rootConversationId = "root-1",
            parentConversationId = "root-1",
            name = "Bora",
            role = "worker",
            depth = 1,
            createdAt = 1L,
            updatedAt = 1L,
        )

        val explicitReadOnly = applyOrchestrationRuntimeOverlay(
            captured = captured,
            agent = worker,
            org = org,
            control = AgentControlOverride(permissionProfile = AgentPermissionProfile.READ_ONLY),
            rootPermissionProfile = AgentPermissionProfile.FULL_ACCESS,
            globalMcpToolsEnabled = false,
            defaultSubagentMcpPolicy = AgentMcpPolicy.DISABLED,
            subagentModelIds = null,
        )
        assertEquals(AgentPermissionProfile.READ_ONLY, explicitReadOnly.context.permissionProfile)
        assertFalse(
            "explicit READ_ONLY must still block shell_exec",
            "shell_exec" in ShellToolDefinitions.build(explicitReadOnly.context).map { it.function.name },
        )

        val inheritedRootReadOnly = applyOrchestrationRuntimeOverlay(
            captured = captured,
            agent = worker,
            org = org,
            control = null,
            rootPermissionProfile = AgentPermissionProfile.READ_ONLY,
            globalMcpToolsEnabled = false,
            defaultSubagentMcpPolicy = AgentMcpPolicy.DISABLED,
            subagentModelIds = null,
        )
        assertEquals(AgentPermissionProfile.READ_ONLY, inheritedRootReadOnly.context.permissionProfile)
    }

    @Test
    fun orchestrationRuntimeOverlayPreservesRootCapabilitiesWhenRootWakes() {
        val sshServer = ShellDeviceConfig(name = "kali", type = "ssh", sshHost = "10.0.0.5")
        val rootMcp = AgentMcpPolicy(enabled = true)
        val captured = testAdmissionSnapshot(
            conversationId = "root-1",
            context = GenerationContext(
                conversationId = "root-1",
                shellEnabled = true,
                shellDevices = listOf(sshServer),
                sandboxEnabled = true,
                subagentToolsEnabled = true,
                accessPastConversations = true,
                mcpToolsEnabled = true,
                mcpAccessPolicy = rootMcp,
                permissionProfile = AgentPermissionProfile.FULL_ACCESS,
            ),
        )
        val org = OrchOrgEntity(rootConversationId = "root-1", maxDepth = 3, createdAt = 1L, updatedAt = 1L)
        val root = OrchAgentEntity(
            conversationId = "root-1",
            rootConversationId = "root-1",
            parentConversationId = null,
            name = "Root",
            role = "root",
            depth = 0,
            canSpawn = true,
            canInspectPeers = true,
            canSteerDescendants = true,
            createdAt = 1L,
            updatedAt = 1L,
        )

        val overlaid = applyOrchestrationRuntimeOverlay(
            captured = captured,
            agent = root,
            org = org,
            control = null,
            rootPermissionProfile = AgentPermissionProfile.FULL_ACCESS,
            globalMcpToolsEnabled = true,
            defaultSubagentMcpPolicy = AgentMcpPolicy.DISABLED,
            subagentModelIds = listOf("openai:o3"),
        )

        assertTrue(overlaid.context.shellEnabled)
        assertEquals(listOf(sshServer), overlaid.context.shellDevices)
        assertTrue(overlaid.context.subagentToolsEnabled)
        assertTrue(overlaid.context.accessPastConversations)
        assertTrue(overlaid.context.mcpToolsEnabled)
        assertEquals(rootMcp, overlaid.context.mcpAccessPolicy)
        assertEquals(AgentPermissionProfile.FULL_ACCESS, overlaid.context.permissionProfile)
    }
}
