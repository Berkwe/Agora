package com.newoether.agora.data.repository

import com.newoether.agora.data.AgentToolPermissions
import com.newoether.agora.data.SettingsManager
import com.newoether.agora.data.agentToolPermissionSettings
import kotlinx.coroutines.flow.first
import com.newoether.agora.data.UNAVAILABLE_AGENT_PERMISSIONS
import com.newoether.agora.data.agentToolPermissionDisplay
import com.newoether.agora.data.updateAgentToolPermissions
import kotlinx.coroutines.launch

/** Atomic read/modify/write so independent Settings controls do not overwrite each other. */
fun SettingsRepository.updateAgentToolPermissions(transform: (AgentToolPermissions) -> AgentToolPermissions) =
    scope.launch { settingsManager.updateAgentToolPermissions(transform) }

fun SettingsRepository.setAgentToolPermissions(value: AgentToolPermissions) = updateAgentToolPermissions { value }

internal fun SettingsRepository.agentToolPermissionsFlow() =
    publication.hot(settingsManager.agentToolPermissionDisplay, UNAVAILABLE_AGENT_PERMISSIONS)

internal suspend fun SettingsManager.readAgentToolPermissions() = agentToolPermissionSettings.first()
