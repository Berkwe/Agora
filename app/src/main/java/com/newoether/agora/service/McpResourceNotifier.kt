package com.newoether.agora.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.newoether.agora.R
import com.newoether.agora.mcp.McpResourceEvent

/**
 * Posts Android system notifications for subscribed MCP resource state changes
 * (e.g. `protonvpn://status` connect/disconnect updates) when enabled by the user.
 */
object McpResourceNotifier {
    private const val CHANNEL_ID = "agora_mcp_resource_updates"
    private const val CHANNEL_NAME = "MCP Resource Updates"

    fun notify(context: Context, event: McpResourceEvent) {
        if (!event.systemNotification) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val title = "${event.serverName}: ${event.uri}"
        val body = event.contentText.ifBlank { "Resource updated" }.take(240)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mcp)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        val id = (event.serverId + ":" + event.uri).hashCode()
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Real-time notifications from subscribed MCP resources."
        }
        manager.createNotificationChannel(channel)
    }
}
