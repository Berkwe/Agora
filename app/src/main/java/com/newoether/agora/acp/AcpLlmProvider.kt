package com.newoether.agora.acp

import android.util.Base64
import com.newoether.agora.api.GenerationError
import com.newoether.agora.api.LlmProvider
import com.newoether.agora.api.ProviderConfig
import com.newoether.agora.api.StreamEvent
import com.newoether.agora.model.ChatMessage
import com.newoether.agora.model.Participant
import com.newoether.agora.util.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal data class AcpResolvedModelConfig(
    val modelId: String,
    val thoughtLevel: String?,
)

/**
 * First-class Agora [LlmProvider] backed by Google Antigravity CLI (`agy acp`) via
 * `agy-acp-bridge.py`, with all enabled Agora Android tools bridged into `agy` over
 * [AgoraLocalMcpServer].
 */
class AcpLlmProvider(
    private val localMcpServer: AgoraLocalMcpServer,
    private val confirmPermission: suspend (
        title: String,
        summary: String,
        conversationId: String?,
        isAutomation: Boolean,
    ) -> Boolean = { _, _, _, isAutomation -> isAutomation },
    private val defaultCwd: String = ".",
) : LlmProvider {

    override val name: String = Constants.PROVIDER_ANTIGRAVITY_ACP
    override val defaultBaseUrl: String = "ws://127.0.0.1:8765"
    override val nativeTextParsingAuthoritative: Boolean = true

    private val conversationSessions = ConcurrentHashMap<String, String>()
    private val availableModelsByBridge = ConcurrentHashMap<String, Set<String>>()

    override suspend fun fetchModels(apiKey: String, baseUrl: String?): List<String> {
        val url = baseUrl?.takeIf { it.isNotBlank() } ?: defaultBaseUrl
        val client = AcpClient(wsUrl = url, bearerToken = apiKey)
        return try {
            client.connect(timeoutMs = 15_000L)
            val initResp = client.sendRequest({ id -> AcpProtocolCodec.buildInitializeRequest(id) }, timeoutMs = 15_000L)
            extractRpcError(initResp)?.let { throw IllegalStateException(it) }

            val sessResp = client.sendRequest(
                { id -> AcpProtocolCodec.buildSessionNewRequest(id, cwd = defaultCwd, mcpServers = emptyList()) },
                timeoutMs = 20_000L,
            )
            extractRpcError(sessResp)?.let { throw IllegalStateException(it) }
            val result = sessResp["result"]?.jsonObject ?: return emptyList()
            val rawIds = AcpProtocolCodec.parseAvailableModels(result).map { it.modelId }
            if (rawIds.isNotEmpty()) {
                availableModelsByBridge[url] = rawIds.toSet()
            }
            deduplicateModelIds(rawIds)
        } finally {
            client.close()
        }
    }

    override fun generateResponse(
        messages: List<ChatMessage>,
        config: ProviderConfig,
    ): Flow<StreamEvent> = channelFlow {
        val bridgeUrl = config.baseUrl?.takeIf { it.isNotBlank() } ?: defaultBaseUrl
        val sessionKey = config.sessionId?.takeIf { it.isNotBlank() } ?: "default"
        val binding = AcpToolBridgeRegistry.resolve(sessionKey)

        // Ensure Agora's localhost MCP server is running so agy can invoke all enabled Agora tools.
        val mcpServers = runCatching {
            localMcpServer.ensureStarted()
            listOf(
                AcpMcpServerSpec(
                    name = "agora_tools",
                    url = localMcpServer.endpointUrl(sessionKey),
                    bearerToken = binding?.sessionBearerToken ?: localMcpServer.bearerToken,
                ),
            )
        }.getOrDefault(emptyList())

        var activeAcpSessionId: String? = null
        var streamingPromptActive = false
        val client = AcpClient(
            wsUrl = bridgeUrl,
            bearerToken = config.apiKey,
            onServerRequest = { reqId, method, params ->
                when (method) {
                    "session/request_permission" -> {
                        val toolCall = params?.get("toolCall") as? JsonObject
                        val title = toolCall?.get("title")?.jsonPrimitive?.contentOrNull ?: "Antigravity Tool"
                        val kind = toolCall?.get("kind")?.jsonPrimitive?.contentOrNull ?: "action"
                        val options = params?.get("options") as? JsonArray
                        val allow = confirmPermission(
                            title,
                            "ACP $kind: $title",
                            binding?.conversationId ?: config.sessionId,
                            binding?.isAutomation == true,
                        )
                        val optionId = AcpProtocolCodec.selectPermissionOptionId(options, allow)
                        AcpProtocolCodec.buildPermissionResponse(reqId, optionId)
                    }
                    else -> null
                }
            },
            onNotification = { method, params ->
                if (streamingPromptActive && method == "session/update" && params != null) {
                    val update = params["update"] as? JsonObject ?: return@AcpClient
                    mapSessionUpdate(update)?.let { send(it) }
                }
            },
        )

        try {
            client.connect(timeoutMs = 15_000L)
            val initResp = client.sendRequest({ id -> AcpProtocolCodec.buildInitializeRequest(id) }, timeoutMs = 15_000L)
            extractRpcError(initResp)?.let { err ->
                send(StreamEvent.Error(GenerationError.Api(code = "acp_init", type = "acp", message = err)))
                return@channelFlow
            }

            // Reuse existing linear ACP session when available; create a clean new session otherwise.
            val existingAcpId = conversationSessions[sessionKey]
            var isFreshSession = false
            var sessionAvailableModels: Set<String> = availableModelsByBridge[bridgeUrl].orEmpty()
            val acpSessionId = if (existingAcpId != null) {
                val loadResp = runCatching {
                    client.sendRequest(
                        { id ->
                            AcpProtocolCodec.buildSessionLoadRequest(
                                id = id,
                                sessionId = existingAcpId,
                                cwd = defaultCwd,
                                mcpServers = mcpServers,
                            )
                        },
                        timeoutMs = 20_000L,
                    )
                }.getOrNull()
                if (loadResp != null && extractRpcError(loadResp) == null) {
                    val loadedModels = loadResp["result"]?.jsonObject
                        ?.let { AcpProtocolCodec.parseAvailableModels(it).map { m -> m.modelId }.toSet() }
                        .orEmpty()
                    if (loadedModels.isNotEmpty()) {
                        sessionAvailableModels = loadedModels
                        availableModelsByBridge[bridgeUrl] = loadedModels
                    }
                    existingAcpId
                } else {
                    isFreshSession = true
                    val (newId, newModels) = createNewSession(client, mcpServers)
                    if (newModels.isNotEmpty()) {
                        sessionAvailableModels = newModels
                        availableModelsByBridge[bridgeUrl] = newModels
                    }
                    newId
                }
            } else {
                isFreshSession = true
                val (newId, newModels) = createNewSession(client, mcpServers)
                if (newModels.isNotEmpty()) {
                    sessionAvailableModels = newModels
                    availableModelsByBridge[bridgeUrl] = newModels
                }
                newId
            }
            activeAcpSessionId = acpSessionId
            conversationSessions[sessionKey] = acpSessionId

            // Configure selected model & thinking level from Agora's settings.
            applyModelAndThinkingConfig(client, acpSessionId, config, sessionAvailableModels)

            // Build prompt blocks from the latest user turn (+ concise active context on fresh session).
            val promptBlocks = buildPromptBlocks(messages, config, includeSystemContext = isFreshSession)
            streamingPromptActive = true
            val promptResp = client.sendRequest(
                { id -> AcpProtocolCodec.buildPromptRequest(id, acpSessionId, promptBlocks) },
                timeoutMs = 600_000L,
            )
            extractRpcError(promptResp)?.let { err ->
                send(StreamEvent.Error(GenerationError.Api(code = "acp_prompt", type = "acp", message = err)))
                return@channelFlow
            }
            promptResp["result"]?.jsonObject?.let { res ->
                AcpProtocolCodec.parseUsageTokens(res)?.let { (total, thought) ->
                    send(StreamEvent.UsageUpdate(tokenCount = total, thoughtsTokenCount = thought))
                }
            }
        } catch (cancelled: CancellationException) {
            activeAcpSessionId?.let { sid ->
                runCatching { client.sendNotification(AcpProtocolCodec.buildCancelNotification(sid)) }
            }
            throw cancelled
        } catch (err: Exception) {
            send(
                StreamEvent.Error(
                    GenerationError.Network(
                        statusCode = 0,
                        message = err.message ?: "ACP bridge error",
                    ),
                ),
            )
        } finally {
            streamingPromptActive = false
            client.close()
        }
    }

    private suspend fun createNewSession(
        client: AcpClient,
        mcpServers: List<AcpMcpServerSpec>,
    ): Pair<String, Set<String>> {
        val resp = client.sendRequest(
            { id -> AcpProtocolCodec.buildSessionNewRequest(id, cwd = defaultCwd, mcpServers = mcpServers) },
            timeoutMs = 25_000L,
        )
        extractRpcError(resp)?.let { throw IllegalStateException(it) }
        val result = resp["result"]?.jsonObject
        val sessionId = result?.get("sessionId")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("ACP session/new returned no sessionId")
        val available = result.let { AcpProtocolCodec.parseAvailableModels(it).map { m -> m.modelId }.toSet() }
        return sessionId to available
    }

    private suspend fun applyModelAndThinkingConfig(
        client: AcpClient,
        acpSessionId: String,
        config: ProviderConfig,
        availableModels: Set<String>,
    ) {
        val rawModel = config.modelId.substringAfterLast(':').trim()
        if (rawModel.isBlank()) return

        val resolved = resolveModelAndThinkingConfig(
            rawModel = rawModel,
            thinkingEnabled = config.thinkingEnabled,
            thinkingLevel = config.thinkingLevel,
            availableModels = availableModels,
        )
        runCatching {
            client.sendRequest(
                { id -> AcpProtocolCodec.buildSetConfigOptionRequest(id, acpSessionId, "model", resolved.modelId) },
                timeoutMs = 10_000L,
            )
        }
        resolved.thoughtLevel?.let { level ->
            runCatching {
                client.sendRequest(
                    { id ->
                        AcpProtocolCodec.buildSetConfigOptionRequest(
                            id,
                            acpSessionId,
                            "thought_level",
                            level,
                        )
                    },
                    timeoutMs = 10_000L,
                )
            }
        }
    }

    private fun buildPromptBlocks(
        messages: List<ChatMessage>,
        config: ProviderConfig,
        includeSystemContext: Boolean,
    ): List<AcpPromptBlock> {
        val latestUser = messages.lastOrNull { it.participant == Participant.USER }
        val userText = latestUser?.text.orEmpty()
        val fullText = buildString {
            if (includeSystemContext && !config.systemPrompt.isNullOrBlank()) {
                val trimmedSys = config.systemPrompt!!.trim().take(8_000)
                append("[Agora Context & Active Memory]\n")
                append(trimmedSys)
                append("\n\n")
            }
            if (!config.userPrepend.isNullOrBlank()) {
                append(config.userPrepend)
                append("\n")
            }
            append(userText)
            if (!config.userPostpend.isNullOrBlank()) {
                append("\n")
                append(config.userPostpend)
            }
        }.trim()

        val blocks = mutableListOf<AcpPromptBlock>()
        if (fullText.isNotEmpty()) {
            blocks += AcpPromptBlock(type = "text", text = fullText)
        }
        if (config.includeImages && latestUser != null) {
            latestUser.images.forEach { path ->
                val file = File(path)
                if (file.isFile && file.length() in 1L..(10L * 1024L * 1024L)) {
                    runCatching {
                        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                        blocks += AcpPromptBlock(
                            type = "image",
                            data = b64,
                            mimeType = guessImageMime(file.name),
                        )
                    }
                }
            }
        }
        if (blocks.isEmpty()) {
            blocks += AcpPromptBlock(type = "text", text = "Continue.")
        }
        return blocks
    }

    private fun mapSessionUpdate(update: JsonObject): StreamEvent? {
        return when (update["sessionUpdate"]?.jsonPrimitive?.contentOrNull) {
            "agent_message_chunk" -> {
                val text = update["content"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                text?.takeIf { it.isNotEmpty() }?.let { StreamEvent.TextChunk(it) }
            }
            "agent_thought_chunk" -> {
                val text = update["content"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                text?.takeIf { it.isNotEmpty() }?.let { StreamEvent.ThoughtChunk(it) }
            }
            "tool_call", "tool_call_update" -> {
                val callId = update["toolCallId"]?.jsonPrimitive?.contentOrNull ?: "acp_tool"
                val title = update["title"]?.jsonPrimitive?.contentOrNull ?: "ACP Tool"
                val status = update["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val rawInput = update["rawInput"]?.toString().orEmpty()
                val rawOutput = extractToolOutput(update)
                val isTerminal = status == "completed" || status == "failed" || status == "cancelled"
                StreamEvent.HostedToolCallUpdate(
                    streamKey = "acp_$callId",
                    name = title,
                    arguments = rawInput.take(2_000),
                    result = if (isTerminal) rawOutput.ifBlank { status } else null,
                    isError = status == "failed" || status == "cancelled",
                )
            }
            else -> null
        }
    }

    private fun extractToolOutput(update: JsonObject): String {
        val contentArr = update["content"] as? JsonArray
        if (contentArr != null && contentArr.isNotEmpty()) {
            val parts = contentArr.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "content" -> obj["content"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                    "diff" -> {
                        val path = obj["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val newText = obj["newText"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        "Diff ($path):\n${newText.take(2_000)}"
                    }
                    else -> obj["text"]?.jsonPrimitive?.contentOrNull
                }
            }
            if (parts.isNotEmpty()) return parts.joinToString("\n").take(8_000)
        }
        return update["rawOutput"]?.toString()?.take(8_000).orEmpty()
    }

    private fun extractRpcError(msg: JsonObject): String? {
        val err = msg["error"] as? JsonObject ?: return null
        val code = err["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val message = err["message"]?.jsonPrimitive?.contentOrNull ?: err.toString()
        return if (code.isNotBlank()) "ACP error ($code): $message" else message
    }

    private fun guessImageMime(fileName: String): String = when (fileName.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> "image/jpeg"
    }

    internal companion object {
        private val LEVEL_FALLBACK_ORDER = listOf("low", "medium", "high", "xhigh")

        fun deduplicateModelIds(rawModelIds: List<String>): List<String> =
            rawModelIds.map { stripThinkingSuffix(it.trim()) }.filter { it.isNotBlank() }.distinct()

        fun resolveModelAndThinkingConfig(
            rawModel: String,
            thinkingEnabled: Boolean,
            thinkingLevel: String,
            availableModels: Set<String> = emptySet(),
        ): AcpResolvedModelConfig {
            val baseModel = stripThinkingSuffix(rawModel.trim())
            val explicitSuffix = extractThinkingSuffix(rawModel.trim())
            val hasBareModel = availableModels.contains(baseModel)
            val hasSuffixedVariants = availableModels.any { it.startsWith("$baseModel-") && extractThinkingSuffix(it) != null }

            val targetLevel = when {
                explicitSuffix != null -> explicitSuffix
                !thinkingEnabled -> if (hasBareModel && !hasSuffixedVariants) null else "low"
                else -> normalizeThinkingLevel(thinkingLevel) ?: "low"
            }

            val resolvedModelId = when {
                targetLevel == null -> baseModel
                availableModels.contains("$baseModel-$targetLevel") -> "$baseModel-$targetLevel"
                hasBareModel -> baseModel
                hasSuffixedVariants -> pickClosestSuffixedVariant(baseModel, targetLevel, availableModels) ?: baseModel
                else -> baseModel
            }

            val resolvedThoughtLevel = when {
                targetLevel == null -> null
                resolvedModelId != baseModel -> extractThinkingSuffix(resolvedModelId) ?: targetLevel
                else -> targetLevel
            }

            return AcpResolvedModelConfig(
                modelId = resolvedModelId,
                thoughtLevel = resolvedThoughtLevel,
            )
        }

        private fun pickClosestSuffixedVariant(
            baseModel: String,
            targetLevel: String,
            availableModels: Set<String>,
        ): String? {
            val targetIdx = LEVEL_FALLBACK_ORDER.indexOf(targetLevel).coerceAtLeast(0)
            for (idx in targetIdx downTo 0) {
                val candidate = "$baseModel-${LEVEL_FALLBACK_ORDER[idx]}"
                if (availableModels.contains(candidate)) return candidate
            }
            for (idx in (targetIdx + 1) until LEVEL_FALLBACK_ORDER.size) {
                val candidate = "$baseModel-${LEVEL_FALLBACK_ORDER[idx]}"
                if (availableModels.contains(candidate)) return candidate
            }
            return null
        }

        fun stripThinkingSuffix(modelId: String): String =
            modelId.removeSuffix("-xhigh").removeSuffix("-high").removeSuffix("-medium").removeSuffix("-low")

        fun extractThinkingSuffix(modelId: String): String? = when {
            modelId.endsWith("-xhigh") -> "xhigh"
            modelId.endsWith("-high") -> "high"
            modelId.endsWith("-medium") -> "medium"
            modelId.endsWith("-low") -> "low"
            else -> null
        }

        fun normalizeThinkingLevel(level: String): String? = when (level.trim().lowercase()) {
            "minimal", "min", "low", "quick", "fast" -> "low"
            "medium", "balanced", "balance" -> "medium"
            "high", "deep" -> "high"
            "extra", "xhigh", "x-high", "extra-high", "extreme", "max", "maximum" -> "xhigh"
            else -> null
        }
    }
}
