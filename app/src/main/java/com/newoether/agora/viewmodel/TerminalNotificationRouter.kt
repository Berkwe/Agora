package com.newoether.agora.viewmodel

import android.app.Application
import com.newoether.agora.AgoraApplication
import com.newoether.agora.data.repository.ConversationRepository
import com.newoether.agora.service.AgoraForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Routes terminal generation notifications so orchestration agents use their own dedicated
 * Android notification channel and obey the independent Orchestration settings toggle,
 * without affecting classic subagents or normal chats.
 */
internal object TerminalNotificationRouter {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun post(
        app: Application,
        conversations: ConversationRepository,
        displayText: String,
        conversationId: String,
        isError: Boolean,
    ) {
        ioScope.launch {
            val conv = runCatching { conversations.getConversation(conversationId) }.getOrNull()
            if (conv?.origin == "orchestration") {
                val enabled = (app as? AgoraApplication)
                    ?.requireContainer()
                    ?.orchestrationSettings
                    ?.notifyOnAgentCompletion
                    ?.value == true
                if (!enabled) return@launch
                AgoraForegroundService.showOrchestrationNotification(
                    context = app,
                    agentName = conv.title,
                    responseText = displayText,
                    conversationId = conversationId,
                    isError = isError,
                )
                return@launch
            }
            AgoraForegroundService.showTerminalNotification(
                context = app,
                responseText = displayText,
                conversationId = conversationId,
                isError = isError,
                conversationTitle = conv?.title,
            )
        }
    }
}
