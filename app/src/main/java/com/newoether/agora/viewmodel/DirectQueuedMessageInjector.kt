package com.newoether.agora.viewmodel

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Interrupts an in-flight generation (if any) and immediately sends a queued user message
 * so the model receives the user's note and continues right away.
 *
 * - Moves [queuedSendId] to the front of the conversation's queue so it is delivered first.
 * - When a generation is active, requests a clean Stop via [stopGeneration]; once the stopped
 *   run settles, `finishStopFinalization` (and the fallback check below) drains the queue
 *   immediately so the agent continues with the queued message.
 * - When no generation is active, triggers immediate queue drain.
 */
internal class DirectQueuedMessageInjector(
    private val registry: ConversationStateRegistry,
    private val stopGeneration: suspend (conversationId: String, origin: ChatClient) -> Unit,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun sendQueuedItemDirectly(
        conversationId: String?,
        queuedSendId: String,
        origin: ChatClient,
    ) {
        conversationId ?: return
        val state = registry.getOrCreate(conversationId)
        scope.launch(ioDispatcher) {
            val found = state.queueMutationMutex.withLock {
                val current = state.queuedSends.value
                if (current.none { it.id == queuedSendId }) return@withLock false
                if (current.firstOrNull()?.id != queuedSendId) {
                    val target = state.removeQueuedSend(queuedSendId) ?: return@withLock false
                    val others = current.filter { it.id != queuedSendId }
                        .mapNotNull { state.removeQueuedSend(it.id) }
                    state.enqueueSend(target)
                    others.forEach(state::enqueueSend)
                }
                true
            }
            if (!found) return@launch

            if (state.generating.value) {
                runCatching { stopGeneration(conversationId, origin) }
            }
            if (!state.generating.value && state.queuedSends.value.isNotEmpty()) {
                state.onQueueDrainRequested?.invoke(state)
            }
        }
    }
}
