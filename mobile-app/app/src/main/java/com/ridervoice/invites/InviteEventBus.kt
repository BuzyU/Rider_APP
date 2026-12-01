package com.ridervoice.invites

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Real-time ride invite events received from foreground SSE stream or background/killed FCM. */
sealed class InviteLiveEvent {
    data class InviteCreated(
        val inviteId: String,
        val roomId: String,
        val roomName: String,
        val inviterHandle: String
    ) : InviteLiveEvent()

    data class InviteAccepted(
        val inviteId: String,
        val roomId: String
    ) : InviteLiveEvent()

    data class InviteDeclined(
        val inviteId: String,
        val roomId: String
    ) : InviteLiveEvent()

    data class RoomEnded(
        val roomId: String,
        val roomName: String
    ) : InviteLiveEvent()

    object ForceRefresh : InviteLiveEvent()
}

@Singleton
class InviteEventBus @Inject constructor() {

    private val _events = MutableSharedFlow<InviteLiveEvent>(
        replay = 0,
        extraBufferCapacity = 32
    )
    val events: SharedFlow<InviteLiveEvent> = _events.asSharedFlow()

    private val _pendingInviteCount = MutableStateFlow(0)
    val pendingInviteCount: StateFlow<Int> = _pendingInviteCount.asStateFlow()

    private val _pendingNavRoute = MutableStateFlow<String?>(null)
    val pendingNavRoute: StateFlow<String?> = _pendingNavRoute.asStateFlow()

    fun emit(event: InviteLiveEvent) {
        _events.tryEmit(event)
    }

    fun updatePendingCount(count: Int) {
        _pendingInviteCount.value = count.coerceAtLeast(0)
    }

    fun emitNavRoute(route: String?) {
        val clean = route?.trim()?.takeIf { it.isNotBlank() } ?: return
        _pendingNavRoute.value = clean
    }

    fun consumeNavRoute(route: String) {
        if (_pendingNavRoute.value == route) {
            _pendingNavRoute.value = null
        }
    }
}
