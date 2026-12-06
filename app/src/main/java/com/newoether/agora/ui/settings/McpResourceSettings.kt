package com.newoether.agora.ui.settings

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.newoether.agora.AgoraApplication
import com.newoether.agora.R
import com.newoether.agora.data.McpServerConfig
import com.newoether.agora.mcp.MAX_MCP_WATCHED_RESOURCES
import com.newoether.agora.mcp.McpResourceDelivery
import com.newoether.agora.mcp.McpResourceNotifications
import com.newoether.agora.mcp.McpStatusMapping
import com.newoether.agora.mcp.McpWatchPhase
import com.newoether.agora.mcp.McpWatchSnapshot
import com.newoether.agora.mcp.safeResourceUriLabel

@Composable
internal fun McpResourceSettings(config: McpServerConfig, available: Boolean) {
    val context = LocalContext.current
    val store = (context.applicationContext as? AgoraApplication)?.requireContainer()
        ?.mcpRegistry?.resourceSubscriptions ?: return
    val snapshots by store.snapshots.collectAsState()
    val state = if (available) snapshots[config.id] ?: McpWatchSnapshot() else McpWatchSnapshot()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val androidAllowed = remember(context, refresh) { McpResourceNotifications.canPost(context) }
    val busy = when (state.phase) {
        McpWatchPhase.IDLE, McpWatchPhase.ERROR, McpWatchPhase.UNSUPPORTED -> false
        else -> true
    }
    val watching = state.phase in setOf(McpWatchPhase.CONNECTING, McpWatchPhase.LIVE, McpWatchPhase.RETRYING)
    SettingsGroup(
        title = stringResource(R.string.mcp_resource_title),
        items = buildList<@Composable () -> Unit> {
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.mcp_resource_discover)) },
                    supportingContent = {
                        Text(stringResource(when {
                            !available -> R.string.mcp_resource_unavailable
                            state.phase == McpWatchPhase.IDLE && state.discovered && state.resources.isEmpty() ->
                                R.string.mcp_resource_empty
                            else -> state.phase.label
                        }))
                    },
                    leadingContent = { Icon(Icons.Rounded.Refresh, null, tint = MaterialTheme.colorScheme.primary) },
                    trailingContent = {
                        TextButton(enabled = available && !busy, onClick = { store.discover(config) }) {
                            Text(stringResource(R.string.mcp_resource_discover_action))
                        }
                    },
                )
            }
            if (available && state.resources.isNotEmpty()) {
                add {
                    SettingsChoiceItem(
                        titleRes = R.string.mcp_resource_delivery,
                        descRes = R.string.mcp_resource_delivery_desc,
                        icon = Icons.Rounded.Notifications,
                        selected = state.delivery.name,
                        choices = listOf(
                            McpResourceDelivery.OFF.name to R.string.mcp_resource_off,
                            McpResourceDelivery.IN_APP.name to R.string.mcp_resource_in_app,
                            McpResourceDelivery.ANDROID.name to R.string.mcp_resource_android,
                        ),
                    ) { key ->
                        val mode = McpResourceDelivery.valueOf(key)
                        store.setDelivery(config, mode)
                        if (mode == McpResourceDelivery.ANDROID && McpResourceNotifications.needsPermission(context)) {
                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }
                if (state.delivery == McpResourceDelivery.ANDROID && !androidAllowed) add {
                    SettingsItem(
                        headlineContent = { Text(stringResource(R.string.mcp_resource_permission)) },
                        supportingContent = { Text(stringResource(R.string.mcp_resource_permission_desc)) },
                        leadingContent = { Icon(Icons.Rounded.Notifications, null) },
                        trailingContent = {
                            TextButton(onClick = {
                                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                            }) { Text(stringResource(R.string.mcp_resource_open_settings)) }
                        },
                    )
                }
                add {
                    SettingsChoiceItem(
                        titleRes = R.string.mcp_resource_events,
                        descRes = R.string.mcp_resource_events_desc,
                        icon = Icons.Rounded.Notifications,
                        selected = if (state.mapping == null) "any" else "status",
                        choices = listOf("any" to R.string.mcp_resource_any, "status" to R.string.mcp_resource_status),
                        enabled = { !busy },
                    ) { mode -> store.setMapping(config, if (mode == "status") McpStatusMapping() else null) }
                }
                state.mapping?.let { mapping ->
                    add {
                        SettingsIconContent(icon = Icons.Rounded.Link) {
                            if (busy) {
                                Text(stringResource(R.string.mcp_resource_mapping_locked))
                            } else {
                                Column {
                                    McpLabeledField(stringResource(R.string.mcp_resource_field), mapping.field,
                                        { store.setMapping(config, mapping.copy(field = it.take(120))) })
                                    McpLabeledField(stringResource(R.string.mcp_resource_connected_literal), mapping.connected,
                                        { store.setMapping(config, mapping.copy(connected = it.take(120))) })
                                    McpLabeledField(stringResource(R.string.mcp_resource_disconnected_literal), mapping.disconnected,
                                        { store.setMapping(config, mapping.copy(disconnected = it.take(120))) })
                                }
                            }
                        }
                    }
                }
                add {
                    SettingsItem(
                        headlineContent = { Text(stringResource(R.string.mcp_resource_watch)) },
                        supportingContent = { Text(stringResource(R.string.mcp_resource_watch_desc, MAX_MCP_WATCHED_RESOURCES)) },
                        leadingContent = { Icon(Icons.Rounded.Link, null, tint = MaterialTheme.colorScheme.primary) },
                        trailingContent = {
                            if (watching) TextButton(onClick = { store.disconnect(config) }) {
                                Text(stringResource(R.string.mcp_resource_disconnect))
                            } else TextButton(
                                enabled = !busy && state.selected.isNotEmpty() &&
                                    state.delivery != McpResourceDelivery.OFF && state.mapping?.valid != false,
                                onClick = { store.connect(config) },
                            ) { Text(stringResource(R.string.mcp_resource_connect)) }
                        },
                    )
                }
                state.resources.forEach { resource ->
                    add {
                        key(resource.uri) {
                            val checked = resource.uri in state.selected
                            val enabled = !busy && (checked || state.selected.size < MAX_MCP_WATCHED_RESOURCES)
                            SettingsItem(
                                headlineContent = {
                                    Text(resource.name.ifBlank { stringResource(R.string.mcp_resource_unnamed) },
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                supportingContent = {
                                    Text(resource.uri.safeResourceUriLabel(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                leadingContent = { Icon(Icons.Rounded.Link, null) },
                                trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
                                modifier = Modifier.toggleable(checked, enabled = enabled, role = Role.Switch) {
                                    store.toggle(config, resource.uri)
                                },
                            )
                        }
                    }
                }
            }
        },
    )
}

private val McpWatchPhase.label: Int
    get() = when (this) {
        McpWatchPhase.IDLE -> R.string.mcp_resource_discover_desc
        McpWatchPhase.DISCOVERING -> R.string.mcp_resource_discovering
        McpWatchPhase.CONNECTING -> R.string.mcp_status_connecting
        McpWatchPhase.LIVE -> R.string.mcp_resource_live
        McpWatchPhase.RETRYING -> R.string.mcp_resource_retrying
        McpWatchPhase.STOPPING -> R.string.mcp_resource_stopping
        McpWatchPhase.UNSUPPORTED -> R.string.mcp_resource_unsupported
        McpWatchPhase.ERROR -> R.string.mcp_resource_error
    }
