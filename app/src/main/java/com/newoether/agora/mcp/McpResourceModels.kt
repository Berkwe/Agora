package com.newoether.agora.mcp

import kotlinx.serialization.Serializable

/** One resource advertised by an MCP server via `resources/list`. */
@Serializable
data class McpResourceDescriptor(
    val uri: String,
    val name: String = "",
    val description: String = "",
    val mimeType: String? = null,
)

/** Content payload returned by `resources/read`. */
@Serializable
data class McpResourceContent(
    val uri: String,
    val mimeType: String? = null,
    val text: String? = null,
    val blobBase64: String? = null,
) {
    /** Stable content fingerprint used to deduplicate unchanged resource updates. */
    fun contentFingerprint(): String = buildString {
        append(mimeType.orEmpty())
        append('|')
        append(text.orEmpty())
        append('|')
        append(blobBase64.orEmpty())
    }
}

/**
 * Persisted subscription & notification preferences for a single MCP resource URI on a server.
 *
 * - [inAppNotification]: surface change banner/event inside Agora UI.
 * - [systemNotification]: post an Android system notification via NotificationManager.
 * - [autoAgentTurn]: trigger an automatic agent turn on change (separate, **default OFF**).
 */
@Serializable
data class McpResourceSubscriptionConfig(
    val serverId: String,
    val uri: String,
    val enabled: Boolean = true,
    val inAppNotification: Boolean = true,
    val systemNotification: Boolean = true,
    val autoAgentTurn: Boolean = false,
    val targetConversationId: String? = null,
)

/** Emitted only when a subscribed MCP resource actually changes after the initial baseline read. */
data class McpResourceEvent(
    val serverId: String,
    val serverName: String,
    val uri: String,
    val contentText: String,
    val previousText: String?,
    val timestampMs: Long,
    val inAppNotification: Boolean,
    val systemNotification: Boolean,
    val autoAgentTurn: Boolean,
    val targetConversationId: String? = null,
)
