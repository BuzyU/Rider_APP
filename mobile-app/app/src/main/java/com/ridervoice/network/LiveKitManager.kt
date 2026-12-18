package com.ridervoice.network

import android.content.Context
import android.util.Log
import com.ridervoice.audio.AudioDevice
import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.AudioProfile
import com.ridervoice.audio.RouteType
import com.ridervoice.audio.RouterState
import com.ridervoice.audio.VoxEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.annotation.VisibleForTesting
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.events.DisconnectReason
import io.livekit.android.AudioOptions
import com.google.gson.Gson
import com.ridervoice.models.RiderLocation
import com.ridervoice.services.LocationPolicy
import com.ridervoice.diagnostics.models.StatsSnapshot
import com.ridervoice.diagnostics.models.OutboundAudioStats
import com.ridervoice.diagnostics.models.InboundRiderStats
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.state.AppEvents
import livekit.org.webrtc.RTCStatsReport
import livekit.org.webrtc.RTCStats
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

data class InRideSosAlert(
    val alertId: String,
    val callsign: String,
    val lat: Double?,
    val lng: Double?,
    val timestamp: Long
)

@Singleton
class LiveKitManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioDeviceRouter: AudioDeviceRouter,
    private val voxEngine: VoxEngine,
    private val apiService: ApiService,
    private val activeRideRepository: ActiveRideRepository,
    private val appEvents: AppEvents
) {
    private val TAG = "LiveKitManager"

    @Volatile
    private var voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager? = null

    @Inject
    internal fun attachAnnouncementManager(mgr: com.ridervoice.announcements.VoiceAnnouncementManager) {
        voiceAnnouncementManager = mgr
        voxEngine.onHowlingFeedbackAlert = {
            mgr.announce(
                com.ridervoice.announcements.AnnouncementEvent.FeedbackMuted,
                isDeafened = _deafened.value
            )
        }
    }

    private var room: Room? = null
    @Volatile private var localAudioTrack: LocalAudioTrack? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var republishJob: Job? = null

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _participants = MutableStateFlow<List<com.ridervoice.models.Participant>>(emptyList())
    val participants: StateFlow<List<com.ridervoice.models.Participant>> = _participants

    private val _remoteLocations = MutableStateFlow<Map<String, RiderLocation>>(emptyMap())
    val remoteLocations: StateFlow<Map<String, RiderLocation>> = _remoteLocations

    private val _activeSpeaker = MutableStateFlow<String?>(null)
    val activeSpeaker: StateFlow<String?> = _activeSpeaker

    private val _isMicEnabled = MutableStateFlow(false)
    val isMicEnabled: StateFlow<Boolean> = _isMicEnabled

    private val _deafened = MutableStateFlow(false)
    val deafened: StateFlow<Boolean> = _deafened

    private val _isUserMuted = MutableStateFlow(false)
    val isUserMuted: StateFlow<Boolean> = _isUserMuted

    private val _convoyEnded = MutableStateFlow(false)
    val convoyEnded: StateFlow<Boolean> = _convoyEnded.asStateFlow()

    private val _removedFromConvoy = MutableStateFlow(false)
    val removedFromConvoy: StateFlow<Boolean> = _removedFromConvoy.asStateFlow()
    val duplicateIdentity: kotlinx.coroutines.flow.SharedFlow<String> get() = appEvents.duplicateIdentity

    private val _roomFault = kotlinx.coroutines.flow.MutableSharedFlow<com.ridervoice.state.RoomFault>(replay = 0, extraBufferCapacity = 1)
    val roomFault: kotlinx.coroutines.flow.SharedFlow<com.ridervoice.state.RoomFault> = _roomFault.asSharedFlow()

    private val _inRideSosAlert = MutableStateFlow<InRideSosAlert?>(null)
    val inRideSosAlert: StateFlow<InRideSosAlert?> = _inRideSosAlert.asStateFlow()

    private val _convoyRoute = MutableStateFlow<com.ridervoice.models.ConvoyRoute?>(null)
    val convoyRoute: StateFlow<com.ridervoice.models.ConvoyRoute?> = _convoyRoute.asStateFlow()

    private val processedAlertIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile var silentProbeMode: Boolean = false
        private set

    @Volatile private var roomIdentityVerified: Boolean = false
    @Volatile private var duckingActive: Boolean = false
    @Volatile private var announcedRideStarted: Boolean = false
    private val networkRestoreLock = Any()
    @Volatile private var networkRestoreJob: Job? = null
    @Volatile private var promoteJob: Job? = null

    private fun currentRemoteVolume(): Double = when {
        _deafened.value -> 0.0
        duckingActive -> 0.25
        else -> 1.0
    }

    /** Temporarily ducks remote LiveKit voice volume while a local voice announcement plays. */
    fun setDucking(active: Boolean) {
        if (duckingActive == active) return
        duckingActive = active
        ensureRemoteAudioTracksEnabled()
    }

    fun setSilentProbeMode(enabled: Boolean) {
        silentProbeMode = enabled
        if (enabled) {
            // Release hardware mic/routing ownership immediately while preserving the room session for recovery.
            promoteJob?.cancel()
            promoteJob = null
            deviceJob?.cancel()
            deviceJob = null
            republishJob?.cancel()
            republishJob = null
            pendingRouteDevice = null
            pendingRouteRepublishJob?.cancel()
            pendingRouteRepublishJob = null
            isPttPressed = false
            voiceGateOpen = false
            txGateBusy.value = false
            voxEngine.setRemotePlaybackActive(false)
            voxEngine.stop()
            audioDeviceRouter.stop()
            silenceRemoteAudioTracks()
            val existingTrack = localAudioTrack
            localAudioTrack = null
            lastOptions = null
            _isMicEnabled.value = false
            existingTrack?.let { old ->
                old.enabled = false
                runCatching { old.stopPrewarm() }
                runCatching { old.stop() }
            }
            // Always serialize teardown on publishMutex even if existingTrack was null so any
            // in-flight publishAudioTrack() that finishes concurrently is cleaned up immediately.
            scope.launch {
                publishMutex.withLock {
                    existingTrack?.let { old ->
                        runCatching { room?.localParticipant?.unpublishTrack(old) }
                        runCatching { old.dispose() }
                    }
                    if (silentProbeMode) {
                        localAudioTrack?.let { lateTrack ->
                            lateTrack.enabled = false
                            runCatching { room?.localParticipant?.unpublishTrack(lateTrack) }
                            runCatching { lateTrack.stopPrewarm() }
                            runCatching { lateTrack.stop() }
                            runCatching { lateTrack.dispose() }
                            localAudioTrack = null
                        }
                        _isMicEnabled.value = false
                        silenceRemoteAudioTracks()
                    }
                }
            }
        }
    }

    fun promoteFromSilentProbeToAudio() {
        silentProbeMode = false
        reconcilePresence()
        if (_connectionState.value != ConnectionState.CONNECTED) return
        val sessionId = currentSessionId
        promoteJob?.cancel()
        promoteJob = scope.launch {
            if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED || sessionId != currentSessionId) return@launch
            startAudioRoutingAndCollectors()
            withTimeoutOrNull(5000) {
                audioDeviceRouter.routerState.first { state ->
                    state == RouterState.ACTIVE || state == RouterState.FAILED
                }
            }
            if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED || sessionId != currentSessionId) return@launch
            publishAudioTrack(audioDeviceRouter.activeDevice.value, force = true)
            if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED || sessionId != currentSessionId) return@launch
            ensureRemoteAudioTracksEnabled()
            startVoxSafely(sessionId)
        }
    }

    private fun startAudioRoutingAndCollectors() {
        audioDeviceRouter.start()
        voxEngine.onMicStateChange = { open -> onVoiceGate(open) }
        voxEngine.onPttOverrideCleared = {
            isPttPressed = false
            txGateBusy.value = voiceGateOpen
        }
        audioDeviceRouter.onFocusRegained = { restartVox() }

        var lastBtConnected = audioDeviceRouter.activeDevice.value is AudioDevice.BluetoothSco
        deviceJob?.cancel()
        deviceJob = audioDeviceRouter.activeDevice
            .drop(1)
            .distinctUntilChanged()
            .debounce(400)
            .onEach { device ->
                val isBtNow = device is AudioDevice.BluetoothSco
                if (isBtNow != lastBtConnected) {
                    lastBtConnected = isBtNow
                    voiceAnnouncementManager?.announce(
                        com.ridervoice.announcements.AnnouncementEvent.BluetoothChanged(connected = isBtNow),
                        isDeafened = _deafened.value
                    )
                }
                scope.launch {
                    applyRouteOptions(device)
                    voxEngine.updatePreferredDevice()
                }
            }
            .launchIn(scope)

        republishJob?.cancel()
        republishJob = scope.launch {
            audioDeviceRouter.republishRequests.collect {
                applyRouteOptions(audioDeviceRouter.activeDevice.value)
                voxEngine.updatePreferredDevice()
            }
        }
    }

    var onP2pPingResult: ((peer: String, rttMs: Long) -> Unit)? = null
    private var pingJob: Job? = null

    fun dismissInRideSos() {
        _inRideSosAlert.value = null
    }

    fun signalConvoyEnded() {
        _convoyEnded.value = true
    }

    fun resetConvoyEnded() {
        _convoyEnded.value = false
        _removedFromConvoy.value = false
    }

    fun resetRemovedFromConvoy() {
        _removedFromConvoy.value = false
    }

    fun broadcastConvoyEnded(roomName: String) {
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", "CONVOY_ENDED")
                    put("roomName", roomName)
                }.toString().toByteArray(Charsets.UTF_8)
                room?.localParticipant?.publishData(payload)
            } catch (e: Exception) {
                Log.w(TAG, "broadcastConvoyEnded: ${e.message}")
            }
        }
    }

    @Volatile private var currentAudioDevice: AudioDevice? = null

    @Volatile var noiseSuppressionEnabled: Boolean = true
        set(value) {
            val changed = field != value
            field = value
            if (changed) {
                currentAudioDevice?.let { dev ->
                    applyRouteOptions(dev)
                }
            }
        }

    private val micMutex = Mutex()
    private val publishMutex = Mutex()

    @Volatile private var voiceGateOpen = false
    @Volatile private var userMuted = false

    private var deviceJob: Job? = null
    private var eventsJob: Job? = null
    private var lastOptions: LocalAudioTrackOptions? = null

    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0
    private val MAX_RECONNECT_ATTEMPTS = 10
    private var lastUrl = ""
    private var lastToken = ""
    @Volatile var currentRoomId: String? = null
        private set
    @Volatile var expectedLkRoomName: String? = null
        private set
    @Volatile private var blockedRoomId: String? = null
    private val sessionCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile var currentSessionId: Long = 0L
        private set
    private val abortedSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private var tokenProvider: (suspend () -> String)? = null

    private var lastBroadcastLoc: RiderLocation? = null
    private var lastBroadcastTime: Long = 0L

    private val gson = Gson()

    @VisibleForTesting
    internal var roomFactory: (Context, LiveKitOverrides) -> Room = { ctx, overrides ->
        LiveKit.create(appContext = ctx, overrides = overrides)
    }

    suspend fun connect(
        url: String,
        roomId: String,
        tokenProvider: suspend () -> String,
        expectedLkRoomName: String? = null
    ) {
        if (roomId.isBlank()) {
            com.ridervoice.utils.RvLog.e(TAG, "Cannot connect with blank roomId")
            return
        }

        when {
            _connectionState.value in setOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING) && currentRoomId == roomId -> return
            _connectionState.value in setOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING, ConnectionState.RECONNECTING) -> disconnect()
        }
        reconnectJob?.cancel()
        val sessionId = sessionCounter.incrementAndGet()
        currentSessionId = sessionId
        riderPresence.reset()
        currentRoomId = roomId
        this.expectedLkRoomName = expectedLkRoomName?.takeIf { it.isNotBlank() }
            ?: activeRideRepository.state.value?.takeIf { it.roomId == roomId }?.lkRoomName?.takeIf { it.isNotBlank() }
        this.tokenProvider = tokenProvider
        lastUrl = url
        reconnectAttempts = 0
        blockedRoomId = null
        _convoyEnded.value = false
        _removedFromConvoy.value = false

        val token = try {
            tokenProvider()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            if (sessionId == currentSessionId && _connectionState.value == ConnectionState.CONNECTING) {
                _connectionState.value = ConnectionState.DISCONNECTED
            }
            throw ce
        } catch (e: Exception) {
            com.ridervoice.utils.RvLog.e(TAG, "Failed to retrieve token: ${e.message}")
            if (sessionId == currentSessionId) {
                val msg = e.message ?: ""
                val terminalMembershipError = msg.contains("REMOVED", ignoreCase = true) ||
                    msg.contains("NOT_A_MEMBER", ignoreCase = true) ||
                    msg.contains("ENDED", ignoreCase = true)
                if (terminalMembershipError) {
                    abortConnection(
                        sessionId = sessionId,
                        fault = com.ridervoice.state.RoomFault.TransientNetwork(
                            message = "Failed to retrieve token: ${e.message}",
                            cause = e
                        )
                    )
                } else {
                    // Never wipe ActiveRideRepository on transient IOException/timeout; keep ride alive
                    // so MeshAutoSwitchManager can fail over to offline mesh and reconnect later.
                    _connectionState.value = ConnectionState.FAILED
                    if (!silentProbeMode) {
                        scheduleReconnect()
                    }
                }
            }
            return
        }
        if (sessionId != currentSessionId) return
        lastToken = token
        connectInternal(url, token, sessionId)
    }

    @OptIn(FlowPreview::class)
    private suspend fun connectInternal(url: String, token: String, sessionId: Long) {
        if (sessionId != currentSessionId) return
        val currRoomId = currentRoomId ?: return

        var expected = expectedLkRoomName?.takeIf { it.isNotBlank() }
            ?: activeRideRepository.state.value?.takeIf { it.roomId == currRoomId }?.lkRoomName?.takeIf { it.isNotBlank() }

        // If expected is missing and currRoomId is present, query getLobbyStatus to resolve canonical lkRoomName
        if (expected.isNullOrBlank()) {
            val maxRetries = 2
            for (attempt in 0..maxRetries) {
                if (sessionId != currentSessionId) return
                try {
                    val statusRes = apiService.getLobbyStatus(currRoomId)
                    if (statusRes.isSuccessful) {
                        val body = statusRes.body()
                        val lkName = body?.lkRoomName
                        if (!lkName.isNullOrBlank()) {
                            expected = lkName
                            this.expectedLkRoomName = expected
                            break
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    com.ridervoice.utils.RvLog.w(TAG, "getLobbyStatus attempt $attempt failed: ${e.message}")
                }
                if (attempt < maxRetries) {
                    delay(250L * (attempt + 1))
                }
            }
        }

        // P0-A: Fail-closed if expected canonical identity cannot be verified
        if (expected.isNullOrBlank()) {
            com.ridervoice.utils.RvLog.e(TAG, "Cannot verify room identity: unable to resolve canonical lkRoomName for roomId '$currRoomId'")
            if (silentProbeMode) {
                // Never destroy an active offline ride on a transient silent-probe lookup failure.
                if (sessionId == currentSessionId) {
                    _connectionState.value = ConnectionState.FAILED
                }
            } else {
                abortConnection(
                    sessionId = sessionId,
                    fault = com.ridervoice.state.RoomFault.ConfirmedRoomMismatch(
                        intendedRoomId = currRoomId,
                        expectedLkRoomName = null,
                        actualRoomName = null,
                        reason = "Unable to resolve canonical room identity for roomId '$currRoomId'"
                    )
                )
            }
            return
        }

        // P1-A (RV-004): Pre-connect verification against token JWT room claim
        val jwtRoom = com.ridervoice.utils.JwtRoomClaimDecoder.extractRoomName(token)
        if (jwtRoom.isNullOrBlank()) {
            com.ridervoice.utils.RvLog.e(TAG, "PRE-CONNECT TOKEN ERROR: Token lacks a verifiable room claim for roomId $currRoomId")
            abortConnection(
                sessionId = sessionId,
                fault = com.ridervoice.state.RoomFault.ConfirmedRoomMismatch(
                    intendedRoomId = currRoomId,
                    expectedLkRoomName = expected,
                    actualRoomName = null,
                    reason = "Token has missing, malformed, or undecodable room claim"
                )
            )
            return
        }

        if (jwtRoom != expected) {
            com.ridervoice.utils.RvLog.e(TAG, "PRE-CONNECT ROOM IDENTITY MISMATCH! expected=$expected jwtRoom=$jwtRoom roomId=$currRoomId")
            abortConnection(
                sessionId = sessionId,
                fault = com.ridervoice.state.RoomFault.ConfirmedRoomMismatch(
                    intendedRoomId = currRoomId,
                    expectedLkRoomName = expected,
                    actualRoomName = jwtRoom,
                    reason = "Token room '$jwtRoom' does not match expected canonical room '$expected'"
                )
            )
            return
        }

        if (sessionId != currentSessionId) return

        _connectionState.value = ConnectionState.CONNECTING

        eventsJob?.cancel()
        runCatching { room?.disconnect() }
        runCatching { room?.release() }
        room = null
        localAudioTrack = null
        lastOptions = null

        if (!silentProbeMode) {
            startAudioRoutingAndCollectors()
        }

        try {
            val newRoom = roomFactory(
                context,
                LiveKitOverrides(
                    audioOptions = AudioOptions(
                        audioHandler = NoAudioHandler(),
                        javaAudioDeviceModuleCustomizer = { builder ->
                            builder.setSamplesReadyCallback { audioSamples ->
                                val data = audioSamples.data
                                if (sessionId == currentSessionId && !silentProbeMode && data != null && data.isNotEmpty()) {
                                    voxEngine.onTxFrame(data, audioSamples.sampleRate)
                                }
                            }
                            val (hwAec, hwNs) = resolveHardwareAudioEffects(audioDeviceRouter.activeDevice.value)
                            builder.setUseHardwareAcousticEchoCanceler(hwAec)
                            builder.setUseHardwareNoiseSuppressor(hwNs)
                        }
                    )
                )
            )
            if (sessionId != currentSessionId) {
                runCatching { newRoom.disconnect() }
                runCatching { newRoom.release() }
                return
            }
            room = newRoom
            eventsJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                newRoom.events.collect { event -> handleEvent(event) }
            }

            roomIdentityVerified = false
            // Connect with autoSubscribe = false (Prompt 4.D)
            newRoom.connect(
                url = url,
                token = token,
                options = ConnectOptions(autoSubscribe = false)
            )

            if (sessionId != currentSessionId) {
                runCatching { newRoom.disconnect() }
                runCatching { newRoom.release() }
                return
            }

            // P0-B: Verify connected room name before declaring CONNECTED or publishing audio
            val actualRoomName = newRoom.name
            if (actualRoomName != expected) {
                com.ridervoice.utils.RvLog.e(TAG, "ROOM IDENTITY MISMATCH! expected=$expected actual=$actualRoomName roomId=$currentRoomId")
                abortConnection(
                    sessionId = sessionId,
                    fault = com.ridervoice.state.RoomFault.ConfirmedRoomMismatch(
                        intendedRoomId = currentRoomId ?: "",
                        expectedLkRoomName = expected,
                        actualRoomName = actualRoomName,
                        reason = "Connected room '$actualRoomName' does not match expected canonical room '$expected'"
                    )
                )
                return
            }
            roomIdentityVerified = true

            if (sessionId != currentSessionId) {
                runCatching { newRoom.disconnect() }
                runCatching { newRoom.release() }
                return
            }

            if (!silentProbeMode) {
                withTimeoutOrNull(5000) {
                    audioDeviceRouter.routerState.first { state ->
                        state == RouterState.ACTIVE || state == RouterState.FAILED
                    }
                }

                if (sessionId != currentSessionId) {
                    runCatching { newRoom.disconnect() }
                    runCatching { newRoom.release() }
                    return
                }

                publishAudioTrack(audioDeviceRouter.activeDevice.value, force = true)

                if (sessionId != currentSessionId) {
                    runCatching { newRoom.disconnect() }
                    runCatching { newRoom.release() }
                    return
                }
            }

            _connectionState.value = ConnectionState.CONNECTED
            reconnectAttempts = 0
            updateParticipantList()
            reconcilePresence()
            if (!silentProbeMode) {
                voiceAnnouncementManager?.warmUpCommonPhrases()
                if (!announcedRideStarted) {
                    announcedRideStarted = true
                    voiceAnnouncementManager?.announce(
                        com.ridervoice.announcements.AnnouncementEvent.RideStarted,
                        isDeafened = _deafened.value
                    )
                }
                ensureRemoteAudioTracksEnabled()
                startVoxSafely(sessionId)
            }

        } catch (ce: kotlinx.coroutines.CancellationException) {
            if (sessionId == currentSessionId) {
                promoteJob?.cancel()
                promoteJob = null
                deviceJob?.cancel()
                deviceJob = null
                republishJob?.cancel()
                republishJob = null
                pendingRouteDevice = null
                pendingRouteRepublishJob?.cancel()
                pendingRouteRepublishJob = null
                eventsJob?.cancel()
                eventsJob = null
                isPttPressed = false
                voiceGateOpen = false
                txGateBusy.value = false
                voxEngine.setRemotePlaybackActive(false)
                voxEngine.stop()
                audioDeviceRouter.stop()
                val oldTrack = localAudioTrack
                localAudioTrack = null
                lastOptions = null
                _isMicEnabled.value = false
                oldTrack?.let { old ->
                    old.enabled = false
                    runCatching { old.stopPrewarm() }
                    runCatching { old.stop() }
                    runCatching { old.dispose() }
                }
                runCatching { room?.disconnect() }
                runCatching { room?.release() }
                room = null
                roomIdentityVerified = false
                _connectionState.value = ConnectionState.DISCONNECTED
            }
            throw ce
        } catch (e: Exception) {
            if (sessionId == currentSessionId) {
                val errMsg = e.message ?: ""
                com.ridervoice.utils.RvLog.w("LK", "state=FAILED reason=$errMsg attempt=$reconnectAttempts room=$currentRoomId")
                // If LiveKit expired the empty room (10m emptyTimeout) while our cached 30m JWT is still valid,
                // invalidate the cached token so the next reconnect calls backend to re-provision the room/token.
                if (isRoomNotFoundError(errMsg)) {
                    activeRideRepository.invalidateCachedToken(currentRoomId)
                    lastToken = ""
                }
                _connectionState.value = ConnectionState.FAILED
                scheduleReconnect()
            }
        }
    }

    private suspend fun startVoxSafely(sessionId: Long = currentSessionId) {
        if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED || sessionId != currentSessionId) return
        withTimeoutOrNull(5000) {
            audioDeviceRouter.routerState.first { it == RouterState.ACTIVE }
        }
        if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED || sessionId != currentSessionId) return
        delay(150)
        if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED || sessionId != currentSessionId) return
        try {
            voxEngine.start()
        } catch (e: Exception) {
            Log.e(TAG, "VOX start fallback: ${e.message}")
        }
    }

    private fun restartVox() {
        if (silentProbeMode || _connectionState.value != ConnectionState.CONNECTED) return
        scope.launch {
            voxEngine.updatePreferredDevice()
        }
    }

    fun onVoiceGate(open: Boolean) {
        voiceGateOpen = open
        txGateBusy.value = isPttPressed || voiceGateOpen
        scope.launch { applyMic() }
    }

    fun setUserMuted(m: Boolean) {
        userMuted = m
        _isUserMuted.value = m
        scope.launch { applyMic() }
    }

    fun announceMicState(muted: Boolean, isDeafened: Boolean = _deafened.value) {
        voiceAnnouncementManager?.announce(
            com.ridervoice.announcements.AnnouncementEvent.MicStateChanged(muted = muted),
            isDeafened = isDeafened
        )
    }

    @Volatile var disableAutoGainForVox: Boolean = true

    private suspend fun applyMic() {
        if (silentProbeMode) return
        if (room?.localParticipant == null) return
        if (localAudioTrack == null) {
            if (_connectionState.value == ConnectionState.CONNECTED) {
                publishAudioTrack(audioDeviceRouter.activeDevice.value, force = true)
            }
            return
        }
        micMutex.withLock {
            // A handoff, mute or VOX close may have happened while the previous track was busy.
            if (silentProbeMode) return@withLock
            val track = localAudioTrack ?: return@withLock
            val want = voiceGateOpen && !userMuted && !_deafened.value
            track.enabled = want
            _isMicEnabled.value = want
        }
    }

    private suspend fun publishAudioTrack(device: AudioDevice, force: Boolean = false) {
        if (silentProbeMode) return
        currentAudioDevice = device
        voxEngine.setSpeakerRoute(device is AudioDevice.Speakerphone)
        val published = publishMutex.withLock {
            if (silentProbeMode) return@withLock false
            val lp = room?.localParticipant ?: return@withLock false
            val opts = buildAudioTrackOptions(device)
            if (!force && localAudioTrack != null && opts == lastOptions) return@withLock false

            lp.audioTrackCaptureDefaults = opts

            localAudioTrack?.let { old ->
                runCatching { lp.unpublishTrack(old) }
                runCatching { old.stopPrewarm() }
                runCatching { old.stop() }
                runCatching { old.dispose() }
            }
            localAudioTrack = null

            val track = try {
                lp.createAudioTrack(name = "microphone", options = opts).also {
                    runCatching { it.prewarm() }
                    runCatching { it.start() }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                null
            } ?: return@withLock false

            val profile = AudioProfile.forRoute(
                route = resolveRouteType(device),
                filterLevel = noiseFilterLevel,
                voxActive = disableAutoGainForVox
            )
            voxEngine.setOpenRatio(profile.voxOpenRatio)
            val ok = try {
                lp.publishAudioTrack(
                    track,
                    AudioTrackPublishOptions(
                        dtx = profile.dtx,
                        red = false,
                        audioBitrate = profile.bitrate
                    )
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                runCatching { track.stopPrewarm() }
                runCatching { track.stop() }
                runCatching { track.dispose() }
                throw ce
            } catch (e: Exception) {
                false
            }
            if (ok) {
                if (silentProbeMode) {
                    runCatching { lp.unpublishTrack(track) }
                    runCatching { track.stopPrewarm() }
                    runCatching { track.stop() }
                    runCatching { track.dispose() }
                    false
                } else {
                    localAudioTrack = track
                    lastOptions = opts
                    lastPublishTime = System.currentTimeMillis()
                    track.enabled = voiceGateOpen && !userMuted && !_deafened.value
                    _isMicEnabled.value = track.enabled
                    true
                }
            } else {
                runCatching { track.stopPrewarm() }
                runCatching { track.stop() }
                runCatching { track.dispose() }
                false
            }
        }
        if (published) scope.launch { applyMic() }
    }

    @Volatile var noiseFilterLevel: com.ridervoice.audio.NoiseFilterLevel =
        com.ridervoice.audio.NoiseFilterLevel.MEDIUM

    internal fun resolveRouteType(device: AudioDevice?): RouteType = when (device) {
        is AudioDevice.BluetoothSco -> RouteType.BT_SCO
        is AudioDevice.WiredHeadset, is AudioDevice.UsbAudio -> RouteType.WIRED
        else -> RouteType.PHONE
    }

    internal fun resolveHardwareAudioEffects(device: AudioDevice? = currentAudioDevice): Pair<Boolean, Boolean> {
        val profile = AudioProfile.forRoute(
            route = resolveRouteType(device),
            filterLevel = noiseFilterLevel,
            voxActive = disableAutoGainForVox
        )
        return Pair(profile.echoCancellation, profile.noiseSuppression && noiseSuppressionEnabled)
    }

    private fun buildAudioTrackOptions(device: AudioDevice): LocalAudioTrackOptions {
        val profile = AudioProfile.forRoute(
            route = resolveRouteType(device),
            filterLevel = noiseFilterLevel,
            voxActive = disableAutoGainForVox
        )
        return LocalAudioTrackOptions(
            noiseSuppression = profile.noiseSuppression && noiseSuppressionEnabled,
            echoCancellation = profile.echoCancellation,
            autoGainControl = profile.autoGain && !disableAutoGainForVox,
            highPassFilter = profile.highPassHz > 0f,
            typingNoiseDetection = false
        )
    }

    @Volatile private var isPttPressed = false
    @Volatile private var lastPublishTime = 0L
    @Volatile private var pendingRouteDevice: AudioDevice? = null
    private var pendingRouteRepublishJob: Job? = null
    private val txGateBusy = MutableStateFlow(false)

    fun applyRouteOptions(device: AudioDevice) {
        currentAudioDevice = device
        voxEngine.setSpeakerRoute(device is AudioDevice.Speakerphone)
        val routeType = resolveRouteType(device)
        voxEngine.setOpenRatio(
            AudioProfile.forRoute(
                route = routeType,
                filterLevel = noiseFilterLevel,
                voxActive = disableAutoGainForVox
            ).voxOpenRatio
        )
        val newOptions = buildAudioTrackOptions(device)
        com.ridervoice.utils.RvLog.vox(
            "route_audio device=${device.javaClass.simpleName} aec=${newOptions.echoCancellation} ns=${newOptions.noiseSuppression} agc=${newOptions.autoGainControl}"
        )
        val currentTrack = localAudioTrack
        val now = System.currentTimeMillis()

        if (currentTrack == null) {
            scope.launch { publishAudioTrack(device, force = false) }
            return
        }

        if (newOptions == lastOptions) {
            // A transient headset route may disappear before the rider finishes speaking.
            pendingRouteDevice = null
            currentTrack.enabled = voiceGateOpen && !userMuted && !_deafened.value
            _isMicEnabled.value = currentTrack.enabled
            return
        }

        val elapsed = now - lastPublishTime
        if (!isPttPressed && !voiceGateOpen && elapsed >= 3000L) {
            pendingRouteDevice = null
            pendingRouteRepublishJob?.cancel()
            lastPublishTime = now
            com.ridervoice.utils.RvLog.recordRouteRepublish("executed", device.javaClass.simpleName, "immediate")
            scope.launch { publishAudioTrack(device, force = true) }
        } else {
            pendingRouteDevice = device
            val remainingMs = (3000L - elapsed).coerceAtLeast(0L)
            com.ridervoice.utils.RvLog.recordRouteRepublish(
                "deferred",
                device.javaClass.simpleName,
                "ptt=$isPttPressed vox=$voiceGateOpen cooldownRemaining=$remainingMs"
            )
            schedulePendingRouteRepublish()
        }
    }

    private fun schedulePendingRouteRepublish() {
        if (pendingRouteDevice == null || pendingRouteRepublishJob?.isActive == true) return
        pendingRouteRepublishJob = scope.launch {
            while (isActive) {
                if (pendingRouteDevice == null) break
                val remaining = 3000L - (System.currentTimeMillis() - lastPublishTime)
                if (remaining > 0L) {
                    delay(remaining)
                    continue
                }
                if (isPttPressed || voiceGateOpen) {
                    // Only VOX and PTT writers own the gate. Writing true here can overwrite a
                    // simultaneous close and strand the headset change until the next utterance.
                    withTimeoutOrNull(500L) {
                        txGateBusy.first { !it && !isPttPressed && !voiceGateOpen }
                    }
                    continue
                }
                val finalDevice = pendingRouteDevice ?: break
                pendingRouteDevice = null
                lastPublishTime = System.currentTimeMillis()
                com.ridervoice.utils.RvLog.recordRouteRepublish("executed", finalDevice.javaClass.simpleName, "deferred_flush")
                publishAudioTrack(finalDevice, force = true)
                break
            }
        }
    }

    fun onPttPressed(pressed: Boolean) {
        isPttPressed = pressed
        txGateBusy.value = isPttPressed || voiceGateOpen
        voxEngine.setPttOverride(pressed)
    }

    fun setDeafened(d: Boolean) {
        _deafened.value = d
        if (d) {
            voxEngine.setRemotePlaybackActive(false)
        }
        applyDeafen()
        scope.launch { applyMic() }
    }

    private fun silenceRemoteAudioTracks() {
        room?.remoteParticipants?.values?.forEach { p ->
            p.trackPublications.values
                .filter { it.kind == Track.Kind.AUDIO }
                .forEach { pub ->
                    (pub.track as? RemoteAudioTrack)?.let { remoteTrack ->
                        remoteTrack.setVolume(0.0)
                        remoteTrack.enabled = false
                    }
                }
        }
    }

    private fun ensureRemoteAudioTracksEnabled() {
        val state = _connectionState.value
        val canSubscribe = roomIdentityVerified && (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING)
        if (silentProbeMode) {
            silenceRemoteAudioTracks()
            return
        }
        if (!canSubscribe) return
        val v = currentRemoteVolume()
        room?.remoteParticipants?.values?.forEach { p ->
            // Read synchronous trackPublications directly (SDK 2.25.3 audioTrackPublications is an async StateFlow initialized to emptyList())
            val audioPubs = p.trackPublications.values.filter { it.kind == Track.Kind.AUDIO }
            audioPubs.forEach { pub ->
                (pub as? RemoteTrackPublication)?.let { remotePub ->
                    if (!remotePub.subscribed) {
                        remotePub.setSubscribed(true)
                    }
                }
                (pub.track as? RemoteAudioTrack)?.let { remoteTrack ->
                    remoteTrack.enabled = true
                    remoteTrack.setVolume(v)
                }
            }
        }
    }

    private fun applyDeafen() {
        if (silentProbeMode) {
            silenceRemoteAudioTracks()
        } else {
            ensureRemoteAudioTracksEnabled()
        }
    }

    private val riderPresence = RiderPresence()

    @Synchronized
    private fun reconcilePresence(joinedId: String? = null, name: String? = null, leftId: String? = null) {
        if (silentProbeMode || !roomIdentityVerified || _connectionState.value != ConnectionState.CONNECTED) return
        val remotes = room?.remoteParticipants?.values ?: return
        val snapshot = remotes.mapNotNull { p -> p.identity?.value?.let { it to p.name } }.toMap().toMutableMap()
        // SDK event delivery can race updates to remoteParticipants.
        if (joinedId != null) snapshot[joinedId] = name ?: snapshot[joinedId]
        if (leftId != null) snapshot.remove(leftId)
        for (change in riderPresence.update(snapshot)) {
            voiceAnnouncementManager?.announceRiderPresence(
                change.connected, "$currentSessionId:${change.id}", change.name, _deafened.value
            )
        }
    }

    @VisibleForTesting
    internal fun handleEvent(event: RoomEvent) {
        if (event.room != this.room) return
        when (event) {
            is RoomEvent.ParticipantConnected -> {
                updateParticipantList()
                ensureRemoteAudioTracksEnabled()
                // Belt-and-suspenders re-check after remote participant's initial track publication settles
                val sessionId = currentSessionId
                scope.launch {
                    delay(350L)
                    if (sessionId == currentSessionId && !silentProbeMode) {
                        ensureRemoteAudioTracksEnabled()
                    }
                }
                reconcilePresence(event.participant.identity?.value, event.participant.name)
            }
            is RoomEvent.ParticipantDisconnected -> {
                updateParticipantList()
                val disconnectedId = event.participant.identity?.value
                if (disconnectedId != null && _activeSpeaker.value == disconnectedId) {
                    _activeSpeaker.value = null
                    voxEngine.setRemotePlaybackActive(false)
                }
                if (disconnectedId != null) {
                    _remoteLocations.update { it - disconnectedId }
                }
                reconcilePresence(leftId = disconnectedId)
            }
            is RoomEvent.TrackSubscribed -> {
                (event.track as? RemoteAudioTrack)?.let { remoteTrack ->
                    if (silentProbeMode) {
                        remoteTrack.setVolume(0.0)
                        remoteTrack.enabled = false
                    } else {
                        remoteTrack.enabled = true
                        remoteTrack.setVolume(currentRemoteVolume())
                    }
                }
                updateParticipantList()
                reconcilePresence()
            }
            is RoomEvent.TrackPublished -> {
                val state = _connectionState.value
                if (!silentProbeMode && roomIdentityVerified &&
                    (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING)
                ) {
                    (event.publication as? RemoteTrackPublication)?.let { remotePub ->
                        if (remotePub.kind == Track.Kind.AUDIO && !remotePub.subscribed) {
                            remotePub.setSubscribed(true)
                        }
                    }
                }
                ensureRemoteAudioTracksEnabled()
            }
            is RoomEvent.Reconnecting -> {
                _connectionState.value = ConnectionState.RECONNECTING
                voxEngine.setRemotePlaybackActive(false)
                if (!silentProbeMode) {
                    voiceAnnouncementManager?.announce(
                        com.ridervoice.announcements.AnnouncementEvent.ConnectionLost,
                        isDeafened = _deafened.value
                    )
                }
                com.ridervoice.utils.RvLog.lk("state=RECONNECTING attempt=$reconnectAttempts room=$currentRoomId")
            }
            is RoomEvent.Reconnected -> {
                _connectionState.value = ConnectionState.CONNECTED
                updateParticipantList()
                reconcilePresence()
                reconnectAttempts = 0
                com.ridervoice.utils.RvLog.lk("state=CONNECTED room=$currentRoomId")
                if (!silentProbeMode) {
                    voiceAnnouncementManager?.announce(
                        com.ridervoice.announcements.AnnouncementEvent.ConnectionRestored,
                        isDeafened = _deafened.value
                    )
                    scope.launch {
                        applyMic()
                        ensureRemoteAudioTracksEnabled()
                        restartVox()
                    }
                } else {
                    silenceRemoteAudioTracks()
                }
            }
            is RoomEvent.Connected -> {
                startPingScheduler()
            }
            is RoomEvent.Disconnected -> {
                stopPingScheduler()
                voxEngine.setRemotePlaybackActive(false)
                _inRideSosAlert.value = null
                _connectionState.value = ConnectionState.DISCONNECTED
                _participants.value = emptyList()
                _remoteLocations.value = emptyMap()
                _activeSpeaker.value = null
                val reason = event.reason
                val reasonName = reason.name
                com.ridervoice.utils.RvLog.lk("state=DISCONNECTED reason=$reasonName room=$currentRoomId")
                when (reason) {
                    DisconnectReason.PARTICIPANT_REMOVED -> {
                        val targetRoom = currentRoomId
                        val sessionId = currentSessionId
                        val connectedRoomName = room?.name
                        scope.launch {
                            var confirmedRemoved = true
                            if (!targetRoom.isNullOrBlank()) {
                                try {
                                    val statusRes = apiService.getLobbyStatus(targetRoom)
                                    val status = statusRes.body()
                                    if (statusRes.isSuccessful && status != null) {
                                        val currentUid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
                                        val isStillMember = status.invites.any { it.invitee.id == currentUid && it.status == "ACCEPTED" } ||
                                                status.host?.id == currentUid
                                        if (isStillMember) {
                                            val canonicalRoom = status.lkRoomName ?: targetRoom
                                            val expected = expectedLkRoomName ?: canonicalRoom
                                            if (connectedRoomName != null && connectedRoomName != expected) {
                                                confirmedRemoved = false
                                                abortConnection(
                                                    sessionId = sessionId,
                                                    fault = com.ridervoice.state.RoomFault.ConfirmedRoomMismatch(
                                                        intendedRoomId = targetRoom,
                                                        expectedLkRoomName = expected,
                                                        actualRoomName = connectedRoomName,
                                                        reason = "Server kicked participant (confirmed room mismatch: connected=$connectedRoomName canonical=$expected)"
                                                    )
                                                )
                                            } else {
                                                confirmedRemoved = false
                                                com.ridervoice.utils.RvLog.w("LK", "Participant removed but still valid member of $targetRoom. Scheduling reconnect.")
                                                scheduleReconnect()
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    com.ridervoice.utils.RvLog.w("LK", "Error re-validating member status after removal: ${e.message}")
                                }
                            }
                            if (confirmedRemoved) {
                                _removedFromConvoy.value = true
                                activeRideRepository.clear(ActiveRideRepository.ClearReason.REMOVED)
                            }
                        }
                    }
                    DisconnectReason.ROOM_DELETED,
                    DisconnectReason.ROOM_CLOSED -> {
                        _convoyEnded.value = true
                        activeRideRepository.clear(ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                    }
                    DisconnectReason.DUPLICATE_IDENTITY -> {
                        appEvents.emitDuplicateIdentity(reasonName)
                    }
                    DisconnectReason.CLIENT_INITIATED -> {
                        // User initiated disconnect
                    }
                    else -> {
                        if (!_convoyEnded.value && !_removedFromConvoy.value) {
                            scheduleReconnect()
                        }
                    }
                }
            }
            is RoomEvent.DataReceived -> {
                handleDataReceivedPayload(
                    data = event.data,
                    senderIdentity = event.participant?.identity?.value,
                    topic = event.topic
                )
            }
            is RoomEvent.ActiveSpeakersChanged -> {
                val speaker = event.speakers.firstOrNull()?.identity?.value
                _activeSpeaker.value = if (!speaker.isNullOrBlank()) speaker else null
                val localId = room?.localParticipant?.identity?.value
                val remoteSpeaking = event.speakers.any { p ->
                    val id = p.identity?.value
                    !id.isNullOrBlank() && id != localId
                }
                if (remoteSpeaking && !silentProbeMode) {
                    val hasUnsubscribedRemoteAudio = room?.remoteParticipants?.values?.any { p ->
                        p.trackPublications.values.any { pub ->
                            pub.kind == Track.Kind.AUDIO && (pub as? RemoteTrackPublication)?.subscribed == false
                        }
                    } == true
                    if (hasUnsubscribedRemoteAudio) {
                        ensureRemoteAudioTracksEnabled()
                    }
                }
                voxEngine.setRemotePlaybackActive(remoteSpeaking && !_deafened.value)
            }
            else -> {}
        }
    }

    private fun updateParticipantList() {
        val localParticipant = room?.localParticipant
        val localIdentity = localParticipant?.identity?.value
        val localName = localParticipant?.name?.takeIf { it.isNotBlank() }

        val remotes = room?.remoteParticipants?.values
            ?.mapNotNull { p ->
                val identityVal = p.identity?.value ?: return@mapNotNull null
                com.ridervoice.models.Participant(
                    identity = identityVal,
                    displayName = p.name?.takeIf { it.isNotBlank() }
                )
            } ?: emptyList()

        _participants.value = if (!localIdentity.isNullOrBlank()) {
            listOf(com.ridervoice.models.Participant(identity = localIdentity, displayName = localName)) + remotes
        } else {
            remotes
        }
    }

    private fun scheduleReconnect() {
        if (_convoyEnded.value || _removedFromConvoy.value) return
        if (blockedRoomId != null && blockedRoomId == currentRoomId) {
            Log.w(TAG, "scheduleReconnect skipped: room $currentRoomId is blocked due to room fault")
            return
        }
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            _connectionState.value = ConnectionState.FAILED
            return
        }

        val sessionId = currentSessionId
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            reconnectAttempts++
            val backoffs = listOf(1000L, 2000L, 4000L, 8000L, 10000L)
            val delayMs = backoffs.getOrElse(reconnectAttempts - 1) { 10000L }
            _connectionState.value = ConnectionState.RECONNECTING
            delay(delayMs)
            if (sessionId != currentSessionId) return@launch

            // M5: Check lobby status after first reconnect attempt fails
            val roomId = currentRoomId
            if (reconnectAttempts > 1 && !roomId.isNullOrBlank()) {
                try {
                    val statusRes = apiService.getLobbyStatus(roomId)
                    when (statusRes.code()) {
                        404, 410 -> {
                            _convoyEnded.value = true
                            _connectionState.value = ConnectionState.DISCONNECTED
                            activeRideRepository.clear(ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                            return@launch
                        }
                        403 -> {
                            _removedFromConvoy.value = true
                            _connectionState.value = ConnectionState.DISCONNECTED
                            activeRideRepository.clear(ActiveRideRepository.ClearReason.REMOVED)
                            return@launch
                        }
                    }
                } catch (_: Throwable) {}
            }

            if (_connectionState.value == ConnectionState.RECONNECTING && !_convoyEnded.value && !_removedFromConvoy.value) {
                val freshToken = try {
                    tokenProvider?.invoke()
                } catch (e: Throwable) {
                    val msg = e.message ?: ""
                    if (msg.contains("REMOVED", ignoreCase = true) || msg.contains("NOT_A_MEMBER", ignoreCase = true)) {
                        _removedFromConvoy.value = true
                        _connectionState.value = ConnectionState.DISCONNECTED
                        activeRideRepository.clear(ActiveRideRepository.ClearReason.REMOVED)
                        return@launch
                    } else if (msg.contains("ENDED", ignoreCase = true)) {
                        _convoyEnded.value = true
                        _connectionState.value = ConnectionState.DISCONNECTED
                        activeRideRepository.clear(ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                        return@launch
                    }
                    null
                }
                if (freshToken != null && sessionId == currentSessionId) {
                    lastToken = freshToken
                    connectInternal(lastUrl, freshToken, sessionId)
                } else if (freshToken == null && sessionId == currentSessionId) {
                    if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
                        _connectionState.value = ConnectionState.FAILED
                        return@launch
                    }
                    // Do not fallback to stale lastToken on token failure; schedule next attempt with backoff
                    scheduleReconnect()
                }
            }
        }
    }

    fun onNetworkRestored() {
        if (_convoyEnded.value || _removedFromConvoy.value) return
        if (blockedRoomId != null && blockedRoomId == currentRoomId) return
        val state = _connectionState.value
        if ((state == ConnectionState.FAILED ||
             state == ConnectionState.DISCONNECTED ||
             state == ConnectionState.RECONNECTING) &&
            lastUrl.isNotBlank() && tokenProvider != null) {
            synchronized(networkRestoreLock) {
                if (networkRestoreJob?.isActive == true) return
                reconnectAttempts = 0
                reconnectJob?.cancel()
                val sessionId = currentSessionId
                networkRestoreJob = scope.launch {
                    val freshToken = try {
                        tokenProvider?.invoke()
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w(TAG, "onNetworkRestored token refresh error: ${e.message}")
                        null
                    }
                    if (sessionId != currentSessionId) return@launch
                    if (freshToken != null) {
                        lastToken = freshToken
                        connectInternal(lastUrl, freshToken, sessionId)
                    } else {
                        // Never strand in RECONNECTING with reconnectJob cancelled on transient DNS/token failure
                        scheduleReconnect()
                    }
                }
            }
        }
    }

    fun publishLocation(location: RiderLocation) {
        val now = System.currentTimeMillis()
        // 1 Hz rate cap
        if (now - lastBroadcastTime < 1000L) {
            return
        }

        val prev = lastBroadcastLoc
        val dist = if (prev != null) {
            val results = FloatArray(1)
            android.location.Location.distanceBetween(prev.lat, prev.lng, location.lat, location.lng, results)
            results[0]
        } else Float.MAX_VALUE

        val bearingDelta = if (prev != null && prev.heading != null && location.heading != null) {
            Math.abs(prev.heading - location.heading)
        } else 360f

        val timeDelta = now - lastBroadcastTime

        // Filter: only skip if moved < 5m, turned < 10 deg, and < 5s elapsed
        if (prev != null && timeDelta < 5000L && dist < 5.0f && bearingDelta < 10.0f) {
            return
        }

        lastBroadcastLoc = location
        lastBroadcastTime = now

        scope.launch {
            try {
                val bytes = gson.toJson(location).toByteArray(Charsets.UTF_8)
                room?.localParticipant?.publishData(
                    data = bytes,
                    reliability = DataPublishReliability.LOSSY,
                    topic = "location"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Location publish: ${e.message}")
            }
        }
    }

    fun publishConvoyRoute(route: com.ridervoice.models.ConvoyRoute) {
        if (!route.hasAnyRouteInfo) return
        _convoyRoute.update { existing -> existing?.mergeWith(route) ?: route }
        val targetRoom = room ?: return
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", "CONVOY_ROUTE")
                    route.originName?.let { put("originName", it) }
                    route.originLat?.let { put("originLat", it) }
                    route.originLng?.let { put("originLng", it) }
                    route.destinationName?.let { put("destinationName", it) }
                    route.destinationLat?.let { put("destinationLat", it) }
                    route.destinationLng?.let { put("destinationLng", it) }
                    route.meetupPoint?.let { put("meetupPoint", it) }
                    route.meetupLat?.let { put("meetupLat", it) }
                    route.meetupLng?.let { put("meetupLng", it) }
                    route.estimatedDurationMin?.let { put("estimatedDurationMin", it) }
                    route.distanceMeters?.let { put("distanceMeters", it) }
                    route.encodedPolyline?.let { put("encodedPolyline", it) }
                }.toString().toByteArray(Charsets.UTF_8)
                targetRoom.localParticipant.publishData(
                    data = payload,
                    reliability = DataPublishReliability.RELIABLE,
                    topic = "route"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Route publish notice: ${e.message}")
            }
        }
    }

    private fun parseConvoyRouteJson(obj: JSONObject): com.ridervoice.models.ConvoyRoute? {
        return try {
            fun optFiniteDouble(key: String): Double? {
                if (!obj.has(key) || obj.isNull(key)) return null
                val d = obj.optDouble(key, Double.NaN)
                return if (d.isNaN() || d.isInfinite()) null else d
            }
            fun optCleanString(key: String): String? =
                if (obj.has(key) && !obj.isNull(key)) obj.optString(key).takeIf { it.isNotBlank() } else null

            com.ridervoice.models.ConvoyRoute(
                originName = optCleanString("originName"),
                originLat = optFiniteDouble("originLat"),
                originLng = optFiniteDouble("originLng"),
                destinationName = optCleanString("destinationName"),
                destinationLat = optFiniteDouble("destinationLat"),
                destinationLng = optFiniteDouble("destinationLng"),
                meetupPoint = optCleanString("meetupPoint"),
                meetupLat = optFiniteDouble("meetupLat"),
                meetupLng = optFiniteDouble("meetupLng"),
                estimatedDurationMin = if (obj.has("estimatedDurationMin") && !obj.isNull("estimatedDurationMin")) obj.optInt("estimatedDurationMin") else null,
                distanceMeters = if (obj.has("distanceMeters") && !obj.isNull("distanceMeters")) obj.optInt("distanceMeters") else null,
                encodedPolyline = optCleanString("encodedPolyline")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun disconnect() {
        currentSessionId = sessionCounter.incrementAndGet()
        reconnectJob?.cancel()
        networkRestoreJob?.cancel()
        networkRestoreJob = null
        promoteJob?.cancel()
        promoteJob = null
        roomIdentityVerified = false
        duckingActive = false
        val shouldAnnounceRideEnded = announcedRideStarted && !_convoyEnded.value
        announcedRideStarted = false
        if (shouldAnnounceRideEnded) {
            voiceAnnouncementManager?.announce(
                com.ridervoice.announcements.AnnouncementEvent.RideEnded,
                isDeafened = _deafened.value
            )
        }
        reconnectAttempts = MAX_RECONNECT_ATTEMPTS
        lastBroadcastLoc = null
        lastBroadcastTime = 0L
        deviceJob?.cancel()
        deviceJob = null
        republishJob?.cancel()
        republishJob = null
        eventsJob?.cancel()
        eventsJob = null
        pendingRouteDevice = null
        pendingRouteRepublishJob?.cancel()
        pendingRouteRepublishJob = null
        isPttPressed = false
        voiceGateOpen = false
        txGateBusy.value = false
        voxEngine.onMicStateChange = null
        voxEngine.onPttOverrideCleared = null
        audioDeviceRouter.onFocusRegained = null
        _deafened.value = false
        _isUserMuted.value = false
        userMuted = false

        runCatching { room?.disconnect() }

        voxEngine.resetForNewSession()
        audioDeviceRouter.stop()
        audioDeviceRouter.clearManualOverride()

        localAudioTrack?.let { old ->
            runCatching { old.stopPrewarm() }
            runCatching { old.stop() }
            runCatching { old.dispose() }
        }
        localAudioTrack = null
        lastOptions = null
        lastUrl = ""
        lastToken = ""
        tokenProvider = null
        currentRoomId = null
        expectedLkRoomName = null
        blockedRoomId = null
        abortedSessions.clear()
        processedAlertIds.clear()

        stopPingScheduler()
        _inRideSosAlert.value = null
        _convoyRoute.value = null
        _remoteLocations.value = emptyMap()

        runCatching { room?.release() }
        room = null

        _connectionState.value = ConnectionState.DISCONNECTED
        _participants.value = emptyList()
        _activeSpeaker.value = null
        _isMicEnabled.value = false
    }

    /**
     * Session-scoped fail-closed isolation (P0-B).
     * Teardown scope: LOCAL DEVICE SESSION ONLY.
     * Does NOT call apiService.endRideForEveryone, apiService.removeRiderFromConvoy, FirebaseAuth.signOut,
     * or clear global user/app caches.
     */
    fun abortConnection(sessionId: Long, fault: com.ridervoice.state.RoomFault) {
        if (sessionId != currentSessionId) return
        if (!abortedSessions.add(sessionId)) return
        blockedRoomId = currentRoomId

        reconnectJob?.cancel()
        networkRestoreJob?.cancel()
        networkRestoreJob = null
        promoteJob?.cancel()
        promoteJob = null
        roomIdentityVerified = false
        duckingActive = false
        val shouldAnnounceRideEnded = announcedRideStarted && !_convoyEnded.value
        announcedRideStarted = false
        if (shouldAnnounceRideEnded) {
            voiceAnnouncementManager?.announce(
                com.ridervoice.announcements.AnnouncementEvent.RideEnded,
                isDeafened = _deafened.value
            )
        }
        reconnectAttempts = MAX_RECONNECT_ATTEMPTS
        lastBroadcastLoc = null
        lastBroadcastTime = 0L
        deviceJob?.cancel()
        deviceJob = null
        republishJob?.cancel()
        republishJob = null
        eventsJob?.cancel()
        eventsJob = null
        pendingRouteDevice = null
        pendingRouteRepublishJob?.cancel()
        pendingRouteRepublishJob = null
        stopPingScheduler()
        isPttPressed = false
        voiceGateOpen = false
        txGateBusy.value = false
        voxEngine.onMicStateChange = null
        voxEngine.onPttOverrideCleared = null
        audioDeviceRouter.onFocusRegained = null
        _deafened.value = false
        _isUserMuted.value = false
        userMuted = false

        runCatching { room?.disconnect() }
        voxEngine.resetForNewSession()
        audioDeviceRouter.stop()
        audioDeviceRouter.clearManualOverride()

        localAudioTrack?.let { old ->
            runCatching { old.stopPrewarm() }
            runCatching { old.stop() }
            runCatching { old.dispose() }
        }
        localAudioTrack = null
        lastOptions = null
        lastUrl = ""
        lastToken = ""
        tokenProvider = null
        expectedLkRoomName = null

        _inRideSosAlert.value = null
        _remoteLocations.value = emptyMap()

        runCatching { room?.release() }
        room = null

        _connectionState.value = ConnectionState.DISCONNECTED
        _participants.value = emptyList()
        _activeSpeaker.value = null
        _isMicEnabled.value = false

        // Emit RoomFault for client-side containment and notification
        _roomFault.tryEmit(fault)

        // Clear local active ride state ONLY on confirmed room mismatch or confirmed terminal server errors,
        // NEVER on transient network/IO failures (preserves ride for offline mesh failover).
        val isTransientFault = fault is com.ridervoice.state.RoomFault.TransientNetwork &&
            !fault.message.contains("REMOVED", ignoreCase = true) &&
            !fault.message.contains("NOT_A_MEMBER", ignoreCase = true) &&
            !fault.message.contains("ENDED", ignoreCase = true)
        if (!isTransientFault) {
            val activeRide = activeRideRepository.state.value
            val failedRoom = (fault as? com.ridervoice.state.RoomFault.ConfirmedRoomMismatch)?.intendedRoomId ?: currentRoomId
            if (activeRide != null && !failedRoom.isNullOrBlank() && activeRide.roomId == failedRoom) {
                activeRideRepository.clear(ActiveRideRepository.ClearReason.NOT_FOUND)
            }
        }
    }

    internal fun isRoomNotFoundError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("room not found", ignoreCase = true) ||
            message.contains("not_found", ignoreCase = true) ||
            message.contains("does not exist", ignoreCase = true) ||
            message.contains("404", ignoreCase = true)
    }

    private fun recordLocation(peerId: String, loc: RiderLocation) {
        val now = System.currentTimeMillis()
        _remoteLocations.update { positions ->
            if (LocationPolicy.acceptsRemote(loc, positions[peerId], now, 60_000L)) {
                positions + (peerId to loc.copy(riderId = peerId))
            } else positions
        }
    }

    internal fun handleDataReceivedPayload(
        data: ByteArray,
        senderIdentity: String?,
        topic: String? = null,
        currentUserIdProvider: () -> String? = {
            runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
        }
    ) {
        try {
            val json = String(data, Charsets.UTF_8).trim()
            if (!json.startsWith("{")) return
            val obj = JSONObject(json)
            val type = obj.optString("type")
            val isServer = senderIdentity == null
            val currentRide = activeRideRepository.state.value
            val isVerifiedHostSender = !senderIdentity.isNullOrBlank() &&
                !currentRide?.hostUserId.isNullOrBlank() &&
                senderIdentity == currentRide?.hostUserId

            when (type) {
                "CONVOY_ENDED" -> {
                    if (isServer || isVerifiedHostSender) {
                        if (!_convoyEnded.value) {
                            voiceAnnouncementManager?.announce(
                                com.ridervoice.announcements.AnnouncementEvent.RideEnded,
                                isDeafened = _deafened.value
                            )
                        }
                        _convoyEnded.value = true
                        activeRideRepository.clear(ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                    } else {
                        Log.w(TAG, "Dropping unauthorized CONVOY_ENDED from $senderIdentity")
                    }
                }
                "HOST_TRANSFERRED" -> {
                    if (!isServer) {
                        Log.w(TAG, "Dropping client-spoofed HOST_TRANSFERRED from $senderIdentity")
                        return
                    }
                    val newHostId = obj.optString("newHostId")
                    if (newHostId.isNotBlank()) {
                        val currentUserId = currentUserIdProvider()
                        val isHostNow = newHostId == currentUserId
                        activeRideRepository.updateHost(isHostNow)
                        activeRideRepository.updateHostUserId(newHostId)
                    }
                }
                "SOS" -> {
                    val alertId = obj.optString("alertId")
                    if (alertId.isNotBlank() && processedAlertIds.add(alertId)) {
                        val callsign = obj.optString("callsign", "A rider")
                        val lat = if (obj.has("lat") && !obj.isNull("lat")) obj.optDouble("lat") else null
                        val lng = if (obj.has("lng") && !obj.isNull("lng")) obj.optDouble("lng") else null
                        _inRideSosAlert.value = InRideSosAlert(alertId, callsign, lat, lng, System.currentTimeMillis())
                        voiceAnnouncementManager?.announce(
                            com.ridervoice.announcements.AnnouncementEvent.SosReceived(callsign),
                            isDeafened = _deafened.value
                        )
                    }
                }
                "SOS_CANCELLED" -> {
                    val alertId = obj.optString("alertId")
                    if (_inRideSosAlert.value?.alertId == alertId) {
                        _inRideSosAlert.value = null
                    }
                }
                "PING", "PONG" -> {
                    handlePingPong(json, senderIdentity)
                }
                "LOCATION", "RIDER_LOCATION" -> {
                    val loc = gson.fromJson(json, RiderLocation::class.java)
                    val peerId = senderIdentity?.takeIf { it.isNotBlank() }
                        ?: loc.riderId?.takeIf { it.isNotBlank() }
                    if (peerId != null) {
                        recordLocation(peerId, loc)
                    }
                }
                "CONVOY_ROUTE" -> {
                    if (isServer || isVerifiedHostSender) {
                        val parsedRoute = parseConvoyRouteJson(obj)
                        if (parsedRoute != null && parsedRoute.hasAnyRouteInfo) {
                            _convoyRoute.update { existing -> existing?.mergeWith(parsedRoute) ?: parsedRoute }
                            activeRideRepository.updateRoute(parsedRoute)
                        }
                    } else {
                        Log.w(TAG, "Dropping unauthorized CONVOY_ROUTE from $senderIdentity")
                    }
                }
                else -> {
                    if (topic == "rv-ping") {
                        handlePingPong(json, senderIdentity)
                    } else if (topic == "location" || (obj.has("lat") && obj.has("lng")) || (obj.has("latitude") && obj.has("longitude"))) {
                        val loc = gson.fromJson(json, RiderLocation::class.java)
                        val peerId = senderIdentity?.takeIf { it.isNotBlank() }
                            ?: loc.riderId?.takeIf { it.isNotBlank() }
                        if (peerId != null) {
                            recordLocation(peerId, loc)
                        }
                    } else {
                        Log.d(TAG, "Unhandled data message type: $type")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Data parse error: ${e.message}")
        }
    }

    fun broadcastSos(alertId: String, lat: Double?, lng: Double?, callsign: String) {
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", "SOS")
                    put("alertId", alertId)
                    put("lat", lat)
                    put("lng", lng)
                    put("callsign", callsign)
                    put("ts", System.currentTimeMillis())
                }.toString().toByteArray(Charsets.UTF_8)
                room?.localParticipant?.publishData(payload)
            } catch (e: Exception) {
                Log.w(TAG, "broadcastSos error: ${e.message}")
            }
        }
    }

    fun broadcastSosCancelled(alertId: String) {
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", "SOS_CANCELLED")
                    put("alertId", alertId)
                    put("ts", System.currentTimeMillis())
                }.toString().toByteArray(Charsets.UTF_8)
                room?.localParticipant?.publishData(payload)
            } catch (e: Exception) {
                Log.w(TAG, "broadcastSosCancelled error: ${e.message}")
            }
        }
    }

    private fun startPingScheduler() {
        stopPingScheduler()
        pingJob = scope.launch {
            while (isActive) {
                delay(10000L)
                val currentRemotes = room?.remoteParticipants?.values ?: continue
                val localId = room?.localParticipant?.identity?.value ?: continue
                for (p in currentRemotes) {
                    val peerId = p.identity?.value ?: continue
                    val pingId = java.util.UUID.randomUUID().toString()
                    val pingPayload = JSONObject().apply {
                        put("type", "PING")
                        put("id", pingId)
                        put("t0", System.currentTimeMillis())
                        put("from", localId)
                        put("to", peerId)
                    }.toString().toByteArray(Charsets.UTF_8)
                    try {
                        room?.localParticipant?.publishData(
                            data = pingPayload,
                            reliability = DataPublishReliability.LOSSY,
                            topic = "rv-ping"
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Ping publish error: ${e.message}")
                    }
                }
            }
        }
    }

    private fun stopPingScheduler() {
        pingJob?.cancel()
        pingJob = null
    }

    private fun handlePingPong(json: String, senderId: String?) {
        try {
            val obj = JSONObject(json)
            val type = obj.optString("type")
            val id = obj.optString("id")
            val from = obj.optString("from", senderId ?: "unknown")
            val localId = room?.localParticipant?.identity?.value ?: return

            if (type == "PING") {
                val t0 = obj.optLong("t0")
                val pongPayload = JSONObject().apply {
                    put("type", "PONG")
                    put("id", id)
                    put("t0", t0)
                    put("t1", System.currentTimeMillis())
                    put("from", localId)
                }.toString().toByteArray(Charsets.UTF_8)
                scope.launch {
                    try {
                        room?.localParticipant?.publishData(
                            data = pongPayload,
                            reliability = DataPublishReliability.LOSSY,
                            topic = "rv-ping"
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Pong publish error: ${e.message}")
                    }
                }
            } else if (type == "PONG") {
                val t0 = obj.optLong("t0")
                if (t0 > 0L) {
                    val rttMs = System.currentTimeMillis() - t0
                    onP2pPingResult?.invoke(from, rttMs)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ping pong error: ${e.message}")
        }
    }

    suspend fun collectStatsSnapshot(): StatsSnapshot? {
        val currentRoom = room ?: return null
        if (_connectionState.value != ConnectionState.CONNECTED) return null

        val now = System.currentTimeMillis()

        val pubReport: RTCStatsReport? = suspendCancellableCoroutine { cont ->
            try {
                currentRoom.getPublisherRTCStats { report ->
                    if (cont.isActive) cont.resume(report)
                }
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

        val subReport: RTCStatsReport? = suspendCancellableCoroutine { cont ->
            try {
                currentRoom.getSubscriberRTCStats { report ->
                    if (cont.isActive) cont.resume(report)
                }
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

        var pubRttMs: Double? = null
        var pubBytesSent = 0L
        var pubPacketsSent = 0L

        pubReport?.statsMap?.values?.forEach { stat ->
            if (stat.type == "candidate-pair" && (stat.members["nominated"] == true || stat.members["state"] == "succeeded")) {
                val rtt = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                if (rtt != null) {
                    pubRttMs = rtt * 1000.0
                }
                pubBytesSent = (stat.members["bytesSent"] as? Number)?.toLong() ?: pubBytesSent
                pubPacketsSent = (stat.members["packetsSent"] as? Number)?.toLong() ?: pubPacketsSent
            }
        }

        var outboundAudio: OutboundAudioStats? = null
        pubReport?.statsMap?.values?.forEach { stat ->
            if (stat.type == "outbound-rtp" && stat.members["kind"] == "audio") {
                val bSent = (stat.members["bytesSent"] as? Number)?.toLong() ?: 0L
                val pSent = (stat.members["packetsSent"] as? Number)?.toLong() ?: 0L
                val targetBitrate = (stat.members["targetBitrate"] as? Number)?.toDouble()
                outboundAudio = OutboundAudioStats(
                    bytesSent = bSent,
                    packetsSent = pSent,
                    targetBitrate = targetBitrate
                )
            }
        }

        var subRttMs: Double? = null
        var subBytesRecv = 0L
        var subPacketsRecv = 0L

        subReport?.statsMap?.values?.forEach { stat ->
            if (stat.type == "candidate-pair" && (stat.members["nominated"] == true || stat.members["state"] == "succeeded")) {
                val rtt = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                if (rtt != null) {
                    subRttMs = rtt * 1000.0
                }
                subBytesRecv = (stat.members["bytesReceived"] as? Number)?.toLong() ?: subBytesRecv
                subPacketsRecv = (stat.members["packetsReceived"] as? Number)?.toLong() ?: subPacketsRecv
            }
        }

        val inboundRiders = mutableListOf<InboundRiderStats>()
        val remoteParticipants = currentRoom.remoteParticipants

        for ((identity, participant) in remoteParticipants) {
            val riderHandle = identity.value.ifBlank { participant.sid.value }

            val audioPubs = participant.trackPublications.values.filter { it.kind == Track.Kind.AUDIO }
            for (pub in audioPubs) {
                val trackSid = pub.sid
                val track = pub.track

                val trackReport = try { track?.getRTCStats() } catch (e: Exception) { null }

                val inboundStat: RTCStats? = trackReport?.statsMap?.values?.firstOrNull { it.type == "inbound-rtp" }
                    ?: subReport?.statsMap?.values?.firstOrNull { stat ->
                        stat.type == "inbound-rtp" && (
                            stat.members["trackIdentifier"] == track?.rtcTrack?.id() ||
                            stat.members["trackId"] == track?.rtcTrack?.id() ||
                            stat.members["trackId"] == trackSid
                        )
                    }

                if (inboundStat != null) {
                    val pktsRecv = (inboundStat.members["packetsReceived"] as? Number)?.toLong() ?: 0L
                    val pktsLost = (inboundStat.members["packetsLost"] as? Number)?.toLong() ?: 0L
                    val jitterRaw = (inboundStat.members["jitter"] as? Number)?.toDouble()
                    val jitterMs = jitterRaw?.times(1000.0)
                    val bytesRecv = (inboundStat.members["bytesReceived"] as? Number)?.toLong() ?: 0L
                    val jbDelay = (inboundStat.members["jitterBufferDelay"] as? Number)?.toDouble()
                    val concealed = (inboundStat.members["concealedSamples"] as? Number)?.toLong()

                    inboundRiders.add(
                        InboundRiderStats(
                            riderIdentity = riderHandle,
                            trackSid = trackSid,
                            packetsReceived = pktsRecv,
                            packetsLost = pktsLost,
                            jitterMs = jitterMs,
                            bytesReceived = bytesRecv,
                            jitterBufferDelay = jbDelay,
                            concealedSamples = concealed
                        )
                    )
                }
            }
        }

        val effectiveRtt = pubRttMs ?: subRttMs
        val totalPacketsSent = outboundAudio?.packetsSent ?: pubPacketsSent
        val totalPacketsRecv = if (inboundRiders.isNotEmpty()) inboundRiders.sumOf { it.packetsReceived } else subPacketsRecv
        val totalPacketsLost = inboundRiders.sumOf { it.packetsLost }
        val avgJitterMs = if (inboundRiders.isNotEmpty()) {
            val jitters = inboundRiders.mapNotNull { it.jitterMs }
            if (jitters.isNotEmpty()) jitters.average() else null
        } else null
        val totalBytesSent = outboundAudio?.bytesSent ?: pubBytesSent
        val totalBytesRecv = if (inboundRiders.isNotEmpty()) inboundRiders.sumOf { it.bytesReceived } else subBytesRecv

        return StatsSnapshot(
            timestamp = now,
            rttMs = effectiveRtt,
            packetsSent = totalPacketsSent,
            packetsReceived = totalPacketsRecv,
            packetsLost = totalPacketsLost,
            jitterMs = avgJitterMs,
            bytesSent = totalBytesSent,
            bytesReceived = totalBytesRecv,
            outboundAudio = outboundAudio,
            inboundRiders = inboundRiders
        )
    }
}
