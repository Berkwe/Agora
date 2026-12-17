package com.newoether.agora.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages push-based MCP resource subscriptions (`resources/subscribe` +
 * `notifications/resources/updated` -> `resources/read`) with zero polling.
 *
 * Guarantees:
 * - Initial read establishes baseline state and is NEVER emitted as an event.
 * - Identical subsequent payloads (same content fingerprint) are filtered out.
 * - On session refresh / reconnect, all active URIs for that server are automatically resubscribed.
 * - In-app notifications, Android system notifications, and automatic agent turns are independently
 *   controlled per subscription, with automatic agent turns disabled by default.
 */
class McpResourceSubscriptionManager(
    private val scope: CoroutineScope,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onSystemNotify: (McpResourceEvent) -> Unit = {},
    @Volatile var onAutoAgentTurn: suspend (McpResourceEvent) -> Unit = {},
) {
    private data class SubKey(val serverId: String, val uri: String)

    private data class TrackedState(
        val fingerprint: String,
        val text: String,
    )

    internal data class AttachedServer(
        val serverId: String,
        val serverName: String,
        val client: McpProtocolClient,
    )

    private val mutex = Mutex()
    private val servers = ConcurrentHashMap<String, AttachedServer>()
    private val configs = ConcurrentHashMap<SubKey, McpResourceSubscriptionConfig>()
    private val baselines = ConcurrentHashMap<SubKey, TrackedState>()

    private val _events = MutableSharedFlow<McpResourceEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<McpResourceEvent> = _events.asSharedFlow()

    private val _latestBanner = MutableStateFlow<McpResourceEvent?>(null)
    val latestBanner: StateFlow<McpResourceEvent?> = _latestBanner.asStateFlow()

    fun dismissBanner() {
        _latestBanner.value = null
    }

    internal fun attachServer(serverId: String, serverName: String, client: McpProtocolClient) {
        servers[serverId] = AttachedServer(serverId, serverName, client)
        runCatching {
            client.onResourceUpdated = { uri ->
                scope.launch(workDispatcher) {
                    handleResourceUpdated(serverId, uri)
                }
            }
            client.onSessionRefreshed = {
                scope.launch(workDispatcher) {
                    resubscribeAllForServer(serverId)
                }
            }
        }
        scope.launch(workDispatcher) {
            resubscribeAllForServer(serverId)
        }
    }

    internal fun detachServer(serverId: String) {
        servers.remove(serverId)?.client?.let { client ->
            runCatching {
                client.onResourceUpdated = null
                client.onSessionRefreshed = null
            }
        }
    }

    /** Reconciles persisted subscription configs against live servers without polling. */
    suspend fun syncSubscriptions(desired: List<McpResourceSubscriptionConfig>) = mutex.withLock {
        val nextMap = desired
            .filter { it.enabled && it.uri.isNotBlank() }
            .associateBy { SubKey(it.serverId, it.uri.trim()) }
        val removed = configs.keys - nextMap.keys
        val added = nextMap.keys - configs.keys

        removed.forEach { key ->
            configs.remove(key)
            baselines.remove(key)
            servers[key.serverId]?.let { attached ->
                runCatching { attached.client.unsubscribeResource(key.uri) }
            }
        }
        nextMap.forEach { (key, cfg) -> configs[key] = cfg }
        added.forEach { key ->
            subscribeAndBaselineLocked(key)
        }
    }

    /** Subscribes to a single URI immediately (convenient for tests and direct callers). */
    suspend fun subscribe(config: McpResourceSubscriptionConfig) = mutex.withLock {
        val key = SubKey(config.serverId, config.uri.trim())
        configs[key] = config.copy(uri = key.uri)
        if (config.enabled) {
            subscribeAndBaselineLocked(key)
        }
    }

    /** Called automatically when an MCP session refreshes or reconnects. */
    suspend fun resubscribeAllForServer(serverId: String) = mutex.withLock {
        val serverKeys = configs.keys.filter { it.serverId == serverId }
        if (serverKeys.isEmpty()) return@withLock
        serverKeys.forEach { key ->
            subscribeAndBaselineLocked(key)
        }
    }

    private suspend fun subscribeAndBaselineLocked(key: SubKey) {
        val attached = servers[key.serverId] ?: return
        try {
            attached.client.subscribeResource(key.uri)
            attached.client.startNotificationStream()
            // Establish initial baseline without emitting an event. If a baseline already exists
            // (e.g. after session refresh), keep it unless absent so genuine changes aren't lost
            // while identical state stays suppressed.
            if (!baselines.containsKey(key)) {
                val initial = attached.client.readResource(key.uri)
                baselines[key] = TrackedState(
                    fingerprint = initial.contentFingerprint(),
                    text = initial.text.orEmpty(),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Connection retry / session refresh will re-invoke resubscribeAllForServer.
        }
    }

    /**
     * Handles an incoming `notifications/resources/updated` push notification for [uri] on [serverId].
     * Re-reads the resource, deduplicates identical payloads, and emits an [McpResourceEvent] on change.
     */
    suspend fun handleResourceUpdated(serverId: String, uri: String): McpResourceEvent? = mutex.withLock {
        val key = SubKey(serverId, uri.trim())
        val cfg = configs[key]?.takeIf { it.enabled } ?: return@withLock null
        val attached = servers[serverId] ?: return@withLock null
        val content = try {
            attached.client.readResource(key.uri)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withLock null
        }
        val nextFingerprint = content.contentFingerprint()
        val nextText = content.text.orEmpty()
        val previous = baselines[key]
        if (previous == null) {
            // First observation establishes baseline; never treat initial read as an event.
            baselines[key] = TrackedState(nextFingerprint, nextText)
            return@withLock null
        }
        if (previous.fingerprint == nextFingerprint) {
            // Filter duplicate / unchanged notifications.
            return@withLock null
        }
        baselines[key] = TrackedState(nextFingerprint, nextText)
        val event = McpResourceEvent(
            serverId = serverId,
            serverName = attached.serverName,
            uri = key.uri,
            contentText = nextText,
            previousText = previous.text,
            timestampMs = clock(),
            inAppNotification = cfg.inAppNotification,
            systemNotification = cfg.systemNotification,
            autoAgentTurn = cfg.autoAgentTurn,
            targetConversationId = cfg.targetConversationId,
        )
        if (cfg.inAppNotification) {
            _latestBanner.value = event
            _events.tryEmit(event)
        }
        if (cfg.systemNotification) {
            runCatching { onSystemNotify(event) }
        }
        if (cfg.autoAgentTurn) {
            scope.launch(workDispatcher) {
                runCatching { onAutoAgentTurn(event) }
            }
        }
        event
    }
}
