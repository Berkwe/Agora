package com.newoether.agora.tool

import com.newoether.agora.model.AgentPermissionProfile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Execution-layer policy for shell and file tools governed by [AgentPermissionProfile].
 *
 * - [AgentPermissionProfile.READ_ONLY]: disables general `shell_exec` (since arbitrary shell commands
 *   cannot be reliably isolated as read-only) along with `shell_job_stop` and all mutating file tools
 *   (`file_write`, `file_edit`, `file_multi_edit`, `file_transfer`). Only read-only inspection tools
 *   remain discoverable and executable.
 * - [AgentPermissionProfile.ASK_ON_WRITE]: allows all tools, but requires interactive user confirmation
 *   before any mutating or general shell operation runs.
 * - [AgentPermissionProfile.FULL_ACCESS]: allows all tools without interactive confirmation gates.
 */
object AgentPermissionPolicy {
    val MUTATING_SHELL_TOOLS: Set<String> = setOf(
        "shell_exec",
        "shell_job_stop",
        "file_write",
        "file_edit",
        "file_multi_edit",
        "file_transfer",
    )

    val READ_ONLY_SHELL_TOOLS: Set<String> = setOf(
        "shell_list",
        "shell_job_list",
        "shell_job_get",
        "shell_job_wait",
        "file_read",
        "file_glob",
        "file_grep",
        "file_view_image",
    )

    fun isShellToolAllowed(toolName: String, profile: AgentPermissionProfile): Boolean {
        val canonical = BuiltInToolNames.canonical(toolName)
        return when (profile) {
            AgentPermissionProfile.READ_ONLY -> canonical !in MUTATING_SHELL_TOOLS
            AgentPermissionProfile.ASK_ON_WRITE,
            AgentPermissionProfile.FULL_ACCESS,
            -> true
        }
    }

    fun requiresConfirmation(toolName: String, profile: AgentPermissionProfile): Boolean {
        val canonical = BuiltInToolNames.canonical(toolName)
        return profile == AgentPermissionProfile.ASK_ON_WRITE && canonical in MUTATING_SHELL_TOOLS
    }

    fun deniedErrorJson(toolName: String, profile: AgentPermissionProfile): String {
        val canonical = BuiltInToolNames.canonical(toolName)
        val reason = if (canonical == "shell_exec") {
            "Permission denied: general shell_exec is disabled under the READ_ONLY permission profile."
        } else {
            "Permission denied: '$canonical' is blocked under the ${profile.name} permission profile."
        }
        return buildJsonObject {
            put("type", canonical)
            put("error", "permission_denied")
            put("permission_profile", profile.wireValue)
            put("message", reason)
        }.toString()
    }
}
