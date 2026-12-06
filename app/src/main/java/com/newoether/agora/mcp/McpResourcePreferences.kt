package com.newoether.agora.mcp

import android.content.Context
import com.newoether.agora.data.McpServerConfig
import java.security.MessageDigest

/** Device-local UI preferences, not part of Agora's portable archive or runtime authority. */
internal class McpResourcePreferences(context: Context) {
    private val prefs by lazy { context.getSharedPreferences("mcp_resource_preferences", Context.MODE_PRIVATE) }

    fun restore(config: McpServerConfig): McpWatchSnapshot {
        val prefix = key(config)
        val delivery = McpResourceDelivery.entries.firstOrNull { it.name == prefs.getString("$prefix.mode", null) }
            ?: McpResourceDelivery.OFF
        val mapping = if (prefs.getBoolean("$prefix.mapped", false)) McpStatusMapping(
            field = prefs.getString("$prefix.field", "").orEmpty(),
            connected = prefs.getString("$prefix.connected", "").orEmpty(),
            disconnected = prefs.getString("$prefix.disconnected", "").orEmpty(),
        ) else null
        return McpWatchSnapshot(delivery = delivery, mapping = mapping)
    }

    fun selected(config: McpServerConfig, resources: List<McpDiscoveredResource>): Set<String> {
        val saved = prefs.getStringSet("${key(config)}.selection", emptySet()).orEmpty()
        return resources.asSequence().map(McpDiscoveredResource::uri)
            .filter { digest(it) in saved }.take(MAX_MCP_WATCHED_RESOURCES).toSet()
    }

    fun save(config: McpServerConfig, snapshot: McpWatchSnapshot, saveSelection: Boolean = false) {
        val prefix = key(config)
        prefs.edit().apply {
            putString("$prefix.mode", snapshot.delivery.name)
            putBoolean("$prefix.mapped", snapshot.mapping != null)
            putString("$prefix.field", snapshot.mapping?.field)
            putString("$prefix.connected", snapshot.mapping?.connected)
            putString("$prefix.disconnected", snapshot.mapping?.disconnected)
            if (saveSelection) putStringSet("$prefix.selection", snapshot.selected.map(::digest).toSet())
        }.apply()
    }

    private fun key(config: McpServerConfig): String = digest("${config.id}\n${config.url}\n${config.transport}")

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
