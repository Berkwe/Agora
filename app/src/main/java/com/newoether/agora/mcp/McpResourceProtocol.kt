package com.newoether.agora.mcp

import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class McpResourceUnsupportedException : IOException("MCP resource subscriptions are unsupported")

internal const val MAX_MCP_WATCHED_RESOURCES = 8
private const val MAX_RESOURCE_URI_CHARS = 2_048
private const val MAX_RESOURCES = 256
private const val MAX_PAGES = 16

internal data class McpDiscoveredResource(val uri: String, val name: String)

internal class McpResourceProtocol(
    val prepare: suspend () -> Long,
    private val request: suspend (Long, String, JsonObject) -> JsonObject,
    val stream: suspend (Long, () -> Unit, (String) -> Unit) -> Unit,
) {
    suspend fun discover(): List<McpDiscoveredResource> {
        val generation = prepare()
        val resources = linkedMapOf<String, McpDiscoveredResource>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val result = request(generation, "resources/list", buildJsonObject {
                cursor?.let { put("cursor", it) }
            })
            val page = result["resources"] as? JsonArray ?: throw IOException("Missing MCP resource list")
            for (element in page) {
                val resource = element as? JsonObject ?: continue
                val uri = resource.resourceString("uri")?.takeIf(::isWatchableResourceUri) ?: continue
                val name = resource.resourceString("name").orEmpty().safeResourceLabel()
                resources.putIfAbsent(uri, McpDiscoveredResource(uri, name))
                if (resources.size >= MAX_RESOURCES) return resources.values.toList()
            }
            cursor = result.resourceString("nextCursor")?.takeIf(String::isNotEmpty)
            val next = cursor ?: return resources.values.toList()
            if (next.length > MAX_RESOURCE_URI_CHARS || !seenCursors.add(next)) {
                throw IOException("Invalid MCP resource cursor")
            }
        }
        return resources.values.toList()
    }

    suspend fun subscribe(generation: Long, uri: String) {
        request(generation, "resources/subscribe", uriParams(uri))
    }

    suspend fun unsubscribe(generation: Long, uri: String) {
        request(generation, "resources/unsubscribe", uriParams(uri))
    }

    suspend fun fingerprint(generation: Long, uri: String): List<Byte> {
        val result = request(generation, "resources/read", uriParams(uri))
        return resourceFingerprint(result, uri)
    }

    suspend fun status(generation: Long, uri: String, mapping: McpStatusMapping): McpMappedStatus? =
        mapping.read(request(generation, "resources/read", uriParams(uri)), uri)

    private fun uriParams(uri: String) = buildJsonObject { put("uri", uri) }
}

internal fun resourceUpdateUri(envelope: JsonObject): String? {
    if (envelope.resourceString("jsonrpc") != "2.0" || "id" in envelope ||
        "result" in envelope || "error" in envelope ||
        envelope.resourceString("method") != "notifications/resources/updated"
    ) return null
    return (envelope["params"] as? JsonObject)?.resourceString("uri")?.takeIf(::isWatchableResourceUri)
}

internal fun isWatchableResourceUri(uri: String): Boolean =
    uri.length in 1..MAX_RESOURCE_URI_CHARS && uri.none { it.isISOControl() || it.isWhitespace() } &&
        runCatching { java.net.URI(uri).isAbsolute }.getOrDefault(false)

// Strip control and invisible formatting characters from labels shown only in the resource picker.
internal fun String.safeResourceUriLabel(): String {
    val uri = java.net.URI(this)
    // Opaque parts and HTTP path/query/fragment may carry server-generated tokens.
    return if (uri.host != null && uri.rawUserInfo == null &&
        uri.scheme.lowercase() !in setOf("http", "https") && uri.rawPath.isNullOrEmpty()
    ) "${uri.scheme}://${uri.host}".safeResourceLabel() else uri.scheme.safeResourceLabel() + ":…"
}

internal fun String.safeResourceLabel(): String = take(120)
    .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim()

internal fun resourceFingerprint(result: JsonObject, uri: String): List<Byte> {
    val contents = result["contents"] as? JsonArray ?: throw IOException("Missing MCP resource contents")
    val exact = contents.mapNotNull { element ->
        (element as? JsonObject)?.takeIf { it.resourceString("uri") == uri }?.let { item ->
            buildJsonObject {
                item.resourceString("mimeType")?.let { put("mimeType", it) }
                val text = item.resourceString("text")
                val blob = item.resourceString("blob")
                if ((text == null) == (blob == null)) throw IOException("Invalid MCP resource contents")
                if (text != null) put("text", text)
                if (blob != null) put("blob", blob)
            }.toString()
        }
    }
    if (exact.isEmpty()) throw IOException("MCP resource read returned no matching contents")
    val snapshot = buildJsonArray { exact.sorted().forEach { add(JsonPrimitive(it)) } }
    return MessageDigest.getInstance("SHA-256").digest(snapshot.toString().toByteArray(Charsets.UTF_8)).toList()
}

internal fun JsonObject.resourceString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal enum class McpMappedStatus { CONNECTED, DISCONNECTED }

internal data class McpStatusMapping(
    val field: String = "",
    val connected: String = "",
    val disconnected: String = "",
) {
    val valid: Boolean get() = listOf(this.field, connected, disconnected).all { value ->
        value.isNotBlank() && value.length <= 120 && value.none(Char::isISOControl)
    } && connected != disconnected

    fun read(result: JsonObject, uri: String): McpMappedStatus? {
        if (!valid) return null
        val contents = result["contents"] as? JsonArray ?: return null
        val matches = contents.filterIsInstance<JsonObject>().filter { it.resourceString("uri") == uri }
        val values = matches.map { item ->
            val text = item.resourceString("text") ?: return null
            val document = try { Json.parseToJsonElement(text) as? JsonObject }
                catch (_: IllegalArgumentException) { null }
            (document?.get(field) as? JsonPrimitive)?.takeUnless { it === JsonNull }?.content
        }.distinct()
        return when (values.singleOrNull()) {
            connected -> McpMappedStatus.CONNECTED
            disconnected -> McpMappedStatus.DISCONNECTED
            else -> null
        }
    }
}
