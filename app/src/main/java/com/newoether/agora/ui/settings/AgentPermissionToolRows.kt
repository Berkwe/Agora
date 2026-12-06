package com.newoether.agora.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.newoether.agora.tool.SessionToolGroup
import com.newoether.agora.ui.components.AgoraDropdownMenu
import com.newoether.agora.ui.components.AgoraDropdownMenuItem

/** Built-in settings inventory; dispatch and the read-only allowlist do not depend on this list. */
internal val agentPermissionBuiltIns = mapOf(
    SessionToolGroup.MEMORY to listOf("memory_list", "memory_read", "memory_create", "memory_edit",
        "memory_delete", "active_memory_read", "active_memory_update"),
    SessionToolGroup.SKILLS to listOf("skill_list", "skill_read", "skill_create", "skill_edit", "skill_delete"),
    SessionToolGroup.PAST_CONVERSATIONS to listOf("conversation_list", "conversation_read", "conversation_search"),
    SessionToolGroup.WEB to listOf("web_search", "web_fetch", "provider_google_search", "provider_openai_web_search"),
    SessionToolGroup.TERMINAL to listOf("shell_list", "shell_exec", "shell_job_list", "shell_job_get",
        "shell_job_wait", "shell_job_stop", "file_read", "file_glob", "file_grep", "file_view_image",
        "file_write", "file_edit", "file_multi_edit", "file_transfer"),
    SessionToolGroup.IMAGE to listOf("image_generate"),
    SessionToolGroup.TODO to listOf("todo_read", "todo_update"),
    SessionToolGroup.PHONE to listOf("phone_claim", "phone_release", "phone_screenshot", "phone_ui_tree",
        "phone_tap", "phone_long_press", "phone_swipe", "phone_type", "phone_key", "phone_app_launch", "phone_app_list"),
    SessionToolGroup.SUBAGENT to listOf("agent_spawn", "agent_send_message", "agent_list", "agent_wait", "agent_stop", "agent_delete"),
    SessionToolGroup.AUTOMATION to listOf("task_create", "task_list", "task_delete", "loop_start", "loop_stop",
        "provider_code_execution"),
    SessionToolGroup.ASK_USER to listOf("ask_user"),
    SessionToolGroup.MCP to listOf("mcp_list_servers", "mcp_search_tools", "mcp_call_tool"),
)

@Composable
internal fun <T> AgentPermissionChoiceRow(
    title: String,
    description: String,
    icon: ImageVector,
    selected: T,
    options: List<T>,
    label: @Composable (T) -> String,
    onChange: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    SettingsItem(
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(description) },
        leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = {
            Box(Modifier.widthIn(max = 112.dp)) {
                Text(
                    label(selected), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                AgoraDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = 16.dp,
                ) {
                    options.forEach { option ->
                        AgoraDropdownMenuItem(
                            text = { Text(label(option)) },
                            trailingIcon = if (selected == option) ({ Icon(Icons.Rounded.Check, null) }) else null,
                            onClick = {
                                expanded = false
                                if (selected != option) onChange(option)
                            },
                        )
                    }
                }
            }
        },
        modifier = Modifier.clickable { expanded = true },
    )
}
