package com.newoether.agora.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.newoether.agora.R
import com.newoether.agora.data.SubagentThinkingSettings
import com.newoether.agora.model.ModelThinkingCapability
import com.newoether.agora.ui.common.ThinkingControlPanel

@Composable
internal fun SubagentThinkingDialog(
    modelLabel: String,
    saved: SubagentThinkingSettings?,
    capability: ModelThinkingCapability,
    onSave: (SubagentThinkingSettings?) -> Unit,
    onDismiss: () -> Unit,
) {
    var inherit by remember(saved) { mutableStateOf(saved == null) }
    var draft by remember(saved) { mutableStateOf(saved ?: SubagentThinkingSettings()) }
    val displayed = draft.forCapability(capability)
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subagents_model_thinking_title, modelLabel)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.subagents_thinking_inherit)) },
                    supportingContent = { Text(stringResource(R.string.subagents_thinking_inherit_desc)) },
                    trailingContent = { Switch(checked = inherit, onCheckedChange = null) },
                    modifier = Modifier.testTag("subagent-thinking-inherit").toggleable(
                        value = inherit,
                        role = Role.Switch,
                        onValueChange = { inherit = it },
                    ),
                )
                if (!inherit) {
                    ThinkingControlPanel(
                        enabled = displayed.enabled,
                        level = displayed.effort,
                        budgetEnabled = displayed.budgetEnabled,
                        budgetTokens = displayed.budgetTokens,
                        onEnabledChange = { draft = draft.copy(enabled = it) },
                        onLevelChange = { draft = draft.copy(effort = it) },
                        onBudgetEnabledChange = { draft = draft.copy(budgetEnabled = it) },
                        onBudgetTokensChange = { draft = draft.copy(budgetTokens = capability.clampBudget(it)) },
                        modifier = Modifier.testTag("subagent-thinking-controls"),
                        availableEfforts = capability.supportedEfforts,
                        allowDisable = capability.canDisableThinking,
                        showBudgetControls = capability.supportsThinkingBudget,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(draft.takeUnless { inherit }) }) {
                Text(stringResource(R.string.provider_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.provider_cancel)) }
        },
    )
}
