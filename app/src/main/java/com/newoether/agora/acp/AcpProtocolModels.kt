package com.newoether.agora.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class AcpMcpServerSpec(
    val name: String,
    val url: String,
    val bearerToken: String,
)

data class AcpModelInfo(
    val modelId: String,
    val name: String,
)

data class AcpPromptBlock(
    val type: String,
    val text: String? = null,
    val data: String? = null,
    val mimeType: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("type", type)
        if (text != null) put("text", text)
        if (data != null) put("data", data)
        if (mimeType != null) put("mimeType", mimeType)
    }
}

object AcpProtocolCodec {
    fun buildInitializeRequest(id: Long): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "initialize")
        put(
            "params",
            buildJsonObject {
                put("protocolVersion", 1)
                put("clientCapabilities", buildJsonObject {})
                put(
                    "clientInfo",
                    buildJsonObject {
                        put("name", "agora-acp")
                        put("version", "1.0.0")
                    },
                )
            },
        )
    }

    fun buildSessionNewRequest(
        id: Long,
        cwd: String,
        mcpServers: List<AcpMcpServerSpec>,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "session/new")
        put(
            "params",
            buildJsonObject {
                put("cwd", cwd)
                put(
                    "mcpServers",
                    buildJsonArray {
                        mcpServers.forEach { spec ->
                            add(buildJsonObject {
                                put("type", "http")
                                put("name", spec.name)
                                put("url", spec.url)
                                put(
                                    "headers",
                                    buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "Authorization")
                                            put("value", "Bearer ${spec.bearerToken}")
                                        })
                                    },
                                )
                            })
                        }
                    },
                )
            },
        )
    }

    fun buildSessionLoadRequest(
        id: Long,
        sessionId: String,
        cwd: String,
        mcpServers: List<AcpMcpServerSpec>,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "session/load")
        put(
            "params",
            buildJsonObject {
                put("sessionId", sessionId)
                put("cwd", cwd)
                put(
                    "mcpServers",
                    buildJsonArray {
                        mcpServers.forEach { spec ->
                            add(buildJsonObject {
                                put("type", "http")
                                put("name", spec.name)
                                put("url", spec.url)
                                put(
                                    "headers",
                                    buildJsonArray {
                                        add(buildJsonObject {
                                            put("name", "Authorization")
                                            put("value", "Bearer ${spec.bearerToken}")
                                        })
                                    },
                                )
                            })
                        }
                    },
                )
            },
        )
    }

    fun buildSetConfigOptionRequest(
        id: Long,
        sessionId: String,
        configId: String,
        value: String,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "session/set_config_option")
        put(
            "params",
            buildJsonObject {
                put("sessionId", sessionId)
                put("configId", configId)
                put("value", value)
            },
        )
    }

    fun buildPromptRequest(
        id: Long,
        sessionId: String,
        blocks: List<AcpPromptBlock>,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "session/prompt")
        put(
            "params",
            buildJsonObject {
                put("sessionId", sessionId)
                put("prompt", buildJsonArray { blocks.forEach { add(it.toJson()) } })
            },
        )
    }

    fun buildCancelNotification(sessionId: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "session/cancel")
        put("params", buildJsonObject { put("sessionId", sessionId) })
    }

    fun buildPermissionResponse(id: JsonElement, optionId: String?): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "result",
            buildJsonObject {
                put(
                    "outcome",
                    if (optionId != null) {
                        buildJsonObject {
                            put("outcome", "selected")
                            put("optionId", optionId)
                        }
                    } else {
                        buildJsonObject { put("outcome", "cancelled") }
                    },
                )
            },
        )
    }

    fun parseAvailableModels(sessionResult: JsonObject): List<AcpModelInfo> {
        val modelsObj = sessionResult["models"]?.jsonObject ?: return emptyList()
        val arr = modelsObj["availableModels"]?.jsonArray ?: return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val modelId = obj["modelId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: modelId
            AcpModelInfo(modelId = modelId, name = name)
        }
    }

    fun selectPermissionOptionId(options: JsonArray?, allow: Boolean): String? {
        if (options == null || options.isEmpty()) return null
        val preferredKinds = if (allow) {
            listOf("allow_once", "allow_always")
        } else {
            listOf("reject_once", "reject_always")
        }
        for (kind in preferredKinds) {
            val match = options.firstOrNull { elem ->
                (elem as? JsonObject)?.get("kind")?.jsonPrimitive?.contentOrNull == kind
            } as? JsonObject
            val id = match?.get("optionId")?.jsonPrimitive?.contentOrNull
            if (id != null) return id
        }
        return (options.firstOrNull() as? JsonObject)?.get("optionId")?.jsonPrimitive?.contentOrNull
    }

    fun parseUsageTokens(result: JsonObject): Pair<Int, Int>? {
        val usage = result["usage"]?.jsonObject ?: return null
        val total = usage["totalTokens"]?.jsonPrimitive?.intOrNull ?: return null
        val thought = usage["thoughtTokens"]?.jsonPrimitive?.intOrNull ?: 0
        return total to thought
    }
}
