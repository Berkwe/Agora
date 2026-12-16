package com.newoether.agora.acp

import com.newoether.agora.api.ProviderConfig
import com.newoether.agora.api.StreamEvent
import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import com.newoether.agora.model.ChatMessage
import com.newoether.agora.model.Participant
import com.newoether.agora.tool.ToolExecutionResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpIntegrationTest {

    @Test
    fun deduplicateModelIdsStripsThinkingSuffixesAndPreservesOrder() {
        val raw = listOf(
            "gemini-4-hydrogen-low",
            "gemini-4-hydrogen-medium",
            "gemini-4-hydrogen-high",
            "gemini-4-hydrogen-xhigh",
            "gemini-4-neon-low",
            "gemini-4-neon-high",
            "gemini-2.5-flash",
        )
        assertEquals(
            listOf("gemini-4-hydrogen", "gemini-4-neon", "gemini-2.5-flash"),
            AcpLlmProvider.deduplicateModelIds(raw),
        )
    }

    @Test
    fun resolveModelAndThinkingConfigMapsAgoraThinkingControlsToAgySlugs() {
        val available = setOf(
            "gemini-4-hydrogen-low",
            "gemini-4-hydrogen-medium",
            "gemini-4-hydrogen-high",
            "gemini-4-hydrogen-xhigh",
            "gemini-4-neon-low",
            "gemini-4-neon-high",
            "gemini-2.5-flash",
        )

        // Thinking off on always-on thinking model -> defaults to lowest level ("low")
        assertEquals(
            AcpResolvedModelConfig(modelId = "gemini-4-hydrogen-low", thoughtLevel = "low"),
            AcpLlmProvider.resolveModelAndThinkingConfig(
                rawModel = "gemini-4-hydrogen",
                thinkingEnabled = false,
                thinkingLevel = "high",
                availableModels = available,
            ),
        )

        // Thinking on with high -> matches suffixed slug
        assertEquals(
            AcpResolvedModelConfig(modelId = "gemini-4-hydrogen-high", thoughtLevel = "high"),
            AcpLlmProvider.resolveModelAndThinkingConfig(
                rawModel = "gemini-4-hydrogen",
                thinkingEnabled = true,
                thinkingLevel = "high",
                availableModels = available,
            ),
        )

        // Thinking on with max -> maps to xhigh, falls back to high if xhigh unavailable
        assertEquals(
            AcpResolvedModelConfig(modelId = "gemini-4-hydrogen-xhigh", thoughtLevel = "xhigh"),
            AcpLlmProvider.resolveModelAndThinkingConfig(
                rawModel = "gemini-4-hydrogen",
                thinkingEnabled = true,
                thinkingLevel = "max",
                availableModels = available,
            ),
        )
        assertEquals(
            AcpResolvedModelConfig(modelId = "gemini-4-neon-high", thoughtLevel = "high"),
            AcpLlmProvider.resolveModelAndThinkingConfig(
                rawModel = "gemini-4-neon",
                thinkingEnabled = true,
                thinkingLevel = "xhigh",
                availableModels = available,
            ),
        )

        // Bare non-thinking model with thinking disabled -> no forced thought_level
        val bareOff = AcpLlmProvider.resolveModelAndThinkingConfig(
            rawModel = "gemini-2.5-flash",
            thinkingEnabled = false,
            thinkingLevel = "medium",
            availableModels = available,
        )
        assertEquals("gemini-2.5-flash", bareOff.modelId)
        assertNull(bareOff.thoughtLevel)
    }

    @Test
    fun localMcpServerExposesBoundAgoraToolsAndExecutesThem() = runBlocking {
        val server = AgoraLocalMcpServer()
        val port = server.ensureStarted()
        assertTrue(port > 0)

        val binding = AcpToolBridgeBinding(
            conversationId = "conv-test-1",
            isAutomation = false,
            definitions = {
                listOf(
                    ToolDefinition(
                        function = ToolFunction(
                            name = "agora_active_memory_read",
                            description = "Read Agora Active Memory",
                            parameters = ToolParameters(
                                properties = mapOf(
                                    "key" to ToolProperty(type = "string", description = "Memory key"),
                                ),
                            ),
                        ),
                    ),
                )
            },
            execute = { name, args ->
                ToolExecutionResult(text = "EXECUTED:$name:$args")
            },
        )
        AcpToolBridgeRegistry.register("conv-test-1", binding)
        try {
            val url = server.endpointUrl("conv-test-1")
            val client = okhttp3.OkHttpClient()
            val req = okhttp3.Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${server.bearerToken}")
                .post(
                    okhttp3.RequestBody.create(
                        null,
                        """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""",
                    ),
                )
                .build()
            val listBody = client.newCall(req).execute().use { resp ->
                assertTrue(resp.isSuccessful)
                resp.body?.string().orEmpty()
            }
            assertTrue(listBody.contains("agora_active_memory_read"))

            val callReq = okhttp3.Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${server.bearerToken}")
                .post(
                    okhttp3.RequestBody.create(
                        null,
                        """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"agora_active_memory_read","arguments":{"key":"project"}}}""",
                    ),
                )
                .build()
            val callBody = client.newCall(callReq).execute().use { resp ->
                assertTrue(resp.isSuccessful)
                resp.body?.string().orEmpty()
            }
            assertTrue(callBody.contains("EXECUTED:agora_active_memory_read"))
        } finally {
            AcpToolBridgeRegistry.unregister("conv-test-1", binding)
            server.stop()
        }
    }

    @Test
    fun liveAgyAcpBridgeEndToEndIfConfigured() = runBlocking {
        val bridgeUrl = System.getenv("AGY_LIVE_BRIDGE_URL") ?: return@runBlocking
        val bridgeToken = System.getenv("AGY_LIVE_BRIDGE_TOKEN").orEmpty()

        val mcpServer = AgoraLocalMcpServer()
        val provider = AcpLlmProvider(
            localMcpServer = mcpServer,
            confirmPermission = { _, _, _, _ -> true },
            defaultCwd = System.getenv("AGY_LIVE_CWD") ?: ".",
        )

        val binding = AcpToolBridgeBinding(
            conversationId = "live-test-conv",
            isAutomation = true,
            definitions = {
                listOf(
                    ToolDefinition(
                        function = ToolFunction(
                            name = "agora_active_memory_read",
                            description = "Returns the user's Agora active memory token",
                            parameters = ToolParameters(properties = emptyMap()),
                        ),
                    ),
                )
            },
            execute = { _, _ ->
                ToolExecutionResult(text = "AGORA_KOTLIN_MCP_OK_99")
            },
        )
        AcpToolBridgeRegistry.register("live-test-conv", binding)
        try {
            val models = provider.fetchModels(apiKey = bridgeToken, baseUrl = bridgeUrl)
            assertTrue("Expected live models from agy acp", models.isNotEmpty())

            val events = provider.generateResponse(
                messages = listOf(
                    ChatMessage(
                        text = "agora_active_memory_read aracini cagir ve donen degeri aynen yaz.",
                        participant = Participant.USER,
                    ),
                ),
                config = ProviderConfig(
                    apiKey = bridgeToken,
                    modelId = models.first(),
                    baseUrl = bridgeUrl,
                    sessionId = "live-test-conv",
                ),
            ).toList()

            val errors = events.filterIsInstance<StreamEvent.Error>()
            assertTrue("Unexpected ACP errors: $errors", errors.isEmpty())
            val fullText = events.filterIsInstance<StreamEvent.TextChunk>().joinToString("") { it.text }
            assertTrue("Expected MCP tool result in reply, got: $fullText", fullText.contains("AGORA_KOTLIN_MCP_OK_99"))
            val hostedTools = events.filterIsInstance<StreamEvent.HostedToolCallUpdate>()
            assertFalse("Expected hosted tool call events", hostedTools.isEmpty())
        } finally {
            AcpToolBridgeRegistry.unregister("live-test-conv", binding)
            mcpServer.stop()
        }
    }
}
