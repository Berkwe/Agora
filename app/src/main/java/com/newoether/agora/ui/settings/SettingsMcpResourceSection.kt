package com.newoether.agora.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.newoether.agora.data.McpServerConfig
import com.newoether.agora.mcp.McpResourceSubscriptionConfig
import com.newoether.agora.model.McpPolicyAction

/**
 * Material 3 Settings section for push-based MCP resource subscriptions (`resources/subscribe`)
 * and per-server main-agent MCP access policies (`ALLOW` / `ASK` / `DENY`).
 */
@Composable
internal fun SettingsMcpResourceSection(
    servers: List<McpServerConfig>,
    subscriptions: List<McpResourceSubscriptionConfig>,
    mainServerPolicies: Map<String, McpPolicyAction>,
    onUpsertSubscription: (McpResourceSubscriptionConfig) -> Unit,
    onRemoveSubscription: (serverId: String, uri: String) -> Unit,
    onMainServerPolicyChange: (serverId: String, action: McpPolicyAction) -> Unit,
) {
    val enabledServers = remember(servers) { servers.filter { it.enabled } }
    var showAddDialog by remember { mutableStateOf(false) }

    if (enabledServers.isNotEmpty()) {
        SettingsGroup(
            title = "Sunucu Erişim Politikası",
            items = enabledServers.map { server ->
                {
                    val current = mainServerPolicies[server.id] ?: McpPolicyAction.ALLOW
                    var menuOpen by remember(server.id) { mutableStateOf(false) }
                    Box {
                        SettingsItem(
                            headlineContent = { Text(server.name.ifBlank { server.url }) },
                            supportingContent = { Text("Ana ajan politikası: ${mcpActionLabel(current)}") },
                            trailingContent = {
                                Text(
                                    text = mcpActionLabel(current),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            },
                            modifier = Modifier.clickable { menuOpen = true },
                        )
                        McpPolicyActionDropdown(
                            expanded = menuOpen,
                            onDismiss = { menuOpen = false },
                            onSelect = {
                                menuOpen = false
                                onMainServerPolicyChange(server.id, it)
                            },
                        )
                    }
                }
            },
        )
    }

    SettingsGroup(
        title = "MCP Kaynak Bildirimleri (Push)",
        items = buildList {
            if (subscriptions.isEmpty()) {
                add {
                    SettingsItem(
                        headlineContent = { Text("Aktif kaynak aboneliği yok") },
                        supportingContent = {
                            Text("Streamable HTTP resources/subscribe ile anlık bildirim alın (polling yapılmaz).")
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                }
            } else {
                subscriptions.forEach { sub ->
                    val serverName = servers.firstOrNull { it.id == sub.serverId }?.name
                        ?.ifBlank { sub.serverId } ?: sub.serverId
                    add {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = sub.uri,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = serverName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { onRemoveSubscription(sub.serverId, sub.uri) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Kaldır")
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CompactToggleChip(
                                    label = "Uygulama içi",
                                    checked = sub.inAppNotification,
                                    onCheckedChange = { onUpsertSubscription(sub.copy(inAppNotification = it)) },
                                )
                                CompactToggleChip(
                                    label = "Android",
                                    checked = sub.systemNotification,
                                    onCheckedChange = { onUpsertSubscription(sub.copy(systemNotification = it)) },
                                )
                                CompactToggleChip(
                                    label = "Oto. ajan turu",
                                    checked = sub.autoAgentTurn,
                                    onCheckedChange = { onUpsertSubscription(sub.copy(autoAgentTurn = it)) },
                                )
                            }
                        }
                    }
                }
            }
            if (enabledServers.isNotEmpty()) {
                add {
                    SettingsItem(
                        headlineContent = { Text("Kaynak Aboneliği Ekle") },
                        supportingContent = { Text("Örn. protonvpn://status") },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        modifier = Modifier.clickable { showAddDialog = true },
                    )
                }
            }
        },
    )

    if (showAddDialog && enabledServers.isNotEmpty()) {
        var selectedServerId by remember { mutableStateOf(enabledServers.first().id) }
        var uriText by remember { mutableStateOf("protonvpn://status") }
        var inApp by remember { mutableStateOf(true) }
        var systemNotif by remember { mutableStateOf(true) }
        var autoTurn by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("MCP Kaynak Aboneliği") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = uriText,
                        onValueChange = { uriText = it },
                        label = { Text("Kaynak URI") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    CompactToggleChip("Uygulama içi bildirim", inApp) { inApp = it }
                    CompactToggleChip("Android bildirimi", systemNotif) { systemNotif = it }
                    CompactToggleChip("Otomatik ajan turu (varsayılan kapalı)", autoTurn) { autoTurn = it }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = uriText.isNotBlank(),
                    onClick = {
                        onUpsertSubscription(
                            McpResourceSubscriptionConfig(
                                serverId = selectedServerId,
                                uri = uriText.trim(),
                                enabled = true,
                                inAppNotification = inApp,
                                systemNotification = systemNotif,
                                autoAgentTurn = autoTurn,
                            ),
                        )
                        showAddDialog = false
                    },
                ) { Text("Abone Ol") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("İptal") }
            },
        )
    }
}

@Composable
private fun CompactToggleChip(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.clickable { onCheckedChange(!checked) },
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
