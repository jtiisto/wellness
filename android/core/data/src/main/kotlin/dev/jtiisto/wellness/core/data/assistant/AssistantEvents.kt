package dev.jtiisto.wellness.core.data.assistant

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** One-shot snackbar notices emitted by [AssistantStore] and collected at shell level. */
sealed class AssistantEvent(val message: String) {
    data object CoachPlanUpdated : AssistantEvent("Workout plan updated — syncing Coach…")
    data object AdoptedBusyTurn : AssistantEvent("Another turn is already in progress")
    data object StopUnconfirmed : AssistantEvent("Stop not yet confirmed — rechecking turn status…")
    data object ThreadDeletedRemotely : AssistantEvent("Conversation was deleted")
    data object ThreadDeleted : AssistantEvent("Conversation deleted.")
    data object ThreadUnavailableOffline : AssistantEvent("Conversation not available offline.")
    data object OfflineActionUnavailable : AssistantEvent("Server unreachable — action unavailable offline.")
    data class ErrorNotice(val detail: String) : AssistantEvent(detail)
}

/**
 * Explicit `capacity = 64` + [BufferOverflow.DROP_OLDEST] (`Channel.BUFFERED`
 * with `DROP_OLDEST` would collapse to capacity 1 in kotlinx-coroutines).
 */
class AssistantEvents {
    private val channel = Channel<AssistantEvent>(
        capacity = BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val events: Flow<AssistantEvent> = channel.receiveAsFlow()

    fun post(event: AssistantEvent) {
        channel.trySend(event)
    }

    companion object {
        const val BUFFER_CAPACITY = 64
    }
}
