package com.newoether.agora.data

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun Preferences.readSubagentThinking(json: Json): Map<String, SubagentThinkingSettings> =
    this[SUBAGENT_THINKING_BY_MODEL]?.let { raw ->
        runCatching { json.decodeFromString<Map<String, SubagentThinkingSettings>>(raw) }
            .getOrNull()?.mapValues { (_, value) -> value.normalized() }
    }.orEmpty()

internal fun MutablePreferences.writeSubagentThinking(json: Json, values: Map<String, SubagentThinkingSettings>) {
    if (values.isEmpty()) remove(SUBAGENT_THINKING_BY_MODEL)
    else this[SUBAGENT_THINKING_BY_MODEL] = json.encodeToString(values)
}

internal val SettingsManager.subagentThinking get() = modelPreferenceStore.subagentThinking

internal suspend fun SettingsManager.saveSubagentThinking(model: String, value: SubagentThinkingSettings?) =
    modelPreferenceStore.saveSubagentThinking(model, value)
