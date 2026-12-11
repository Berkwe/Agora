package com.newoether.agora.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.newoether.agora.data.CustomProviderConfig
import com.newoether.agora.data.McpServerConfig
import com.newoether.agora.data.thinkingCapabilityForSelectedModel
import com.newoether.agora.mcp.McpServerSnapshot
import com.newoether.agora.model.AgentMcpPolicy
import com.newoether.agora.model.AgentPermissionProfile
import com.newoether.agora.model.McpPolicyAction
import com.newoether.agora.ui.components.AgoraDropdownMenu
import com.newoether.agora.ui.components.AgoraDropdownMenuItem

@Composable
internal fun SettingsSubagentPolicySection(
    selectedModelForThinking: String?,
    customProviders: List<CustomProviderConfig>,
    subagentThinkingLevel: String?,
    onSubagentThinkingLevelChange: (String?) -> Unit,
    agentPermissionProfile: AgentPermissionProfile,
    onAgentPermissionProfileChange: (AgentPermissionProfile) -> Unit,
    subagentPermissionProfile: AgentPermissionProfile,
    onSubagentPermissionProfileChange: (AgentPermissionProfile) -> Unit,
    subagentMcpEnabled: Boolean,
    onSubagentMcpEnabledChange: (Boolean) -> Unit,
    mcpServers: List<McpServerConfig>,
    mcpSnapshots: Map<String, McpServerSnapshot>,
    subagentMcpServerPolicies: Map<String, McpPolicyAction>,
    subagentMcpToolPolicies: Map<String, McpPolicyAction>,
    onSubagentMcpServerPolicyChange: (String, McpPolicyAction) -> Unit,
    onSubagentMcpToolPolicyChange: (String, String, McpPolicyAction?) -> Unit,
) {
    val thinkingCapability = remember(selectedModelForThinking, customProviders) {
        selectedModelForThinking?.let { thinkingCapabilityForSelectedModel(it, customProviders) }
    }
    var showThinkingMenu by remember { mutableStateOf(false) }
    var showMainPermMenu by remember { mutableStateOf(false) }
    var showSubPermMenu by remember { mutableStateOf(false) }

    // 1. Permission Profiles (Execution-layer shell & file enforcement)
    SettingsGroup(
        title = "Ajan Yetki Profilleri",
        items = listOf(
            {
                Box {
                    SettingsItem(
                        headlineContent = { Text("Ana Ajan Yetki Profili") },
                        supportingContent = {
                            Text(permissionProfileDescription(agentPermissionProfile))
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.AdminPanelSettings,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        trailingContent = {
                            Text(
                                text = permissionProfileLabel(agentPermissionProfile),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        modifier = Modifier.clickable { showMainPermMenu = true },
                    )
                    PermissionProfileDropdown(
                        expanded = showMainPermMenu,
                        onDismiss = { showMainPermMenu = false },
                        onSelect = {
                            showMainPermMenu = false
                            onAgentPermissionProfileChange(it)
                        },
                    )
                }
            },
            {
                val effectiveSub = AgentPermissionProfile.restrictByParent(
                    agentPermissionProfile,
                    subagentPermissionProfile,
                )
                Box {
                    SettingsItem(
                        headlineContent = { Text("Alt Ajan Yetki Profili") },
                        supportingContent = {
                            Text("Üst ajanın yetkisini aşamaz. ${permissionProfileDescription(effectiveSub)}")
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.Security,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        trailingContent = {
                            Text(
                                text = permissionProfileLabel(effectiveSub),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        modifier = Modifier.clickable { showSubPermMenu = true },
                    )
                    PermissionProfileDropdown(
                        expanded = showSubPermMenu,
                        onDismiss = { showSubPermMenu = false },
                        maxAllowed = agentPermissionProfile,
                        onSelect = {
                            showSubPermMenu = false
                            onSubagentPermissionProfileChange(it)
                        },
                    )
                }
            },
        ),
    )

    // 2. Thinking Level Selector (only when selected/recommended model supports thinking)
    if (thinkingCapability == null || thinkingCapability.supportsEffort) {
        val efforts = thinkingCapability?.supportedEfforts ?: listOf("low", "medium", "high")
        SettingsGroup(
            title = "Alt Ajan Düşünme Seviyesi",
            items = listOf {
                Box {
                    SettingsItem(
                        headlineContent = { Text("Varsayılan Thinking Seviyesi") },
                        supportingContent = {
                            Text("Model destekliyorsa provider isteğine doğrudan aktarılır.")
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.Psychology,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        trailingContent = {
                            Text(
                                text = subagentThinkingLevel ?: "Otomatik",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        modifier = Modifier.clickable { showThinkingMenu = true },
                    )
                    AgoraDropdownMenu(
                        expanded = showThinkingMenu,
                        onDismissRequest = { showThinkingMenu = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        tonalElevation = 16.dp,
                    ) {
                        AgoraDropdownMenuItem(
                            text = { Text("Otomatik (Model varsayılanı)") },
                            onClick = {
                                showThinkingMenu = false
                                onSubagentThinkingLevelChange(null)
                            },
                        )
                        if (thinkingCapability?.canDisableThinking != false) {
                            AgoraDropdownMenuItem(
                                text = { Text("off") },
                                onClick = {
                                    showThinkingMenu = false
                                    onSubagentThinkingLevelChange("off")
                                },
                            )
                        }
                        efforts.forEach { level ->
                            AgoraDropdownMenuItem(
                                text = { Text(level) },
                                onClick = {
                                    showThinkingMenu = false
                                    onSubagentThinkingLevelChange(level)
                                },
                            )
                        }
                    }
                }
            },
        )
    }

    // 3. Subagent MCP Access & Server/Tool Policies (default OFF)
    SettingsGroup(
        title = "Alt Ajan MCP Erişimi",
        items = buildList {
            add {
                SettingsItem(
                    headlineContent = { Text("Alt Ajanlara MCP İzni Ver") },
                    supportingContent = {
                        Text("Varsayılan kapalıdır. Keşif ve çağrı anında Agora politikasıyla denetlenir.")
                    },
                    leadingContent = {
                        Icon(
                            Icons.Rounded.Extension,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    trailingContent = {
                        Switch(checked = subagentMcpEnabled, onCheckedChange = null)
                    },
                    modifier = Modifier.toggleable(
                        value = subagentMcpEnabled,
                        role = Role.Switch,
                        onValueChange = onSubagentMcpEnabledChange,
                    ),
                )
            }
            if (subagentMcpEnabled) {
                mcpServers.filter { it.enabled }.forEach { server ->
                    add {
                        val serverAction = subagentMcpServerPolicies[server.id] ?: McpPolicyAction.ALLOW
                        var serverMenu by remember(server.id) { mutableStateOf(false) }
                        val discoveredTools = mcpSnapshots[server.id]?.tools.orEmpty()
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Box {
                                SettingsItem(
                                    headlineContent = { Text(server.name.ifBlank { server.url }) },
                                    supportingContent = {
                                        Text("Sunucu politikası: ${mcpActionLabel(serverAction)}")
                                    },
                                    trailingContent = {
                                        Text(
                                            text = mcpActionLabel(serverAction),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    },
                                    modifier = Modifier.clickable { serverMenu = true },
                                )
                                McpPolicyActionDropdown(
                                    expanded = serverMenu,
                                    onDismiss = { serverMenu = false },
                                    onSelect = {
                                        serverMenu = false
                                        onSubagentMcpServerPolicyChange(server.id, it)
                                    },
                                )
                            }
                            if (serverAction != McpPolicyAction.DENY && discoveredTools.isNotEmpty()) {
                                discoveredTools.forEach { tool ->
                                    val key = AgentMcpPolicy.toolKey(server.id, tool.remote.name)
                                    val toolAction = subagentMcpToolPolicies[key] ?: serverAction
                                    var toolMenu by remember(key) { mutableStateOf(false) }
                                    Box {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { toolMenu = true }
                                                .padding(start = 32.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = tool.remote.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = mcpActionLabel(toolAction),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                        McpPolicyActionDropdown(
                                            expanded = toolMenu,
                                            onDismiss = { toolMenu = false },
                                            onSelect = {
                                                toolMenu = false
                                                onSubagentMcpToolPolicyChange(server.id, tool.remote.name, it)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun PermissionProfileDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    maxAllowed: AgentPermissionProfile = AgentPermissionProfile.FULL_ACCESS,
    onSelect: (AgentPermissionProfile) -> Unit,
) {
    AgoraDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 16.dp,
    ) {
        AgentPermissionProfile.entries
            .filter { it.privilegeRank <= maxAllowed.privilegeRank }
            .forEach { profile ->
                AgoraDropdownMenuItem(
                    text = { Text(permissionProfileLabel(profile)) },
                    onClick = { onSelect(profile) },
                )
            }
    }
}

@Composable
internal fun McpPolicyActionDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onSelect: (McpPolicyAction) -> Unit,
) {
    AgoraDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 16.dp,
    ) {
        McpPolicyAction.entries.forEach { action ->
            AgoraDropdownMenuItem(
                text = { Text(mcpActionLabel(action)) },
                onClick = { onSelect(action) },
            )
        }
    }
}

internal fun permissionProfileLabel(profile: AgentPermissionProfile): String = when (profile) {
    AgentPermissionProfile.READ_ONLY -> "Salt okunur"
    AgentPermissionProfile.ASK_ON_WRITE -> "Değişiklikte onay iste"
    AgentPermissionProfile.FULL_ACCESS -> "Tam erişim"
}

private fun permissionProfileDescription(profile: AgentPermissionProfile): String = when (profile) {
    AgentPermissionProfile.READ_ONLY -> "Genel shell ve yazma araçları kapalıdır."
    AgentPermissionProfile.ASK_ON_WRITE -> "Shell ve dosya değişikliklerinde onay ister."
    AgentPermissionProfile.FULL_ACCESS -> "Shell ve dosya araçları onaysız çalışır."
}

internal fun mcpActionLabel(action: McpPolicyAction): String = when (action) {
    McpPolicyAction.ALLOW -> "İzin ver"
    McpPolicyAction.ASK -> "Onay iste"
    McpPolicyAction.DENY -> "Engelle"
}
