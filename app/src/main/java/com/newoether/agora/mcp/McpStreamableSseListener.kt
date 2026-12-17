package com.newoether.agora.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Maintains the Streamable HTTP GET SSE notification stream for server-pushed JSON-RPC
 * notifications (such as `notifications/resources/updated`) without polling.
 */
internal class McpStreamableSseListener(
    private val endpoint: HttpUrl,
    private val headers: Map<String, String>,
    private val httpClient: OkHttpClient,
    private val json: Json,
    private val sessionIdProvider: () -> String?,
    private val protocolVersionProvider: () -> String,
    private val onNotification: (method: String, params: JsonObject?) -> Unit,
    private val onSessionExpired: () -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streamClient: OkHttpClient = httpClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var job: Job? = null

    @Volatile
    private var closed = false

    fun startOrRestart() {
        if (closed) return
        stopStreamOnly()
        val sessionId = sessionIdProvider() ?: return
        job = scope.launch {
            var backoffMs = 1_000L
            while (isActive && !closed) {
                val currentSession = sessionIdProvider()
                if (currentSession.isNullOrBlank() || currentSession != sessionId) return@launch
                try {
                    val request = Request.Builder()
                        .url(endpoint)
                        .header("Accept", "text/event-stream")
                        .header("Cache-Control", "no-cache")
                        .header("MCP-Protocol-Version", protocolVersionProvider())
                        .header("Mcp-Session-Id", currentSession)
                        .apply { headers.forEach { (k, v) -> header(k, v) } }
                        .get()
                        .build()
                    val call = streamClient.newCall(request)
                    activeCall = call
                    call.execute().use { response ->
                        when {
                            response.code == 405 -> return@launch // Server does not support GET SSE stream.
                            response.code == 404 || response.code == 410 -> {
                                onSessionExpired()
                                return@launch
                            }
                            !response.isSuccessful -> throw IOException("SSE stream HTTP ${response.code}")
                            else -> {
                                backoffMs = 1_000L
                                val body = response.body ?: return@use
                                readSseNotificationLoop(body.source())
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (closed || !isActive) return@launch
                } finally {
                    activeCall = null
                }
                if (closed || !isActive) return@launch
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
            }
        }
    }

    private fun readSseNotificationLoop(source: BufferedSource) {
        val dataLines = mutableListOf<String>()
        fun flushEvent() {
            if (dataLines.isEmpty()) return
            val payload = dataLines.joinToString("\n").trim()
            dataLines.clear()
            if (payload.isBlank()) return
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
            dispatchJsonRpcNotification(obj, onNotification)
        }
        while (!closed) {
            val line = source.readUtf8Line() ?: break
            when {
                line.isEmpty() -> flushEvent()
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> dataLines += line.removePrefix("data:").trimStart()
            }
        }
        flushEvent()
    }

    fun stopStreamOnly() {
        activeCall?.cancel()
        activeCall = null
        job?.cancel()
        job = null
    }

    override fun close() {
        closed = true
        stopStreamOnly()
        scope.cancel()
    }
}

internal fun dispatchJsonRpcNotification(
    envelope: JsonObject,
    onNotification: (method: String, params: JsonObject?) -> Unit,
) {
    if ("id" in envelope) return
    val method = (envelope["method"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return
    val params = runCatching { envelope["params"]?.jsonObject }.getOrNull()
    onNotification(method, params)
}
