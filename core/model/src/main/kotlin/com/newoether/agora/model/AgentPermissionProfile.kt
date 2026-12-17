package com.newoether.agora.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Execution-layer permission profile governing shell and file tools for an agent.
 *
 * Hierarchy ordering: READ_ONLY < ASK_ON_WRITE < FULL_ACCESS.
 * Child agents can never exceed their parent's effective permission profile.
 */
@Serializable
enum class AgentPermissionProfile(val wireValue: String, val privilegeRank: Int) {
    @SerialName("read_only")
    READ_ONLY("read_only", 0),

    @SerialName("ask_on_write")
    ASK_ON_WRITE("ask_on_write", 1),

    @SerialName("full_access")
    FULL_ACCESS("full_access", 2),
    ;

    companion object {
        val DEFAULT: AgentPermissionProfile = ASK_ON_WRITE

        fun fromWire(value: String?): AgentPermissionProfile = when (value?.trim()?.lowercase()) {
            "read_only", "readonly", "read-only" -> READ_ONLY
            "ask_on_write", "ask-on-write", "ask" -> ASK_ON_WRITE
            "full_access", "full-access", "full" -> FULL_ACCESS
            else -> DEFAULT
        }

        /** Enforces the privilege ceiling: a child can never hold a higher profile than its parent. */
        fun restrictByParent(
            parent: AgentPermissionProfile,
            requested: AgentPermissionProfile,
        ): AgentPermissionProfile = if (requested.privilegeRank <= parent.privilegeRank) requested else parent
    }
}
