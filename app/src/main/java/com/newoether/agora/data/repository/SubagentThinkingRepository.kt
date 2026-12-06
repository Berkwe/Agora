package com.newoether.agora.data.repository

import com.newoether.agora.data.SubagentThinkingSettings
import com.newoether.agora.data.saveSubagentThinking
import com.newoether.agora.data.subagentThinking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal val SettingsRepository.subagentThinking get() = settingsManager.subagentThinking

internal fun SettingsRepository.setSubagentThinking(model: String, value: SubagentThinkingSettings?) =
    scope.launch { settingsManager.saveSubagentThinking(model, value) }

internal suspend fun SettingsRepository.getSubagentThinking(model: String): SubagentThinkingSettings? =
    settingsManager.subagentThinking.first()[model]
