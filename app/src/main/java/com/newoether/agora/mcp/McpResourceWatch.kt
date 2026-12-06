package com.newoether.agora.mcp

import com.newoether.agora.util.NetworkHttpException
import com.newoether.agora.util.NetworkRetryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val RESOURCE_DEBOUNCE_MS = 750L
internal const val MCP_DISCONNECT_STABILITY_MS = 3_000L
private const val FIRST_RECONNECT_MS = 1_000L
private const val MAX_RECONNECT_MS = 60_000L
private const val STABLE_STREAM_NS = 30_000_000_000L

internal enum class McpResourceEvent { CHANGED, CONNECTED, DISCONNECTED }

internal enum class McpWatchPhase { IDLE, DISCOVERING, CONNECTING, LIVE, RETRYING, STOPPING, UNSUPPORTED, ERROR }

/** Holds only fingerprints, never payloads. An attempt starts with a silent baseline. */
internal class McpResourceBaseline {
    private val current = mutableMapOf<String, List<Byte>>()

    fun record(uri: String, value: List<Byte>): Boolean =
        current.put(uri, value)?.let { it != value } ?: false
}

internal suspend fun watchMcpResources(
    protocol: McpResourceProtocol,
    uris: Set<String>,
    mapping: McpStatusMapping? = null,
    isCurrent: () -> Boolean,
    onPhase: (McpWatchPhase) -> Unit,
    onChanged: (McpResourceEvent) -> Unit,
) {
    require(uris.size in 1..MAX_MCP_WATCHED_RESOURCES && uris.all(::isWatchableResourceUri))
    require(mapping == null || mapping.valid)
    var generation: Long? = null
    val subscribed = mutableSetOf<String>()
    var retryMillis = FIRST_RECONNECT_MS
    try {
        while (currentCoroutineContext().isActive && isCurrent()) {
            var liveAt: Long? = null
            try {
                onPhase(McpWatchPhase.CONNECTING)
                val activeGeneration = protocol.prepare()
                if (generation != activeGeneration) subscribed.clear()
                generation = activeGeneration
                for (uri in uris) {
                    // Mark even an uncertain subscribe so final cleanup can undo it.
                    subscribed += uri
                    protocol.subscribe(activeGeneration, uri)
                }
                coroutineScope {
                    val opened = CompletableDeferred<Unit>()
                    val pendingLock = Any()
                    val pending = mutableSetOf<String>()
                    val wake = Channel<Unit>(Channel.CONFLATED)
                    val streamJob = launch {
                        protocol.stream(activeGeneration, { opened.complete(Unit) }) { uri ->
                            if (uri in uris) {
                                synchronized(pendingLock) { pending += uri }
                                wake.trySend(Unit)
                            }
                        }
                    }
                    try {
                        opened.await()
                        val baseline = McpResourceBaseline()
                        val status = mutableMapOf<String, McpMappedStatus>()
                        val pendingDisconnect = java.util.concurrent.ConcurrentHashMap<String, Job>()
                        val statusMutex = kotlinx.coroutines.sync.Mutex()
                        for (uri in uris) {
                            if (mapping == null) baseline.record(uri, protocol.fingerprint(activeGeneration, uri))
                            else protocol.status(activeGeneration, uri, mapping)?.let { status[uri] = it }
                        }
                        liveAt = System.nanoTime()
                        onPhase(McpWatchPhase.LIVE)
                        try {
                            while (isCurrent()) {
                                wake.receive()
                                // A bounded sliding quiet window absorbs duplicate bursts.
                                repeatDebounce(wake)
                                val dirty = synchronized(pendingLock) { pending.toList().also { pending.clear() } }
                                var changed = false
                                for (uri in dirty) {
                                    if (mapping == null) {
                                        if (baseline.record(uri, protocol.fingerprint(activeGeneration, uri))) changed = true
                                    } else statusMutex.withLock {
                                        val next = protocol.status(activeGeneration, uri, mapping)
                                        if (next != McpMappedStatus.DISCONNECTED) pendingDisconnect.remove(uri)?.cancel()
                                        if (next == null) return@withLock
                                        val previous = status[uri]
                                        when {
                                            previous == null -> status[uri] = next
                                            previous == next -> Unit
                                            next == McpMappedStatus.CONNECTED -> {
                                                status[uri] = next
                                                if (isCurrent()) onChanged(McpResourceEvent.CONNECTED)
                                            }
                                            pendingDisconnect[uri] == null -> {
                                                pendingDisconnect[uri] = launch {
                                                    delay(MCP_DISCONNECT_STABILITY_MS)
                                                    statusMutex.withLock confirm@{
                                                        pendingDisconnect.remove(uri)
                                                        if (!isCurrent()) return@confirm
                                                        // One event-triggered confirmation, not a periodic read.
                                                        if (protocol.status(activeGeneration, uri, mapping) == next) {
                                                            status[uri] = next
                                                            currentCoroutineContext().ensureActive()
                                                            if (isCurrent()) onChanged(McpResourceEvent.DISCONNECTED)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                currentCoroutineContext().ensureActive()
                                if (changed && isCurrent()) onChanged(McpResourceEvent.CHANGED)
                            }
                        } finally {
                            pendingDisconnect.values.forEach(Job::cancel)
                        }
                    } finally {
                        streamJob.cancel()
                        wake.cancel()
                    }
                }
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val status = (error as? NetworkHttpException)?.statusCode
                when {
                    error is McpResourceUnsupportedException || status == 405 || status == 501 -> {
                        onPhase(McpWatchPhase.UNSUPPORTED)
                        return
                    }
                    error !is McpSessionExpiredException && status != 409 &&
                        status !in NetworkRetryPolicy.HTTP_CODES && !NetworkRetryPolicy.isTransient(error) -> {
                        onPhase(McpWatchPhase.ERROR)
                        return
                    }
                }
                if (liveAt?.let { System.nanoTime() - it >= STABLE_STREAM_NS } == true) {
                    retryMillis = FIRST_RECONNECT_MS
                }
                val hint = NetworkRetryPolicy.retryAfterMillis((error as? NetworkHttpException)?.retryAfter) ?: 0L
                onPhase(McpWatchPhase.RETRYING)
                delay(maxOf(hint, retryMillis).coerceAtMost(MAX_RECONNECT_MS))
                retryMillis = (retryMillis * 2).coerceAtMost(MAX_RECONNECT_MS)
            }
        }
    } finally {
        val lastGeneration = generation
        if (lastGeneration != null && subscribed.isNotEmpty() && isCurrent()) {
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000) {
                    for (uri in subscribed) {
                        if (!isCurrent()) break
                        try {
                            protocol.unsubscribe(lastGeneration, uri)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Local disconnect is final even if the old endpoint is unavailable.
                        }
                    }
                }
            }
        }
    }
}

private suspend fun repeatDebounce(wake: Channel<Unit>) {
    repeat(4) {
        if (withTimeoutOrNull(RESOURCE_DEBOUNCE_MS) { wake.receive() } == null) return
    }
    delay(RESOURCE_DEBOUNCE_MS)
}
