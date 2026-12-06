package com.newoether.agora.mcp

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.newoether.agora.AgoraApplication
import com.newoether.agora.MainActivity
import com.newoether.agora.R
import com.newoether.agora.viewmodel.ChatViewModel
import kotlinx.coroutines.flow.collect

internal data class McpResourceNotice(val serverName: String, val event: McpResourceEvent)

internal object McpResourceNotifications {
    const val CHANNEL = "mcp_resource_updates"
    private const val NOTIFICATION_ID = 1

    fun needsPermission(context: Context): Boolean = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun canPost(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return !needsPermission(context) && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("MissingPermission") // Checked at delivery; permission can still be revoked concurrently.
    fun post(context: Context, serverId: String, notice: McpResourceNotice) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            if (!canPost(context)) return
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, context.getString(R.string.mcp_resource_title), NotificationManager.IMPORTANCE_DEFAULT,
            ))
            val openApp = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            manager.notify("mcp_resource:$serverId", NOTIFICATION_ID, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.mcp_resource_title))
                .setContentText(context.resourceChangedText(notice))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build())
        } catch (_: SecurityException) {
            // Revoked or restricted at delivery time. Never fall back to a different mode.
        }
    }
}

private fun Context.resourceChangedText(notice: McpResourceNotice): String {
    val server = notice.serverName.ifBlank { getString(R.string.mcp_resource_server) }
    val message = when (notice.event) {
        McpResourceEvent.CHANGED -> R.string.mcp_resource_changed_server
        McpResourceEvent.CONNECTED -> R.string.mcp_resource_connected_event
        McpResourceEvent.DISCONNECTED -> R.string.mcp_resource_disconnected_event
    }
    return getString(message, server)
}

@Composable
internal fun McpResourceInAppNotifications(viewModel: ChatViewModel) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(context, lifecycle, viewModel) {
        val subscriptions = (context.applicationContext as? AgoraApplication)?.awaitContainer()
            ?.mcpRegistry?.resourceSubscriptions ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            subscriptions.inApp.collect { viewModel.emitSnackbar(context.resourceChangedText(it)) }
        }
    }
}
