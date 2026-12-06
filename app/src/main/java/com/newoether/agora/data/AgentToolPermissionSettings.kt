package com.newoether.agora.data

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.IOException

private val KEY = stringPreferencesKey("agent_tool_permissions_v1")
internal val UNAVAILABLE_AGENT_PERMISSIONS = AgentToolPermissions(
    parent = AgentToolProfile(AgentToolMode.READ_ONLY),
    subagent = AgentToolProfile(AgentToolMode.READ_ONLY),
)

internal fun decodeAgentToolPermissions(raw: String?): AgentToolPermissions =
    if (raw == null) AgentToolPermissions() else Json.decodeFromString<AgentToolPermissions>(raw)

internal val SettingsManager.agentToolPermissionSettings
    get() = context.dataStore.data.map { decodeAgentToolPermissions(it[KEY]) }

internal val SettingsManager.agentToolPermissionDisplay
    get() = context.dataStore.data.map { preferences ->
        try { decodeAgentToolPermissions(preferences[KEY]) }
        catch (_: IllegalArgumentException) { UNAVAILABLE_AGENT_PERMISSIONS }
    }.catch { error ->
        if (error !is IOException) throw error
        emit(UNAVAILABLE_AGENT_PERMISSIONS)
    }

internal suspend fun SettingsManager.updateAgentToolPermissions(transform: (AgentToolPermissions) -> AgentToolPermissions) {
    context.dataStore.edit { preferences ->
        val old = try { decodeAgentToolPermissions(preferences[KEY]) }
        catch (_: IllegalArgumentException) { UNAVAILABLE_AGENT_PERMISSIONS }
        preferences[KEY] = Json.encodeToString(AgentToolPermissions.serializer(), transform(old))
    }
}
