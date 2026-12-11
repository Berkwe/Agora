package com.newoether.agora.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Bidirectional ACP v1 JSON-RPC 2.0 WebSocket client talking to `agy-acp-bridge.py`.
 */
class AcpClient(
    private val wsUrl: String,
    private val bearerToken: String = "",
    private val onServerRequest: suspend (id: JsonElement, method: String, params: JsonObject?) -> JsonObject? = { _, _, _ -> null },
    private val onNotification: suspend (method: String, params: JsonObject?) -> Unit = { _, _ -> },
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
) : Closeable {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idCounter = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val inbound = Channel<String>(capacity = Channel.UNLIMITED)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var closed = false

    suspend fun connect(timeoutMs: Long = 15_000L) {
        val opened = CompletableDeferred<Unit>()
        val reqBuilder = Request.Builder().url(normalizeWsUrl(wsUrl))
        if (bearerToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${bearerToken.trim()}")
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                this@AcpClient.webSocket = webSocket
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                inbound.trySend(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = response?.let { "HTTP ${it.code}: ${it.message}" } ?: (t.message ?: "WebSocket failure")
                val err = IOException("ACP bridge connection failed ($detail)", t)
                if (!opened.isCompleted) opened.completeExceptionally(err)
                failAllPending(err)
                inbound.close(err)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val err = IOException("ACP bridge closed ($code: $reason)")
                if (!opened.isCompleted) opened.completeExceptionally(err)
                failAllPending(err)
                inbound.close()
            }
        }

        httpClient.newWebSocket(reqBuilder.build(), listener)
        withTimeout(timeoutMs) { opened.await() }

        scope.launch {
            for (raw in inbound) {
                handleInboundMessage(raw)
            }
        }
    }

    suspend fun sendRequest(
        buildPayload: (id: Long) -> JsonObject,
        timeoutMs: Long = 300_000L,
    ): JsonObject {
        val ws = webSocket ?: throw IOException("ACP WebSocket is not connected")
        val id = idCounter.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val payload = buildPayload(id)
        val ok = ws.send(json.encodeToString(payload))
        if (!ok) {
            pending.remove(id)
            throw IOException("Failed to enqueue ACP JSON-RPC request")
        }
        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    fun sendNotification(payload: JsonObject) {
        val ws = webSocket ?: return
        ws.send(json.encodeToString(payload))
    }

    private suspend fun handleInboundMessage(raw: String) {
        val msg = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val method = msg["method"]?.jsonPrimitive?.contentOrNull
        val idElem = msg["id"]

        // Response to one of our outbound requests
        if (method == null && idElem != null) {
            val id = idElem.jsonPrimitive.longOrNull ?: return
            pending.remove(id)?.complete(msg)
            return
        }

        // Agent-to-client request (expects a JSON-RPC response)
        if (method != null && idElem != null) {
            scope.launch {
                val reply = runCatching {
                    onServerRequest(idElem, method, msg["params"] as? JsonObject)
                }.getOrNull()
                if (reply != null && !closed) {
                    webSocket?.send(json.encodeToString(reply))
                }
            }
            return
        }

        // Notification (session/update, etc.)
        if (method != null) {
            runCatching { onNotification(method, msg["params"] as? JsonObject) }
        }
    }

    private fun failAllPending(error: Throwable) {
        pending.keys.toList().forEach { id ->
            pending.remove(id)?.completeExceptionally(error)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        failAllPending(IOException("ACP client closed"))
        inbound.close()
        webSocket?.close(1000, "done")
        webSocket = null
        scope.cancel()
    }

    companion object {
        fun normalizeWsUrl(raw: String): String {
            val trimmed = raw.trim().ifBlank { "ws://127.0.0.1:8765" }
            return when {
                trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
                trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
                trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.removePrefix("https://")
                trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.removePrefix("http://")
                else -> "ws://$trimmed"
            }
        }

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
