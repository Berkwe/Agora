package com.newoether.agora.ui.settings

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import com.newoether.agora.R
import com.newoether.agora.data.AgentToolDecision
import com.newoether.agora.data.AgentToolMode
import com.newoether.agora.data.AgentToolPermissions
import com.newoether.agora.data.AgentToolProfile
import com.newoether.agora.data.McpToolOverride
import com.newoether.agora.data.McpToolScope
import com.newoether.agora.data.repository.updateAgentToolPermissions
import com.newoether.agora.ui.chat.groupIcon
import com.newoether.agora.ui.chat.groupLabel
import com.newoether.agora.viewmodel.ChatViewModel

@Composable
internal fun SettingsAgentPermissionsPage(viewModel: ChatViewModel, onBack: () -> Unit) {
    val permissions by viewModel.settings.agentToolPermissions.collectAsState()
    val servers by viewModel.settings.mcpServers.collectAsState()
    val snapshots by viewModel.mcpServerSnapshots.collectAsState()
    val update: ((AgentToolPermissions) -> AgentToolPermissions) -> Unit = {
        viewModel.settings.updateAgentToolPermissions(it)
    }
    CollapsingSettingsLazyScaffold(title = stringResource(R.string.agent_permissions_title), onBack = onBack) {
        item(key = "profiles") {
            SettingsGroup(stringResource(R.string.agent_permissions_profiles), items = listOf(
                { AgentProfileRow(false, permissions.parent, update) },
                { AgentProfileRow(true, permissions.subagent, update) },
            ))
        }
        agentExceptionGroups(false, permissions, update)
        agentExceptionGroups(true, permissions, update)
        servers.forEach { server ->
            item(key = "server:${server.id}") {
                val scopes = (
                    snapshots[server.id]?.tools.orEmpty().map { McpToolScope(server.id, it.remote.name) } +
                        permissions.subagentMcpScope.filter { it.serverId == server.id } +
                        (permissions.parent.mcpOverrides + permissions.subagent.mcpOverrides)
                            .map { it.scope }.filter { it.serverId == server.id }
                    ).distinct().sortedBy { it.toolName }
                SettingsGroup(server.name.ifBlank { stringResource(R.string.mcp_title) }, items = buildList {
                    add {
                        AgentPermissionChoiceRow(
                            title = stringResource(R.string.agent_permissions_server_grant),
                            description = stringResource(R.string.agent_permissions_server_grant_desc),
                            icon = Icons.Rounded.Extension,
                            selected = server.id in permissions.subagentMcpServerIds,
                            options = listOf(false, true), label = { grantLabel(it) },
                            onChange = { grant -> update { settings ->
                                settings.copy(subagentMcpServerIds = if (grant) {
                                    settings.subagentMcpServerIds + server.id
                                } else settings.subagentMcpServerIds - server.id)
                            } },
                        )
                    }
                    scopes.forEach { scope ->
                        add {
                            key(scope) {
                                AgentPermissionChoiceRow(
                                    title = scope.toolName,
                                    description = stringResource(R.string.agent_permissions_tool_grant_desc),
                                    icon = Icons.Rounded.Extension,
                                    selected = scope in permissions.subagentMcpScope,
                                    options = listOf(false, true), label = { grantLabel(it) },
                                    onChange = { grant -> update { settings ->
                                        settings.copy(subagentMcpScope = if (grant) {
                                            settings.subagentMcpScope + scope
                                        } else settings.subagentMcpScope - scope)
                                    } },
                                )
                            }
                        }
                        for (child in listOf(false, true)) add {
                            key(child, scope) {
                                val profile = if (child) permissions.subagent else permissions.parent
                                val selected = profile.mcpOverrides.lastOrNull { it.scope == scope }?.decision
                                AgentPermissionChoiceRow(
                                    title = scope.toolName,
                                    description = exceptionDescription(
                                        child, permissions.ceiling(child).decision("mcp_call_tool", scope),
                                    ),
                                    icon = Icons.Rounded.Extension,
                                    selected = selected, options = listOf(null) + AgentToolDecision.entries,
                                    label = { decisionLabel(it) },
                                    onChange = { decision -> updateProfile(child, update) {
                                        it.copy(mcpOverrides = it.mcpOverrides.filterNot { it.scope == scope } +
                                            listOfNotNull(decision?.let { value -> McpToolOverride(scope, value) }))
                                    } },
                                )
                            }
                        }
                    }
                })
            }
        }
    }
}

@Composable
private fun AgentProfileRow(
    child: Boolean,
    profile: AgentToolProfile,
    update: ((AgentToolPermissions) -> AgentToolPermissions) -> Unit,
) {
    AgentPermissionChoiceRow(
        title = stringResource(if (child) R.string.agent_permissions_child else R.string.agent_permissions_parent),
        description = stringResource(if (child) R.string.agent_permissions_child_desc else R.string.agent_permissions_desc),
        icon = Icons.Rounded.Lock,
        selected = profile.mode,
        options = AgentToolMode.entries,
        label = { mode -> stringResource(when (mode) {
            AgentToolMode.READ_ONLY -> R.string.agent_permissions_read_only
            AgentToolMode.CONFIRM_CHANGES -> R.string.agent_permissions_confirm
            AgentToolMode.FULL -> R.string.agent_permissions_full
        }) },
        onChange = { mode -> updateProfile(child, update) { it.copy(mode = mode) } },
    )
}

private fun LazyListScope.agentExceptionGroups(
    child: Boolean,
    permissions: AgentToolPermissions,
    update: ((AgentToolPermissions) -> AgentToolPermissions) -> Unit,
) {
    val profile = if (child) permissions.subagent else permissions.parent
    val ceiling = permissions.ceiling(child)
    agentPermissionBuiltIns.forEach { (group, tools) ->
        item(key = "tools:$child:${group.id}") {
            val owner = stringResource(if (child) R.string.agent_permissions_child else R.string.agent_permissions_parent)
            val icon = groupIcon(group)
            SettingsGroup(stringResource(R.string.agent_permissions_group, owner, groupLabel(group)),
                items = tools.map { tool ->
                    {
                        key(tool) {
                            AgentPermissionChoiceRow(
                                title = tool,
                                description = exceptionDescription(child, ceiling.decision(tool)),
                                icon = icon,
                                selected = profile.toolOverrides[tool], options = listOf(null) + AgentToolDecision.entries,
                                label = { decisionLabel(it) },
                                onChange = { decision -> updateProfile(child, update) {
                                    it.copy(toolOverrides = if (decision == null) it.toolOverrides - tool
                                        else it.toolOverrides + (tool to decision))
                                } },
                            )
                        }
                    }
                },
            )
        }
    }
}

private fun updateProfile(
    child: Boolean,
    update: ((AgentToolPermissions) -> AgentToolPermissions) -> Unit,
    transform: (AgentToolProfile) -> AgentToolProfile,
) = update { settings ->
    if (child) settings.copy(subagent = transform(settings.subagent))
    else settings.copy(parent = transform(settings.parent))
}

@Composable
private fun grantLabel(granted: Boolean): String =
    stringResource(if (granted) R.string.agent_permissions_allow else R.string.agent_permissions_no_grant)

@Composable
private fun exceptionDescription(child: Boolean, effective: AgentToolDecision): String = stringResource(
    if (child) R.string.agent_permissions_child_override else R.string.agent_permissions_parent_override,
) + " " + stringResource(R.string.agent_permissions_effective, decisionLabel(effective))

@Composable
private fun decisionLabel(decision: AgentToolDecision?): String = stringResource(when (decision) {
    null -> R.string.agent_permissions_inherit
    AgentToolDecision.ALLOW -> R.string.agent_permissions_allow
    AgentToolDecision.ASK -> R.string.agent_permissions_ask
    AgentToolDecision.DENY -> R.string.agent_permissions_deny
})
