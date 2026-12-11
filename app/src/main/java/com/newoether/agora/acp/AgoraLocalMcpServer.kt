package com.newoether.agora.acp

import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64

/**
 * Localhost-only (`127.0.0.1`) Streamable HTTP MCP server hosted inside Agora using Ktor CIO.
 * Exposes all currently enabled Agora [com.newoether.agora.tool.ToolProvider]s to `agy acp`.
 */
class AgoraLocalMcpServer(
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) {
    private val lock = Any()
    private var server: EmbeddedServer<*, *>? = null
    private var boundPort: Int = 0

    val bearerToken: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }

    suspend fun ensureStarted(): Int {
        synchronized(lock) {
            if (server != null && boundPort > 0) return boundPort
        }
        val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/mcp") { handleMcpRequest(call, sessionKey = null) }
                post("/mcp/{sessionKey}") {
                    handleMcpRequest(call, sessionKey = call.parameters["sessionKey"])
                }
            }
        }
        engine.start(wait = false)
        val actualPort = engine.engine.resolvedConnectors().first().port
        synchronized(lock) {
            server = engine
            boundPort = actualPort
        }
        return actualPort
    }

    fun endpointUrl(sessionKey: String?): String {
        val port = synchronized(lock) { boundPort }
        check(port > 0) { "AgoraLocalMcpServer is not started" }
        return if (sessionKey.isNullOrBlank()) {
            "http://127.0.0.1:$port/mcp"
        } else {
            "http://127.0.0.1:$port/mcp/$sessionKey"
        }
    }

    fun stop() {
        val toStop = synchronized(lock) {
            val current = server
            server = null
            boundPort = 0
            current
        }
        toStop?.stop(gracePeriodMillis = 250, timeoutMillis = 1000)
    }

    private suspend fun handleMcpRequest(call: ApplicationCall, sessionKey: String?) {
        val auth = call.request.headers[HttpHeaders.Authorization]
        val providedToken = auth?.removePrefix("Bearer ")?.takeIf { auth.startsWith("Bearer ") }
        val authenticatedBinding = AcpToolBridgeRegistry.resolveAuthenticated(
            sessionKey = sessionKey,
            providedBearerToken = providedToken,
            legacyServerToken = bearerToken,
        )
        val legacyAllowed = sessionKey == null && providedToken == bearerToken
        if (authenticatedBinding == null && !legacyAllowed) {
            call.respond(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
            return
        }

        val rawBody = runCatching { call.receiveText() }.getOrElse { "" }
        val req = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
        if (req == null) {
            call.respond(HttpStatusCode.BadRequest, """{"error":"invalid_json"}""")
            return
        }

        val method = req["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val id = req["id"]

        // MCP notifications carry no id (or start with notifications/) -> 202 Accepted
        if (id == null || method.startsWith("notifications/")) {
            call.respond(HttpStatusCode.Accepted)
            return
        }

        val responseObj = when (method) {
            "server/discover" -> jsonRpcResult(
                id,
                buildJsonObject {
                    put("name", "agora_tools")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                },
            )
            "initialize" -> jsonRpcResult(
                id,
                buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                    put(
                        "serverInfo",
                        buildJsonObject {
                            put("name", "agora-local-mcp")
                            put("version", "1.0.0")
                        },
                    )
                },
            )
            "tools/list" -> handleToolsList(id, authenticatedBinding)
            "tools/call" -> handleToolsCall(id, req["params"]?.jsonObject, authenticatedBinding)
            "ping" -> jsonRpcResult(id, buildJsonObject {})
            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }

        call.respondText(
            text = json.encodeToString(responseObj),
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.OK,
        )
    }

    private fun handleToolsList(id: JsonElement, binding: AcpToolBridgeBinding?): JsonObject {
        val defs = runCatching { binding?.definitions().orEmpty() }.getOrDefault(emptyList())
        val toolsArray = buildJsonArray {
            defs.forEach { def ->
                add(toolDefinitionToMcp(def))
            }
        }
        return jsonRpcResult(id, buildJsonObject { put("tools", toolsArray) })
    }

    private suspend fun handleToolsCall(
        id: JsonElement,
        params: JsonObject?,
        binding: AcpToolBridgeBinding?,
    ): JsonObject {
        val toolName = params?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (toolName.isBlank()) {
            return jsonRpcError(id, -32602, "Missing tool name")
        }
        if (binding == null) {
            return jsonRpcResult(
                id,
                buildJsonObject {
                    put("isError", true)
                    put(
                        "content",
                        buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", "No active Agora tool context available.")
                            })
                        },
                    )
                },
            )
        }

        val argsElement = params?.get("arguments")
        val argsJson = if (argsElement != null) json.encodeToString(argsElement) else "{}"
        val result = runCatching { binding.execute(toolName, argsJson) }.getOrElse { err ->
            return jsonRpcResult(
                id,
                buildJsonObject {
                    put("isError", true)
                    put(
                        "content",
                        buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", "Agora tool error ($toolName): ${err.message ?: err.javaClass.simpleName}")
                            })
                        },
                    )
                },
            )
        }

        val textPayload = result.text.ifBlank { result.displayText.orEmpty() }
        return jsonRpcResult(
            id,
            buildJsonObject {
                put("isError", result.isError)
                put(
                    "content",
                    buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", textPayload)
                        })
                    },
                )
            },
        )
    }

    private fun toolDefinitionToMcp(def: ToolDefinition): JsonObject {
        val inputSchema = def.function.parameters.schema ?: parametersToSchema(def.function.parameters)
        return buildJsonObject {
            put("name", def.function.name)
            put("description", def.function.description)
            put("inputSchema", inputSchema)
        }
    }

    private fun parametersToSchema(params: ToolParameters): JsonObject = buildJsonObject {
        put("type", params.type.ifBlank { "object" })
        put(
            "properties",
            buildJsonObject {
                params.properties.forEach { (k, prop) ->
                    put(k, propertyToSchema(prop))
                }
            },
        )
        if (params.required.isNotEmpty()) {
            put(
                "required",
                buildJsonArray {
                    params.required.forEach { add(JsonPrimitive(it)) }
                },
            )
        }
    }

    private fun propertyToSchema(prop: ToolProperty): JsonObject = buildJsonObject {
        put("type", prop.type.ifBlank { "string" })
        if (prop.description.isNotBlank()) put("description", prop.description)
        prop.items?.let { put("items", propertyToSchema(it)) }
        prop.properties?.let { nested ->
            put(
                "properties",
                buildJsonObject {
                    nested.forEach { (k, v) -> put(k, propertyToSchema(v)) }
                },
            )
        }
        prop.required?.takeIf { it.isNotEmpty() }?.let { req ->
            put("required", buildJsonArray { req.forEach { add(JsonPrimitive(it)) } })
        }
    }

    private fun jsonRpcResult(id: JsonElement, result: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun jsonRpcError(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
            },
        )
    }
}
