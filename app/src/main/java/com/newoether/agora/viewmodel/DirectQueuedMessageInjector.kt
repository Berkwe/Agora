package com.newoether.agora.viewmodel

import android.content.Context
import com.newoether.agora.data.local.MessageEntity
import com.newoether.agora.data.repository.ConversationRepository
import com.newoether.agora.model.MessageSource
import com.newoether.agora.model.MessageStatus
import com.newoether.agora.model.Participant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Sends a single queued user message directly into the conversation without stopping, cancelling,
 * or splitting an in-flight model generation.
 *
 * - When no generation is active, delegates to normal queue draining.
 * - When a generation is active, pops the specific queued item (preventing tool-loop interruption),
 *   appends it durably to the active Run as a committed USER message, and refreshes open clients.
 */
internal class DirectQueuedMessageInjector(
    private val appContext: Context,
    private val conversations: ConversationRepository,
    private val registry: ConversationStateRegistry,
    private val clients: ChatClients,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun sendQueuedItemDirectly(conversationId: String?, queuedSendId: String) {
        conversationId ?: return
        val state = registry.getOrCreate(conversationId)
        if (!state.generating.value) {
            if (state.queuedSends.value.isNotEmpty()) {
                state.onQueueDrainRequested?.invoke(state)
            }
            return
        }
        scope.launch(ioDispatcher) {
            val queued = state.queueMutationMutex.withLock {
                state.removeQueuedSend(queuedSendId)
            } ?: return@launch

            val topology = conversations.getProviderContextTopologySnapshot(conversationId)
            val parentId = topology?.let { selectedVisibleContextMessageIds(it).lastOrNull() }
            val now = clock()
            val entity = MessageEntity(
                id = queued.id,
                conversationId = conversationId,
                parentId = parentId,
                text = queued.text,
                images = queued.preparedImages,
                thoughts = null,
                status = MessageStatus.SUCCESS,
                participant = Participant.USER,
                timestamp = now,
                attachmentMeta = queued.preparedAttachmentMetaJson,
                runId = queued.runId,
                runSequence = 0L,
                consumedAtPass = 0,
                sourceJson = MessageSource.encode(queued.source),
            )
            val commit = runCatching {
                conversations.appendLiveUserMessage(conversationId, entity, at = now)
            }.getOrNull()

            if (commit == null) {
                // Active run settled before commit; re-enqueue and let normal drain send it.
                state.queueMutationMutex.withLock { state.enqueueSend(queued) }
                if (!state.generating.value) {
                    state.onQueueDrainRequested?.invoke(state)
                }
                return@launch
            }

            if (clients.isConversationOpen(conversationId)) {
                val committedUi = commit.messages.associate { it.id to it.toUiChatMessage(appContext) }
                val allMessages = conversations
                    .getMessageTopologySnapshot(conversationId)
                    .map { row -> committedUi[row.id] ?: row.toUiChatMessageStub() }
                clients.replaceGraph(
                    conversationId = conversationId,
                    allMessages = allMessages,
                    selectedChildren = commit.messageSelections,
                )
                clients.effectTargets(conversationId, origin = null).forEach { client ->
                    client.requestScrollToBottomAfter(conversationId, queued.id, attachedOnly = false)
                }
            }
        }
    }
}
