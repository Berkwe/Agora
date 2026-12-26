package com.newoether.agora.ui.settings

import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.newoether.agora.AgoraApplication
import com.newoether.agora.R
import com.newoether.agora.data.ORCHESTRATION_LEASE_SECONDS_RANGE
import com.newoether.agora.data.ORCHESTRATION_MAX_DEPTH_RANGE
import com.newoether.agora.data.ORCHESTRATION_MAX_TURNS_RANGE

@Composable
fun SettingsOrchestrationPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) {
        (context.applicationContext as? AgoraApplication)?.requireContainer()?.orchestrationSettings
    }
    if (store == null) return

    val enabled by store.enabled.collectAsState()
    val maxDepth by store.maxDepth.collectAsState()
    val defaultLeaseSeconds by store.defaultLeaseSeconds.collectAsState()
    val defaultOrgMaxTurns by store.defaultOrgMaxTurns.collectAsState()
    val includeThoughtsDefault by store.includeThoughtsDefault.collectAsState()
    val autoRecoverOnRestart by store.autoRecoverOnRestart.collectAsState()
    val notifyOnAgentCompletion by store.notifyOnAgentCompletion.collectAsState()
    val unlimitedBudgetMode by store.unlimitedBudgetMode.collectAsState()
    val allowSubagentSystemPrompt by store.allowSubagentSystemPrompt.collectAsState()
    val antigravityMode by store.antigravityMode.collectAsState()

    CollapsingSettingsScaffold(
        title = stringResource(R.string.settings_orchestration),
        onBack = onBack,
        scrollState = rememberSettingsScrollState(),
    ) {
        SettingsGroupColumn {
            SettingsGroup(
                title = stringResource(R.string.settings_orchestration),
                items = listOf(
                    {
                        SettingsItem(
                            headlineContent = { Text(stringResource(R.string.orchestration_enable)) },
                            supportingContent = { Text(stringResource(R.string.orchestration_enable_desc)) },
                            leadingContent = {
                                Icon(
                                    Icons.Rounded.Hub,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            },
                            trailingContent = {
                                Switch(checked = enabled, onCheckedChange = null)
                            },
                            modifier = Modifier
                                .testTag("orchestration-enable")
                                .toggleable(
                                    value = enabled,
                                    role = Role.Switch,
                                    onValueChange = store::setEnabled,
                                ),
                        )
                    },
                    {
                        SettingsItem(
                            headlineContent = { Text(stringResource(R.string.antigravity_mode_title)) },
                            supportingContent = { Text(stringResource(R.string.antigravity_mode_desc)) },
                            leadingContent = {
                                Icon(
                                    Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            },
                            trailingContent = {
                                Switch(checked = antigravityMode, onCheckedChange = null)
                            },
                            modifier = Modifier
                                .testTag("antigravity-mode-enable")
                                .toggleable(
                                    value = antigravityMode,
                                    role = Role.Switch,
                                    onValueChange = store::setAntigravityMode,
                                ),
                        )
                    },
                ),
            )

            if (enabled) {
                SettingsGroup(
                    title = stringResource(R.string.orchestration_limits_title),
                    items = buildList {
                        add {
                            SettingsItem(
                                headlineContent = { Text(stringResource(R.string.orchestration_unlimited_budget_mode)) },
                                supportingContent = { Text(stringResource(R.string.orchestration_unlimited_budget_mode_desc)) },
                                leadingContent = {
                                    Icon(
                                        Icons.Rounded.AllInclusive,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                trailingContent = {
                                    Switch(checked = unlimitedBudgetMode, onCheckedChange = null)
                                },
                                modifier = Modifier
                                    .testTag("orchestration-unlimited-budget")
                                    .toggleable(
                                        value = unlimitedBudgetMode,
                                        role = Role.Switch,
                                        onValueChange = store::setUnlimitedBudgetMode,
                                    ),
                            )
                        }
                        add {
                            SubagentLimitSlider(
                                value = maxDepth,
                                valueRange = ORCHESTRATION_MAX_DEPTH_RANGE,
                                title = R.string.orchestration_max_depth,
                                description = R.string.orchestration_max_depth_desc,
                                onValueChange = store::setMaxDepth,
                                modifier = Modifier.testTag("orchestration-max-depth"),
                            )
                        }
                        add {
                            SubagentLimitSlider(
                                value = defaultLeaseSeconds,
                                valueRange = ORCHESTRATION_LEASE_SECONDS_RANGE,
                                title = R.string.orchestration_default_lease,
                                description = R.string.orchestration_default_lease_desc,
                                onValueChange = store::setDefaultLeaseSeconds,
                                modifier = Modifier.testTag("orchestration-default-lease"),
                            )
                        }
                        if (!unlimitedBudgetMode) {
                            add {
                                SubagentLimitSlider(
                                    value = defaultOrgMaxTurns,
                                    valueRange = ORCHESTRATION_MAX_TURNS_RANGE,
                                    title = R.string.orchestration_default_max_turns,
                                    description = R.string.orchestration_default_max_turns_desc,
                                    onValueChange = store::setDefaultOrgMaxTurns,
                                    modifier = Modifier.testTag("orchestration-default-max-turns"),
                                )
                            }
                        }
                    },
                )

                SettingsGroup(
                    title = stringResource(R.string.orchestration_safety_title),
                    items = listOf(
                        {
                            SettingsItem(
                                headlineContent = { Text(stringResource(R.string.orchestration_allow_subagent_system_prompt)) },
                                supportingContent = { Text(stringResource(R.string.orchestration_allow_subagent_system_prompt_desc)) },
                                leadingContent = {
                                    Icon(
                                        Icons.Rounded.Edit,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                trailingContent = {
                                    Switch(checked = allowSubagentSystemPrompt, onCheckedChange = null)
                                },
                                modifier = Modifier
                                    .testTag("orchestration-allow-subagent-system-prompt")
                                    .toggleable(
                                        value = allowSubagentSystemPrompt,
                                        role = Role.Switch,
                                        onValueChange = store::setAllowSubagentSystemPrompt,
                                    ),
                            )
                        },
                        {
                            SettingsItem(
                                headlineContent = { Text(stringResource(R.string.orchestration_include_thoughts)) },
                                supportingContent = { Text(stringResource(R.string.orchestration_include_thoughts_desc)) },
                                leadingContent = {
                                    Icon(
                                        Icons.Rounded.Visibility,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                trailingContent = {
                                    Switch(checked = includeThoughtsDefault, onCheckedChange = null)
                                },
                                modifier = Modifier
                                    .testTag("orchestration-include-thoughts")
                                    .toggleable(
                                        value = includeThoughtsDefault,
                                        role = Role.Switch,
                                        onValueChange = store::setIncludeThoughtsDefault,
                                    ),
                            )
                        },
                        {
                            SettingsItem(
                                headlineContent = { Text(stringResource(R.string.orchestration_auto_recover)) },
                                supportingContent = { Text(stringResource(R.string.orchestration_auto_recover_desc)) },
                                leadingContent = {
                                    Icon(
                                        Icons.Rounded.RestartAlt,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                trailingContent = {
                                    Switch(checked = autoRecoverOnRestart, onCheckedChange = null)
                                },
                                modifier = Modifier
                                    .testTag("orchestration-auto-recover")
                                    .toggleable(
                                        value = autoRecoverOnRestart,
                                        role = Role.Switch,
                                        onValueChange = store::setAutoRecoverOnRestart,
                                    ),
                            )
                        },
                        {
                            SettingsItem(
                                headlineContent = { Text(stringResource(R.string.orchestration_notify_completion)) },
                                supportingContent = { Text(stringResource(R.string.orchestration_notify_completion_desc)) },
                                leadingContent = {
                                    Icon(
                                        Icons.Rounded.Notifications,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                trailingContent = {
                                    Switch(checked = notifyOnAgentCompletion, onCheckedChange = null)
                                },
                                modifier = Modifier
                                    .testTag("orchestration-notify-completion")
                                    .toggleable(
                                        value = notifyOnAgentCompletion,
                                        role = Role.Switch,
                                        onValueChange = store::setNotifyOnAgentCompletion,
                                    ),
                            )
                        },
                    ),
                )
            }
        }
    }
}
