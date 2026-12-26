package com.newoether.agora.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private val Context.orchestrationDataStore by preferencesDataStore(name = "orchestration_settings")

val ORCHESTRATION_MAX_DEPTH_RANGE = 1..5
val ORCHESTRATION_LEASE_SECONDS_RANGE = 15..300
val ORCHESTRATION_MAX_TURNS_RANGE = 10..200

const val DEFAULT_ORCHESTRATION_MAX_DEPTH = 3
const val DEFAULT_ORCHESTRATION_LEASE_SECONDS = 180
const val DEFAULT_ORCHESTRATION_MAX_TURNS = 60

class OrchestrationSettingsStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private object Keys {
        val ENABLED = booleanPreferencesKey("orchestration_enabled")
        val MAX_DEPTH = intPreferencesKey("orchestration_max_depth")
        val DEFAULT_LEASE_SECONDS = intPreferencesKey("orchestration_default_lease_seconds")
        val DEFAULT_ORG_MAX_TURNS = intPreferencesKey("orchestration_default_org_max_turns")
        val INCLUDE_THOUGHTS_DEFAULT = booleanPreferencesKey("orchestration_include_thoughts_default")
        val AUTO_RECOVER_ON_RESTART = booleanPreferencesKey("orchestration_auto_recover_on_restart")
        val NOTIFY_ON_AGENT_COMPLETION = booleanPreferencesKey("orchestration_notify_on_agent_completion")
        val UNLIMITED_BUDGET_MODE = booleanPreferencesKey("orchestration_unlimited_budget_mode")
        val ALLOW_SUBAGENT_SYSTEM_PROMPT = booleanPreferencesKey("orchestration_allow_subagent_system_prompt")
        val ANTIGRAVITY_MODE = booleanPreferencesKey("orchestration_antigravity_mode")
    }

    private val data = context.orchestrationDataStore.data

    val enabled: StateFlow<Boolean> = data
        .map { it[Keys.ENABLED] ?: true }
        .stateIn(scope, SharingStarted.Eagerly, true)

    val maxDepth: StateFlow<Int> = data
        .map { (it[Keys.MAX_DEPTH] ?: DEFAULT_ORCHESTRATION_MAX_DEPTH).coerceIn(ORCHESTRATION_MAX_DEPTH_RANGE) }
        .stateIn(scope, SharingStarted.Eagerly, DEFAULT_ORCHESTRATION_MAX_DEPTH)

    val defaultLeaseSeconds: StateFlow<Int> = data
        .map { (it[Keys.DEFAULT_LEASE_SECONDS] ?: DEFAULT_ORCHESTRATION_LEASE_SECONDS).coerceIn(ORCHESTRATION_LEASE_SECONDS_RANGE) }
        .stateIn(scope, SharingStarted.Eagerly, DEFAULT_ORCHESTRATION_LEASE_SECONDS)

    val defaultOrgMaxTurns: StateFlow<Int> = data
        .map { (it[Keys.DEFAULT_ORG_MAX_TURNS] ?: DEFAULT_ORCHESTRATION_MAX_TURNS).coerceIn(ORCHESTRATION_MAX_TURNS_RANGE) }
        .stateIn(scope, SharingStarted.Eagerly, DEFAULT_ORCHESTRATION_MAX_TURNS)

    val includeThoughtsDefault: StateFlow<Boolean> = data
        .map { it[Keys.INCLUDE_THOUGHTS_DEFAULT] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val autoRecoverOnRestart: StateFlow<Boolean> = data
        .map { it[Keys.AUTO_RECOVER_ON_RESTART] ?: true }
        .stateIn(scope, SharingStarted.Eagerly, true)

    val notifyOnAgentCompletion: StateFlow<Boolean> = data
        .map { it[Keys.NOTIFY_ON_AGENT_COMPLETION] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val unlimitedBudgetMode: StateFlow<Boolean> = data
        .map { it[Keys.UNLIMITED_BUDGET_MODE] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val allowSubagentSystemPrompt: StateFlow<Boolean> = data
        .map { it[Keys.ALLOW_SUBAGENT_SYSTEM_PROMPT] ?: true }
        .stateIn(scope, SharingStarted.Eagerly, true)

    val antigravityMode: StateFlow<Boolean> = data
        .map { it[Keys.ANTIGRAVITY_MODE] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    fun setEnabled(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.ENABLED] = value } }
    }

    fun setMaxDepth(value: Int) {
        scope.launch {
            context.orchestrationDataStore.edit {
                it[Keys.MAX_DEPTH] = value.coerceIn(ORCHESTRATION_MAX_DEPTH_RANGE)
            }
        }
    }

    fun setDefaultLeaseSeconds(value: Int) {
        scope.launch {
            context.orchestrationDataStore.edit {
                it[Keys.DEFAULT_LEASE_SECONDS] = value.coerceIn(ORCHESTRATION_LEASE_SECONDS_RANGE)
            }
        }
    }

    fun setDefaultOrgMaxTurns(value: Int) {
        scope.launch {
            context.orchestrationDataStore.edit {
                it[Keys.DEFAULT_ORG_MAX_TURNS] = value.coerceIn(ORCHESTRATION_MAX_TURNS_RANGE)
            }
        }
    }

    fun setIncludeThoughtsDefault(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.INCLUDE_THOUGHTS_DEFAULT] = value } }
    }

    fun setAutoRecoverOnRestart(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.AUTO_RECOVER_ON_RESTART] = value } }
    }

    fun setNotifyOnAgentCompletion(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.NOTIFY_ON_AGENT_COMPLETION] = value } }
    }

    fun setUnlimitedBudgetMode(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.UNLIMITED_BUDGET_MODE] = value } }
    }

    fun setAllowSubagentSystemPrompt(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.ALLOW_SUBAGENT_SYSTEM_PROMPT] = value } }
    }

    fun setAntigravityMode(value: Boolean) {
        scope.launch { context.orchestrationDataStore.edit { it[Keys.ANTIGRAVITY_MODE] = value } }
    }
}
