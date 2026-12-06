package com.newoether.agora.mcp

import android.content.Context
import com.newoether.agora.data.McpServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal enum class McpResourceDelivery { OFF, IN_APP, ANDROID }

internal data class McpWatchSnapshot(
    val phase: McpWatchPhase = McpWatchPhase.IDLE,
    val resources: List<McpDiscoveredResource> = emptyList(),
    val discovered: Boolean = false,
    val mapping: McpStatusMapping? = null,
    val selected: Set<String> = emptySet(),
    val delivery: McpResourceDelivery = McpResourceDelivery.OFF,
)

/** Attached to registry runtimes; never initializes an independent client or grants tool access. */
internal class McpResourceSubscriptions(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val currentClient: (McpServerConfig) -> McpProtocolClient?,
) {
    private class Entry(val config: McpServerConfig, val client: McpProtocolClient, var snapshot: McpWatchSnapshot) {
        var job: Job? = null
    }

    private val preferences = McpResourcePreferences(context)
    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private val _snapshots = MutableStateFlow<Map<String, McpWatchSnapshot>>(emptyMap())
    val snapshots = _snapshots.asStateFlow()
    private val _inApp = MutableSharedFlow<McpResourceNotice>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val inApp = _inApp.asSharedFlow()

    fun discover(config: McpServerConfig) {
        launch(config, McpWatchPhase.DISCOVERING) { entry ->
            val resources = entry.client.resources.discover()
            update(entry) { it.copy(
                resources = resources,
                discovered = true,
                selected = preferences.selected(config, resources),
            ) }
        }
    }

    fun setDelivery(config: McpServerConfig, delivery: McpResourceDelivery) = synchronized(lock) {
        val entry = getCurrent(config) ?: return@synchronized
        if (entry.snapshot.delivery == delivery) return@synchronized
        if (entry.job != null && entry.snapshot.phase != McpWatchPhase.DISCOVERING && delivery == McpResourceDelivery.OFF) {
            stop(entry)
        }
        publish(entry, entry.snapshot.copy(delivery = delivery))
        preferences.save(config, entry.snapshot)
    }

    fun toggle(config: McpServerConfig, uri: String) = synchronized(lock) {
        val entry = getCurrent(config) ?: return@synchronized
        val state = entry.snapshot
        if (entry.job != null || state.resources.none { it.uri == uri }) return@synchronized
        val selection = when {
            uri in state.selected -> state.selected - uri
            state.selected.size < MAX_MCP_WATCHED_RESOURCES -> state.selected + uri
            else -> return@synchronized
        }
        publish(entry, state.copy(selected = selection))
        preferences.save(config, entry.snapshot, saveSelection = true)
    }

    fun setMapping(config: McpServerConfig, mapping: McpStatusMapping?) = synchronized(lock) {
        val entry = getCurrent(config) ?: return@synchronized
        if (entry.job == null) {
            publish(entry, entry.snapshot.copy(mapping = mapping))
            preferences.save(config, entry.snapshot)
        }
    }

    fun connect(config: McpServerConfig) {
        launch(config, McpWatchPhase.CONNECTING, allowed = {
            it.selected.isNotEmpty() && it.delivery != McpResourceDelivery.OFF && it.mapping?.valid != false
        }) { entry ->
            val (uris, mapping) = synchronized(lock) { entry.snapshot.selected to entry.snapshot.mapping }
            watchMcpResources(
                protocol = entry.client.resources,
                uris = uris,
                mapping = mapping,
                isCurrent = { currentClient(config) === entry.client },
                onPhase = { phase -> update(entry) { it.copy(phase = phase) } },
                onChanged = { notifyChanged(entry, it) },
            )
        }
    }

    fun disconnect(config: McpServerConfig) = synchronized(lock) {
        entries[config.id]?.takeIf { it.config == config }?.let(::stop)
    }

    fun retire(client: McpProtocolClient) = synchronized(lock) {
        val retired = entries.values.filter { it.client === client }
        for (entry in retired) {
            entries.remove(entry.config.id)
            _snapshots.value -= entry.config.id
            entry.job?.cancel()
        }
    }

    private fun launch(
        config: McpServerConfig,
        phase: McpWatchPhase,
        allowed: (McpWatchSnapshot) -> Boolean = { true },
        run: suspend (Entry) -> Unit,
    ) {
        val job = synchronized(lock) {
            val entry = getCurrent(config) ?: return
            if (entry.job != null || !allowed(entry.snapshot)) return
            val task = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                try {
                    yield()
                    if (currentClient(config) === entry.client) run(entry)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: McpResourceUnsupportedException) {
                    update(entry) { it.copy(phase = McpWatchPhase.UNSUPPORTED) }
                } catch (_: Exception) {
                    update(entry) { it.copy(phase = McpWatchPhase.ERROR) }
                }
            }
            entry.job = task
            publish(entry, entry.snapshot.copy(phase = phase))
            task.invokeOnCompletion {
                synchronized(lock) {
                    if (entries[config.id] === entry && entry.job === task) {
                        entry.job = null
                        val end = entry.snapshot.phase.takeIf {
                            it == McpWatchPhase.ERROR || it == McpWatchPhase.UNSUPPORTED
                        } ?: McpWatchPhase.IDLE
                        publish(entry, entry.snapshot.copy(phase = end))
                    }
                }
            }
            task
        }
        job.start()
    }

    private fun stop(entry: Entry) {
        val job = entry.job ?: return
        publish(entry, entry.snapshot.copy(phase = McpWatchPhase.STOPPING))
        job.cancel()
    }

    private fun getCurrent(config: McpServerConfig): Entry? {
        val client = currentClient(config) ?: return null
        return entries[config.id]?.takeIf { it.client === client }
            ?: Entry(config, client, preferences.restore(config)).also { entries[config.id] = it }
    }

    private fun update(entry: Entry, transform: (McpWatchSnapshot) -> McpWatchSnapshot) = synchronized(lock) {
        if (entries[entry.config.id] === entry && entry.snapshot.phase != McpWatchPhase.STOPPING &&
            currentClient(entry.config) === entry.client
        ) publish(entry, transform(entry.snapshot))
    }

    private fun publish(entry: Entry, value: McpWatchSnapshot) {
        entry.snapshot = value
        _snapshots.value += entry.config.id to value
    }

    private fun notifyChanged(entry: Entry, event: McpResourceEvent) = synchronized(lock) {
        if (entries[entry.config.id] !== entry || entry.snapshot.phase != McpWatchPhase.LIVE ||
            currentClient(entry.config) !== entry.client
        ) return@synchronized
        val notice = McpResourceNotice(entry.config.name.safeResourceLabel(), event)
        when (entry.snapshot.delivery) {
            McpResourceDelivery.OFF -> Unit
            McpResourceDelivery.IN_APP -> { _inApp.tryEmit(notice) }
            McpResourceDelivery.ANDROID -> McpResourceNotifications.post(context, entry.config.id, notice)
        }
    }
}
