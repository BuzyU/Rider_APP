package com.ridervoice.ui.viewmodels

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.invites.InviteEventBus
import com.ridervoice.invites.InviteLiveEvent
import com.ridervoice.invites.InviteStreamClient
import com.ridervoice.models.InviteRespondRequest
import com.ridervoice.models.RideInvite
import com.ridervoice.network.ApiService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class InvitesInboxViewModel private constructor(
    private val apiService: ApiService,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository,
    private val inviteEventBus: InviteEventBus?,
    private val inviteStreamClient: InviteStreamClient?,
    @Suppress("UNUSED_PARAMETER") privateCtorMarker: Boolean
) : ViewModel() {

    @Inject
    constructor(
        apiService: ApiService,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository,
        inviteEventBus: InviteEventBus,
        inviteStreamClient: InviteStreamClient
    ) : this(
        apiService = apiService,
        activeRideRepository = activeRideRepository,
        inviteEventBus = inviteEventBus,
        inviteStreamClient = inviteStreamClient,
        privateCtorMarker = false
    )

    constructor(
        apiService: ApiService,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository
    ) : this(
        apiService = apiService,
        activeRideRepository = activeRideRepository,
        inviteEventBus = null,
        inviteStreamClient = null,
        privateCtorMarker = false
    )

    @VisibleForTesting
    internal var currentUserIdProvider: () -> String? = {
        runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
    }

    private val _invites = MutableStateFlow<List<RideInvite>>(emptyList())
    val invites: StateFlow<List<RideInvite>> = _invites.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _processingInviteId = MutableStateFlow<String?>(null)
    val processingInviteId: StateFlow<String?> = _processingInviteId.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    init {
        inviteEventBus?.let { bus ->
            viewModelScope.launch {
                bus.events.collect { event ->
                    when (event) {
                        is InviteLiveEvent.InviteCreated,
                        InviteLiveEvent.ForceRefresh -> loadInvites(silent = true)
                        is InviteLiveEvent.InviteAccepted -> {
                            removeInviteLocally(event.inviteId)
                        }
                        is InviteLiveEvent.InviteDeclined -> {
                            removeInviteLocally(event.inviteId)
                        }
                        is InviteLiveEvent.RoomEnded -> {
                            if (event.roomId.isNotBlank()) {
                                val updated = _invites.value.filterNot { it.roomId == event.roomId }
                                _invites.value = updated
                                bus.updatePendingCount(updated.size)
                            } else {
                                loadInvites(silent = true)
                            }
                        }
                    }
                }
            }
        }

        // Resilient fallback polling ONLY while SSE stream is disconnected (zero timer wakeups when SSE is live)
        inviteStreamClient?.let { stream ->
            viewModelScope.launch {
                stream.isStreamConnected.collectLatest { connected ->
                    if (!connected) {
                        while (isActive) {
                            delay(15_000L)
                            if (currentUserIdProvider() != null) {
                                loadInvites(silent = true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun removeInviteLocally(inviteId: String) {
        if (inviteId.isBlank()) return
        val updated = _invites.value.filterNot { it.id == inviteId }
        _invites.value = updated
        inviteEventBus?.updatePendingCount(updated.size)
    }

    fun loadInvites(silent: Boolean = false) {
        val userId = currentUserIdProvider() ?: return
        viewModelScope.launch {
            if (!silent) {
                _isLoading.value = true
                _error.value = null
            }
            try {
                val response = apiService.getPendingInvites(userId)
                if (response.isSuccessful) {
                    val deduped = (response.body() ?: emptyList()).distinctBy { it.id }
                    _invites.value = deduped
                    inviteEventBus?.updatePendingCount(deduped.size)
                    if (silent) _error.value = null
                } else if (!silent) {
                    _error.value = "Failed to load invites (${response.code()})"
                }
            } catch (e: Exception) {
                if (!silent) {
                    _error.value = e.localizedMessage ?: "Failed to load invites"
                }
            } finally {
                if (!silent) {
                    _isLoading.value = false
                }
            }
        }
    }

    fun respondToInvite(
        invite: RideInvite,
        accept: Boolean,
        onAcceptSuccess: (String) -> Unit
    ) {
        // Guard against duplicate taps on the same invite
        if (_processingInviteId.value == invite.id) return
        _processingInviteId.value = invite.id
        viewModelScope.launch {
            try {
                if (accept) {
                    val response = apiService.acceptRideInvite(invite.id)
                    val body = response.body()
                    if (response.isSuccessful && body != null) {
                        activeRideRepository.enterLobby(
                            roomId = body.roomId ?: invite.roomId,
                            name = body.roomName ?: invite.room.name,
                            isHost = false
                        )
                        activeRideRepository.applyTokenPayload(
                            com.ridervoice.models.TokenPayload(
                                token = body.token,
                                livekitUrl = body.livekitUrl,
                                roomId = body.roomId ?: invite.roomId,
                                roomName = body.roomName ?: invite.room.name,
                                lkRoomName = body.lkRoomName,
                                offlineBackupCode = body.offlineBackupCode,
                                diagnosticsEnabled = body.diagnosticsEnabled,
                                testNumber = body.testNumber
                            )
                        )
                        removeInviteLocally(invite.id)
                        onAcceptSuccess(body.roomName ?: invite.room.name)
                    } else if (response.code() == 409 || response.code() == 410) {
                        // Already handled or room ended -> clean up stale card
                        removeInviteLocally(invite.id)
                        _error.value = if (response.code() == 410) {
                            "This ride has already ended."
                        } else {
                            "This invite is no longer pending."
                        }
                    } else {
                        _error.value = "Failed to accept invite (code ${response.code()}). Please try again."
                    }
                } else {
                    val req = InviteRespondRequest(
                        inviteId = invite.id,
                        response = "DECLINED"
                    )
                    val response = apiService.respondToInvite(req)
                    if (response.isSuccessful || response.code() == 409 || response.code() == 410) {
                        removeInviteLocally(invite.id)
                    } else {
                        _error.value = "Failed to decline invite (${response.code()})"
                    }
                }
            } catch (e: Exception) {
                _error.value = e.localizedMessage ?: "Network error while responding to invite"
            } finally {
                // Always clear processing state on decline, error, or success (fixes stuck spinner bug)
                if (_processingInviteId.value == invite.id) {
                    _processingInviteId.value = null
                }
            }
        }
    }

    fun clearError() {
        _error.value = null
    }
}
