package com.newoether.agora.mcp

import com.newoether.agora.util.NetworkHttpException
import java.io.EOFException
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Response
import okio.BufferedSource

internal interface McpResourceEventTransport {
    suspend fun streamResourceEvents(generation: Long, onOpen: () -> Unit, onUpdated: (String) -> Unit)
}

private const val MAX_RESOURCE_RESPONSE_BYTES = 256 * 1024L
private const val MAX_SSE_EVENT_BYTES = 32 * 1024L

/** Keep cancellation attached to the socket after headers arrive, including an idle SSE body. */
internal suspend fun <T> Call.runResourceCall(read: (Response) -> T): T = coroutineScope {
    suspendCancellableCoroutine { continuation ->
        val worker = launch(Dispatchers.IO) {
            try {
                continuation.resumeWith(Result.success(execute().use(read)))
            } catch (error: CancellationException) {
                continuation.cancel(error)
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            }
        }
        continuation.invokeOnCancellation {
            cancel()
            worker.cancel()
        }
    }
}

internal fun resourceHttpException(response: Response) =
    NetworkHttpException(response.code, response.header("Retry-After"), "MCP resource HTTP ${response.code}")

internal fun readBoundedResourceJson(source: BufferedSource, json: Json): JsonObject {
    if (source.request(MAX_RESOURCE_RESPONSE_BYTES + 1)) throw IOException("MCP resource response too large")
    return parseResourceObject(source.readUtf8(), json) ?: throw IOException("Invalid MCP resource response")
}

internal fun readResourceSseResponse(source: BufferedSource, json: Json, id: JsonElement?): JsonObject {
    var result: JsonObject? = null
    readBoundedResourceSse(source, MAX_RESOURCE_RESPONSE_BYTES) { event ->
        result = parseResourceObject(event.data, json)?.takeIf {
            id != null && it["id"] == id && ("result" in it || "error" in it)
        }
        result != null
    }
    return result ?: throw EOFException("Missing MCP resource response")
}

internal suspend fun Call.readResourceEvents(json: Json, onOpen: () -> Unit, onUpdated: (String) -> Unit): Unit =
    runResourceCall<Unit> { response ->
        if ((response.code == 404 || response.code == 410) && request().header("Mcp-Session-Id") != null) {
            throw McpSessionExpiredException()
        }
        if (!response.isSuccessful) throw resourceHttpException(response)
        val mediaType = response.body?.contentType()
        if (mediaType?.type != "text" || mediaType.subtype != "event-stream") {
            throw McpResourceUnsupportedException()
        }
        val source = response.body?.source() ?: throw IOException("Empty MCP resource stream")
        onOpen()
        readBoundedResourceSse(source, MAX_SSE_EVENT_BYTES) { event ->
            if (event.event == "message") {
                parseResourceObject(event.data, json)?.let(::resourceUpdateUri)?.let(onUpdated)
            }
            false
        }
        throw EOFException("MCP resource stream ended")
    }

private fun parseResourceObject(text: String, json: Json): JsonObject? =
    try { json.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }

private inline fun readBoundedResourceSse(
    source: BufferedSource,
    maxBytes: Long,
    consume: (McpSseEvent) -> Boolean,
) {
    val parser = McpSseEventParser()
    var remaining = maxBytes
    while (!source.exhausted()) {
        if (remaining <= 0) throw IOException("Oversized MCP SSE event")
        val newline = source.indexOf('\n'.code.toByte(), 0, remaining)
        if (newline < 0) throw IOException("Incomplete or oversized MCP SSE event")
        val line = source.readUtf8LineStrict(newline)
        if (line.isEmpty()) remaining = maxBytes
        else if (!line.startsWith(':')) remaining -= newline + 1
        if (parser.accept(line)?.let(consume) == true) return
    }
}
