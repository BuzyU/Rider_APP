package com.ridervoice.mesh.switching

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot
import com.ridervoice.mesh.convoy.ConvoyModeState
import com.ridervoice.mesh.convoy.ConvoyProtocolConfig
import com.ridervoice.mesh.convoy.ConvoyReadinessWireRecord
import com.ridervoice.mesh.convoy.ConvoyStateCodec
import com.ridervoice.mesh.convoy.ConvoyStateDecodeResult
import com.ridervoice.mesh.convoy.ConvoyStatePersistence
import com.ridervoice.mesh.convoy.ConvoyStateWirePayload
import com.ridervoice.mesh.convoy.ConvoyTransportCoordinator
import com.ridervoice.mesh.convoy.CoordinatorInput
import com.ridervoice.mesh.convoy.CoordinatorOutput
import com.ridervoice.mesh.convoy.EncryptedConvoyStateStore
import com.ridervoice.mesh.convoy.LiveKitReadiness
import com.ridervoice.mesh.convoy.LocalModeWire
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.convoy.ManualExclusionRequest
import com.ridervoice.mesh.convoy.MemberObservation
import com.ridervoice.mesh.convoy.MonotonicClock
import com.ridervoice.mesh.convoy.PromptKind
import com.ridervoice.mesh.convoy.ReadinessSource
import com.ridervoice.mesh.convoy.SingleFlightHandoffExecutor
import com.ridervoice.mesh.convoy.TransportAction
import com.ridervoice.mesh.convoy.TransportDecision
import com.ridervoice.mesh.convoy.TransportMode
import com.ridervoice.mesh.link.ActiveOfflineTransportMode
import com.ridervoice.mesh.link.OfflineLinkOrchestrator
import com.ridervoice.mesh.link.aware.AwareRuntimeContext
import com.ridervoice.mesh.link.aware.NoOpWifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainStatus
import com.ridervoice.mesh.link.ble.BleRuntimeContext
import com.ridervoice.mesh.link.ble.NoOpBleChainLinkController
import com.ridervoice.mesh.notification.MeshStatusEvent
import com.ridervoice.mesh.notification.MeshStatusNotifier
import com.ridervoice.mesh.offline.RiderLinkLevel
import com.ridervoice.mesh.protocol.PayloadCrypto
import com.ridervoice.mesh.session.NullOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSecretProvider
import com.ridervoice.mesh.topology.MeshControlExtension
import com.ridervoice.mesh.topology.MeshPositionBridge
import com.ridervoice.mesh.topology.TopologyEngine
import com.ridervoice.mesh.topology.TopologyPlan
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.LiveKitVoiceTransport
import com.ridervoice.mesh.transport.MeshCadence
import com.ridervoice.mesh.transport.MeshControl
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.OnlineParticipant
import com.ridervoice.mesh.transport.PeerTransportKind
import com.ridervoice.mesh.transport.UnifiedVoicePeer
import com.ridervoice.mesh.transport.VoiceSession
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.utils.Constants
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MeshAutoSwitchManager(
    private val activeRideRepository: ActiveRideRepository,
    private val liveKitManager: LiveKitManager,
    private val coordinator: VoiceSessionCoordinator,
    private val meshTransport: OfflineMeshVoiceTransport,
    private val healthSignalsProvider: LocalHealthSignalsProvider,
    private val secretProvider: OfflineSecretProvider = NullOfflineSecretProvider(),
    private val clock: Clock = SystemClock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val isStandaloneSessionActive: () -> Boolean = { false },
    private val sessionHolder: com.ridervoice.mesh.session.OfflineSessionHolder? = null,
    private val localOnlineIdentity: () -> String? = { runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid }.getOrNull() },
    private val meshRuntimeSettings: com.ridervoice.mesh.MeshRuntimeSettings? = null,
    private val convoyPersistence: ConvoyStatePersistence? = null,
    private val convoyConfig: ConvoyProtocolConfig = ConvoyProtocolConfig(),
    private val statusNotifier: MeshStatusNotifier? = null,
    private val positionBridge: MeshPositionBridge? = null,
    private val dualP2pCapableIdsProvider: () -> Set<String> = { emptySet() },
    private val wifiAwareLinkController: WifiAwareLinkController = NoOpWifiAwareLinkController,
    private val bleChainLinkController: BleChainLinkController = NoOpBleChainLinkController
) {

    companion object {
        const val MAX_DECISION_QUEUE_SIZE = MeshConfig.MAX_DEVICES * 3
        const val MAX_OBSERVATION_QUEUE_SIZE = MeshConfig.MAX_DEVICES * 5

        internal suspend fun awaitStableOnline(state: StateFlow<VoiceTransportState>, stabilityMs: Long): Boolean {
            if (state.value != VoiceTransportState.CONNECTED) return false
            val dropped = withTimeoutOrNull(stabilityMs) { state.first { it != VoiceTransportState.CONNECTED } }
            return dropped == null && state.value == VoiceTransportState.CONNECTED
        }

        // A transient health probe failure must not override a healthy connected voice room.
        internal fun computeEffectiveSignals(
            signals: LocalHealthSignals,
            probeFailedSinceMs: Long?,
            probeFailedWithoutLkSinceMs: Long?,
            nowMs: Long
        ): LocalHealthSignals {
            val probeAndLkDown = !signals.isLiveKitConnected && !signals.isHealthProbeSuccessful
            val staleValidatedOverride = signals.isValidatedInternet &&
                probeAndLkDown &&
                probeFailedWithoutLkSinceMs != null &&
                (nowMs - probeFailedWithoutLkSinceMs >= MeshConfig.STALE_VALIDATED_OVERRIDE_MS ||
                    signals.liveKitReconnectAttempts >= 2)
            val staleLiveKitOverride = !signals.isHealthProbeSuccessful &&
                (!signals.isValidatedInternet || !signals.isLiveKitConnected) &&
                probeFailedSinceMs != null &&
                (nowMs - probeFailedSinceMs) >= MeshConfig.STALE_LIVEKIT_OVERRIDE_MS
            return when {
                staleLiveKitOverride -> signals.copy(
                    isValidatedInternet = false,
                    isLiveKitConnected = false
                )
                staleValidatedOverride -> signals.copy(isValidatedInternet = false)
                else -> signals
            }
        }
    }

    private var scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _lastTransitionReason = MutableStateFlow<String?>(null)
    val lastTransitionReason: StateFlow<String?> = _lastTransitionReason.asStateFlow()

    private val _groupStatus = MutableStateFlow(GroupConnectivityStatus.ONLINE_ALL)
    val groupStatus: StateFlow<GroupConnectivityStatus> = _groupStatus.asStateFlow()

    private val _convoyModeState = MutableStateFlow(ConvoyModeState.ONLINE)
    val convoyModeState: StateFlow<ConvoyModeState> = _convoyModeState.asStateFlow()

    private val _localTransportState = MutableStateFlow(LocalTransportState.ONLINE_ACTIVE)
    val localTransportState: StateFlow<LocalTransportState> = _localTransportState.asStateFlow()

    private val _stuckExclusionMemberIds = MutableStateFlow<List<String>>(emptyList())
    val stuckExclusionMemberIds: StateFlow<List<String>> = _stuckExclusionMemberIds.asStateFlow()

    private val _protocolMPromptActive = MutableStateFlow(false)
    val protocolMPromptActive: StateFlow<Boolean> = _protocolMPromptActive.asStateFlow()

    private val _moreThanSixParticipantsDisabled = MutableStateFlow(false)
    val moreThanSixParticipantsDisabled: StateFlow<Boolean> = _moreThanSixParticipantsDisabled.asStateFlow()

    private val _manualReadyAsserted = MutableStateFlow(false)
    val manualReadyAsserted: StateFlow<Boolean> = _manualReadyAsserted.asStateFlow()

    private val _topologyPlan = MutableStateFlow<TopologyPlan?>(null)
    val topologyPlan: StateFlow<TopologyPlan?> = _topologyPlan.asStateFlow()

    private val _activeOfflineTransportMode = MutableStateFlow(ActiveOfflineTransportMode.MANUAL_OR_NONE)
    val activeOfflineTransportMode: StateFlow<ActiveOfflineTransportMode> = _activeOfflineTransportMode.asStateFlow()

    @Volatile private var pendingExclusionRequest: ManualExclusionRequest? = null
    @Volatile private var convoyCoordinator: ConvoyTransportCoordinator? = null
    @Volatile private var convoyExecutor: SingleFlightHandoffExecutor? = null
    @Volatile private var activeConvoyMembership: ConvoyMembershipSnapshot? = null
    @Volatile private var lastConvoyOutput: CoordinatorOutput? = null
    @Volatile private var latestSignals: LocalHealthSignals? = null
    @Volatile private var localIncarnation: Long = EncryptedConvoyStateStore.generateSenderIncarnation()
    private val queueLock = Any()
    private val inboundDecisionQueue = ArrayDeque<TransportDecision>()
    private val inboundObservationQueue = ArrayDeque<MemberObservation>()
    private val inboundWakeSignal = Channel<Unit>(Channel.CONFLATED)
    @Volatile internal var pendingControlBurst: Boolean = false
    @Volatile private var lastBgReconnectAttemptMs: Long = 0L
    @Volatile private var bgSilentProbeJob: Job? = null
    @Volatile private var burstRetryJob: Job? = null
    private var lastNotifiedTransportState: LocalTransportState? = null
    private var lastNotifiedAwareStatus: WifiAwareStatus? = null
    private var lastNotifiedBleStatus: BleChainStatus? = null
    private var lastStartingOnlineCueMs: Long = 0L
    private val cachedMeshToOnlineId = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var lastIdentityAnnounceSentMs: Long = 0L
    private var topologyElectionEpoch: Int = 0

    internal fun enqueueBoundedDecision(decision: TransportDecision) {
        synchronized(queueLock) {
            while (inboundDecisionQueue.size >= MAX_DECISION_QUEUE_SIZE) {
                inboundDecisionQueue.removeFirst()
            }
            inboundDecisionQueue.addLast(decision)
        }
        inboundWakeSignal.trySend(Unit)
    }

    internal fun enqueueBoundedObservation(observation: MemberObservation) {
        synchronized(queueLock) {
            while (inboundObservationQueue.size >= MAX_OBSERVATION_QUEUE_SIZE) {
                inboundObservationQueue.removeFirst()
            }
            inboundObservationQueue.addLast(observation)
        }
        if (observation.recoveryEligible || observation.ackFor != null) {
            inboundWakeSignal.trySend(Unit)
        }
    }

    internal fun drainBoundedDecisions(): List<TransportDecision> = synchronized(queueLock) {
        val out = inboundDecisionQueue.toList()
        inboundDecisionQueue.clear()
        out
    }

    internal fun drainBoundedObservations(): List<MemberObservation> = synchronized(queueLock) {
        val out = inboundObservationQueue.toList()
        inboundObservationQueue.clear()
        out
    }

    internal suspend fun awaitNextTickOrWakeForTest(tickDelayMs: Long): Boolean =
        withTimeoutOrNull(tickDelayMs) { inboundWakeSignal.receive() } != null

    internal fun flushControlBurstIfAlive(
        membership: ConvoyMembershipSnapshot,
        out: CoordinatorOutput,
        signals: LocalHealthSignals,
        localId: String,
        needsBurst: Boolean
    ): Boolean {
        if (needsBurst && !signals.isMeshTransportAlive) {
            pendingControlBurst = true
            return false
        }
        if ((needsBurst || pendingControlBurst) && signals.isMeshTransportAlive) {
            val bytes = buildControlPayloadBytes(membership, out, signals, localId) ?: return false
            val shouldRepeat = needsBurst || pendingControlBurst
            meshTransport.sendControlFrame(bytes)
            pendingControlBurst = false
            if (shouldRepeat) {
                (meshTransport as? MeshControl)?.setCadence(MeshCadence.BOOST)
                burstRetryJob?.cancel()
                burstRetryJob = scope.launch {
                    for (delayMs in longArrayOf(150L, 250L)) {
                        delay(delayMs)
                        val linkAlive = runCatching { meshTransport.isLinkAlive.value }.getOrDefault(false)
                        if (!isActive || !linkAlive) break
                        meshTransport.sendControlFrame(bytes)
                    }
                }
            }
            return true
        }
        return false
    }

    fun assertManualReady(ready: Boolean) {
        _manualReadyAsserted.value = ready
    }

    fun requestManualExclusion(excludedIds: Set<String>, expectedEligibleIds: Set<String>) {
        pendingExclusionRequest = ManualExclusionRequest(
            excludedMemberIds = excludedIds,
            confirmedAtMs = clock.nowMs(),
            expectedEligibleSnapshot = expectedEligibleIds
        )
    }

    fun currentEligibleMemberIds(): Set<String> {
        val snap = activeConvoyMembership ?: return emptySet()
        val nonReady = _stuckExclusionMemberIds.value.toSet()
        return snap.meshParticipants.filterTo(LinkedHashSet()) { it !in nonReady }
    }

    private val attemptedProvisionAttempts = java.util.Collections.synchronizedSet(HashSet<String>())
    private val attemptedBackupRoomCodes = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var awareDiscoveryStartedMs: Long = 0L

    val offlineAvailability: StateFlow<OfflineAvailability> = coordinator.offlineAvailability

    val stateMachine: AutomaticSwitchStateMachine = LocalHealthSignalsProvider.createMachine(
        coordinator = coordinator,
        config = AntiFlappingConfig(
            allowOfflineWithoutRoute = true,
            soloOfflineRecoveryDwellMs = MeshConfig.SOLO_OFFLINE_RECOVERY_DWELL_MS
        ),
        clock = clock,
        onEmitTransitionDiagnostic = { from, to, reason ->
            _lastTransitionReason.value = "$from -> $to ($reason)"
        },
        // hasValidRoute is the transport's own live StateFlow; no separate probe needed
        onProbeMesh = null
    )

    val autoSwitchState: StateFlow<AutoSwitchState> = stateMachine.state

    val isOfflineEngineActive: StateFlow<Boolean> = coordinator.activeKind
        .map { it == PeerTransportKind.OFFLINE_MESH }
        .stateIn(scope, SharingStarted.Eagerly, coordinator.activeKind.value == PeerTransportKind.OFFLINE_MESH)

    fun resolveOnlineIdForMeshDevice(meshDeviceId: String): String? {
        val snap = activeConvoyMembership
        return if (snap != null) {
            resolveOnlineMemberId(meshDeviceId, snap)
        } else {
            cachedMeshToOnlineId[meshDeviceId]
        }
    }

    fun broadcastPositionNow(localId: String) {
        if (localId.isBlank()) return
        val linkAlive = runCatching { meshTransport.isLinkAlive.value }.getOrDefault(false)
        if (!linkAlive) return
        positionBridge?.maybeBuildRichPositionBroadcast(localId)?.let { posFrame ->
            meshTransport.sendControlFrame(posFrame)
        }
    }

    private var drivingJob: Job? = null

    private fun ActiveRideRepository.ActiveRide?.toMirrorSnapshot(): com.ridervoice.mesh.RoomMeshMirrorSnapshot? =
        this?.let { ride ->
            val cfg = ride.meshConfig ?: com.ridervoice.mesh.RoomMeshConfig.DEFAULT
            com.ridervoice.mesh.RoomMeshMirrorSnapshot(
                isLive = ride.phase == ActiveRideRepository.Phase.LIVE,
                offlineMeshEnabled = cfg.offlineMeshEnabled,
                optOut = cfg.optOut,
                automaticFallbackEnabled = cfg.automaticFallbackEnabled,
                warmStandbyEnabled = cfg.warmStandbyEnabled
            )
        }

    fun start() {
        if (!OfflineMeshGate.isBuildGateOpen() || OfflineMeshGate.decision() == com.ridervoice.mesh.GateDecision.DISABLED_BY_BUILD) return
        if (drivingJob?.isActive == true) return
        sessionHolder?.restoreBackupIfAllowed()
        healthSignalsProvider.startWatching()
        meshTransport.onlineIdentitySupplier = {
            if (liveKitManager.connectionState.value == ConnectionState.CONNECTED) {
                localOnlineIdentity()
            } else null
        }
        if (!scope.isActive) {
            scope = CoroutineScope(SupervisorJob() + dispatcher)
        }

        drivingJob = scope.launch {
            var currentLiveRideId: String? = null

            combine(
                activeRideRepository.state,
                OfflineMeshGate.settingsFlow
            ) { ride, settings -> ride to settings }
                .distinctUntilChangedBy { (r, settings) ->
                    val rideKey = if (r == null) null else listOf(
                        r.roomId,
                        r.phase,
                        r.meshConfig?.offlineMeshEnabled ?: true,
                        r.meshConfig?.optOut ?: false,
                        r.meshConfig?.automaticFallbackEnabled ?: true,
                        r.meshConfig?.warmStandbyEnabled ?: true
                    )
                    rideKey to settings
                }
                .collectLatest { (ride, _) ->
                if (ride == null || ride.phase != ActiveRideRepository.Phase.LIVE) {
                    // Phase.LOBBY / Phase.ENDING / null -> endSession, stop ticks, stop discovery, restore online transport
                    val wasRideLive = currentLiveRideId != null
                    if (wasRideLive) {
                        stateMachine.endSession()
                        currentLiveRideId = null
                    }
                    if (ride == null ||
                        ride.phase == ActiveRideRepository.Phase.ENDING ||
                        ride.meshConfig?.optOut == true ||
                        ride.meshConfig?.offlineMeshEnabled == false
                    ) {
                        wifiAwareLinkController.stop()
                        bleChainLinkController.stop()
                    }
                    if (ride == null || ride.phase == ActiveRideRepository.Phase.ENDING) {
                        attemptedProvisionAttempts.clear()
                        attemptedBackupRoomCodes.clear()
                        if (wasRideLive) {
                            sessionHolder?.clearBackup()
                        }
                    }
                    meshRuntimeSettings?.let { com.ridervoice.mesh.RoomMeshFlagMirror.sync(ride.toMirrorSnapshot(), it) }
                    coordinator.setOnlineSession(null)
                    _groupStatus.value = GroupConnectivityStatus.ONLINE_ALL
                    clearConvoySessionState()
                    if (wasRideLive) {
                        coordinator.onOnlineRideEnded(keepStandaloneMesh = isStandaloneSessionActive())
                    } else if (!isStandaloneSessionActive() &&
                        meshTransport.state.value != VoiceTransportState.STOPPED &&
                        stateMachine.state.value == AutoSwitchState.ONLINE
                    ) {
                        meshTransport.stop()
                    }
                    return@collectLatest
                }

                // Phase.LIVE (new rideId) -> beginSession, start evaluation ticks
                if (currentLiveRideId != ride.roomId) {
                    currentLiveRideId = ride.roomId
                    meshRuntimeSettings?.let { com.ridervoice.mesh.RoomMeshFlagMirror.sync(ride.toMirrorSnapshot(), it) }
                    stateMachine.beginSession(ride.roomId, clock.nowMs())
                    initConvoySessionState(ride)
                    statusNotifier?.warmUp()
                } else {
                    val updatedSnap = ride.convoyMembershipSnapshot
                    if (convoyCoordinator == null ||
                        (updatedSnap != null && updatedSnap.members != activeConvoyMembership?.members)
                    ) {
                        initConvoySessionState(ride)
                    }
                }
                // Phase.LIVE (same rideId) -> continue

                coordinator.setOnlineSession(
                    VoiceSession.Online(
                        url = ride.livekitUrl?.takeIf { it.isNotBlank() } ?: Constants.LIVEKIT_URL,
                        roomId = ride.roomId,
                        tokenProvider = { activeRideRepository.ensureFreshToken().getOrThrow() },
                        expectedLkRoomName = ride.lkRoomName
                    )
                )

                var netLostSinceMs: Long? = null
                var recoveryStableSinceMs: Long? = null
                var validatedOnlineWithoutLkSinceMs: Long? = null
                var probeFailedSinceMs: Long? = null
                var probeFailedWithoutLkSinceMs: Long? = null
                var offlineEnteredAtMs: Long? = if (coordinator.audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH) clock.nowMs() else null

                val rideSyncJob = scope.launch {
                    activeRideRepository.state.collect { updated ->
                        if (updated == null || updated.roomId != ride.roomId || updated.phase != ActiveRideRepository.Phase.LIVE) {
                            return@collect
                        }
                        val snap = updated.convoyMembershipSnapshot
                        if (convoyCoordinator == null && snap != null) {
                            initConvoySessionState(updated)
                        } else if (snap != null && snap != activeConvoyMembership) {
                            // Old indices are no longer meaningful. Drop queued observations and
                            // advertise identity immediately on the next control tick.
                            synchronized(queueLock) {
                                inboundDecisionQueue.clear()
                                inboundObservationQueue.clear()
                                activeConvoyMembership = snap
                            }
                            cachedMeshToOnlineId.clear()
                            lastIdentityAnnounceSentMs = 0L
                            burstRetryJob?.cancel()
                            lastConvoyOutput = null
                            inboundWakeSignal.trySend(Unit)
                            _moreThanSixParticipantsDisabled.value = snap.isMeshCapExceeded
                            (convoyPersistence as? EncryptedConvoyStateStore)?.saveMembership(snap)
                        }
                    }
                }

                try {
                while (isActive &&
                    activeRideRepository.state.value?.roomId == ride.roomId &&
                    activeRideRepository.state.value?.phase == ActiveRideRepository.Phase.LIVE &&
                    OfflineMeshGate.isOfflineAllowed()
                ) {
                    val currentRide = activeRideRepository.state.value ?: break
                    val membership = currentRide.convoyMembershipSnapshot ?: activeConvoyMembership
                    val isMeshCapExceeded = membership?.isMeshCapExceeded == true
                    _moreThanSixParticipantsDisabled.value = isMeshCapExceeded

                    if (!isMeshCapExceeded && sessionHolder != null) {
                        val normCode = currentRide.offlineBackupCode?.let {
                            com.ridervoice.mesh.session.OfflineSession.normalize(it)
                        }
                        val curBackupForRoom = secretProvider.getSessionForOnlineRide(currentRide.roomId)
                        // Re-provision backup session before its 8h TTL expires on long rides (1h renewal margin)
                        val backupNearExpiry = curBackupForRoom != null &&
                            curBackupForRoom.isExpired(System.currentTimeMillis() + 3_600_000L)
                        val attemptKey = "${currentRide.roomId}:$normCode"
                        if (backupNearExpiry && normCode != null) {
                            attemptedProvisionAttempts.remove(attemptKey)
                        }
                        if (normCode != null &&
                            (curBackupForRoom == null || backupNearExpiry || attemptedBackupRoomCodes[currentRide.roomId] != normCode) &&
                            attemptedProvisionAttempts.add(attemptKey)
                        ) {
                            if (sessionHolder.provisionFromBackupCode(normCode, roomId = currentRide.roomId)) {
                                attemptedBackupRoomCodes[currentRide.roomId] = normCode
                            }
                        }
                    }
                    val backup = if (isMeshCapExceeded) null else secretProvider.getSessionForOnlineRide(currentRide.roomId)
                    if (!isMeshCapExceeded && backup != null && OfflineMeshGate.isBuildGateOpen()) {
                        ensureChainLinks(
                            ride = currentRide,
                            membership = membership,
                            backup = backup,
                            localId = localOnlineIdentity(),
                            nowMs = clock.nowMs()
                        )
                    } else if (isMeshCapExceeded) {
                        wifiAwareLinkController.stop()
                        bleChainLinkController.stop()
                    }
                    if (!isMeshCapExceeded &&
                        (OfflineMeshGate.isWarmStandbyAllowed() || OfflineMeshGate.isAutomaticFallbackAllowed()) &&
                        backup != null &&
                        meshTransport.state.value in setOf(VoiceTransportState.STOPPED, VoiceTransportState.FAILED)
                    ) {
                        coordinator.ensureWarmStandbyDiscovery(backup)
                    }
                    if (backup == null && meshTransport.state.value == VoiceTransportState.CONNECTED &&
                        stateMachine.state.value == AutoSwitchState.ONLINE &&
                        !isStandaloneSessionActive()
                    ) {
                        meshTransport.stop()
                    }

                    val signals = healthSignalsProvider.sampleSignals()
                    val nowSample = clock.nowMs()
                    if (!signals.isHealthProbeSuccessful) {
                        if (probeFailedSinceMs == null) probeFailedSinceMs = nowSample
                    } else {
                        probeFailedSinceMs = null
                    }
                    val probeAndLkDown = !signals.isLiveKitConnected && !signals.isHealthProbeSuccessful
                    if (probeAndLkDown) {
                        if (probeFailedWithoutLkSinceMs == null) probeFailedWithoutLkSinceMs = nowSample
                    } else {
                        probeFailedWithoutLkSinceMs = null
                    }
                    // Never allow REST /health blips alone to override isLiveKitConnected while
                    // LiveKit WebRTC is CONNECTED on a validated network.
                    val effectiveSignals = computeEffectiveSignals(
                        signals = signals,
                        probeFailedSinceMs = probeFailedSinceMs,
                        probeFailedWithoutLkSinceMs = probeFailedWithoutLkSinceMs,
                        nowMs = nowSample
                    )
                    latestSignals = effectiveSignals

                    if (!isMeshCapExceeded &&
                        (stateMachine.state.value == AutoSwitchState.OFFLINE_ACTIVE ||
                            _localTransportState.value == LocalTransportState.OFFLINE_ACTIVE) &&
                        signals.shouldTriggerBackgroundReconnect() &&
                        (nowSample - lastBgReconnectAttemptMs) >= 4_000L
                    ) {
                        lastBgReconnectAttemptMs = nowSample
                        val lkTransport = coordinator.liveKitTransport as? LiveKitVoiceTransport
                        if (lkTransport != null) {
                            if (liveKitManager.currentRoomId == null &&
                                liveKitManager.connectionState.value in setOf(ConnectionState.DISCONNECTED, ConnectionState.FAILED)
                            ) {
                                if (bgSilentProbeJob?.isActive != true) {
                                    val probeSession = VoiceSession.Online(
                                        url = currentRide.livekitUrl?.takeIf { it.isNotBlank() } ?: Constants.LIVEKIT_URL,
                                        roomId = currentRide.roomId,
                                        tokenProvider = { activeRideRepository.ensureFreshToken().getOrThrow() },
                                        expectedLkRoomName = currentRide.lkRoomName
                                    )
                                    bgSilentProbeJob = scope.launch {
                                        if (coordinator.audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH) {
                                            com.ridervoice.mesh.util.runCatchingCancellable {
                                                lkTransport.connectSilentProbe(probeSession)
                                            }
                                        }
                                    }
                                }
                            } else {
                                lkTransport.triggerBackgroundReconnect()
                            }
                        }
                    }

                    val offlineAvailable = !isMeshCapExceeded &&
                        coordinator.offlineAvailability.value == OfflineAvailability.AVAILABLE

                    val convoyCoord = convoyCoordinator
                    val localId = localOnlineIdentity()
                    if (convoyCoord != null && membership != null && membership.isGroupFallbackEligible &&
                        localId != null && membership.isMeshParticipant(localId) && !isMeshCapExceeded
                    ) {
                        val now = nowSample
                        val localNetLost = !effectiveSignals.isValidatedInternet &&
                            !effectiveSignals.isLiveKitConnected &&
                            !effectiveSignals.isHealthProbeSuccessful
                        if (localNetLost) {
                            if (netLostSinceMs == null) netLostSinceMs = now
                            recoveryStableSinceMs = null
                        } else {
                            netLostSinceMs = null
                            val lkOk = effectiveSignals.isValidatedInternet &&
                                effectiveSignals.isLiveKitConnected &&
                                effectiveSignals.isHealthProbeSuccessful
                            if (lkOk) {
                                if (recoveryStableSinceMs == null) recoveryStableSinceMs = now
                            } else {
                                recoveryStableSinceMs = null
                            }
                        }
                        val totalLossConfirmed = netLostSinceMs != null && (now - netLostSinceMs) >= convoyConfig.failureConfirmationMs
                        val recoveryStable = recoveryStableSinceMs != null && (now - recoveryStableSinceMs) >= convoyConfig.recoveryStabilityMs

                        val inOfflineMode = convoyCoord.currentAcceptedDecision()?.mode == TransportMode.OFFLINE
                        if (inOfflineMode && !localNetLost && effectiveSignals.isValidatedInternet && !effectiveSignals.isLiveKitConnected) {
                            if (validatedOnlineWithoutLkSinceMs == null) validatedOnlineWithoutLkSinceMs = now
                        } else {
                            validatedOnlineWithoutLkSinceMs = null
                        }
                        val probingUnavailable = inOfflineMode && !localNetLost && effectiveSignals.isValidatedInternet && (
                            liveKitManager.connectionState.value == ConnectionState.FAILED ||
                                (validatedOnlineWithoutLkSinceMs != null && (now - validatedOnlineWithoutLkSinceMs) >= convoyConfig.recoveryStabilityMs + 4_000L)
                            )

                        val decisionsIn = drainBoundedDecisions()
                        val obsIn = drainBoundedObservations()

                        val lkReadiness = when (liveKitManager.connectionState.value) {
                            ConnectionState.CONNECTED -> if (recoveryStable) LiveKitReadiness.READY else LiveKitReadiness.CONNECTED_UNVERIFIED
                            ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> LiveKitReadiness.CONNECTING
                            ConnectionState.FAILED -> LiveKitReadiness.FAILED
                            ConnectionState.DISCONNECTED -> LiveKitReadiness.NOT_READY
                        }

                        val input = CoordinatorInput(
                            localMemberId = localId,
                            membership = membership,
                            currentDecision = convoyCoord.currentAcceptedDecision(),
                            observations = obsIn,
                            localNetLost = localNetLost,
                            localTotalLossConfirmed = totalLossConfirmed && offlineAvailable,
                            localLiveKitReadiness = lkReadiness,
                            localRecoveryStable = recoveryStable,
                            // Switch immediately to OFFLINE_ACTIVE upon confirmed internet loss while chains connect
                            localMeshRouteAvailable = offlineAvailable,
                            localExecutionState = _localTransportState.value,
                            generationHighWater = convoyCoord.currentGenerationHighWater(),
                            generationUnknown = convoyCoord.isGenerationUnknown(),
                            manualReadyAsserted = _manualReadyAsserted.value,
                            manualExclusionRequest = pendingExclusionRequest,
                            probingUnavailable = probingUnavailable,
                            incomingDecisions = decisionsIn
                        )
                        pendingExclusionRequest = null

                        val out = convoyCoord.evaluate(input)
                        lastConvoyOutput = out
                        _convoyModeState.value = out.convoyModeState
                        if (!localNetLost && _manualReadyAsserted.value && lkReadiness == LiveKitReadiness.READY) {
                            // Keep manualReadyAsserted only while offline/recovering
                        } else if (localNetLost) {
                            _manualReadyAsserted.value = false
                        }

                        var stuckMembers: List<String> = emptyList()
                        var showProtocolM = false
                        var needsBurst = false
                        var fallbackUnavailableReason: String? = null
                        for (act in out.actions) {
                            when (act) {
                                is TransportAction.SendControlBurst, is TransportAction.AdvertiseDecision -> needsBurst = true
                                is TransportAction.PromptRider -> {
                                    if (act.kind == PromptKind.STUCK_OFFLINE_EXCLUSION) {
                                        stuckMembers = act.memberIds
                                    } else if (act.kind == PromptKind.PROTOCOL_M_MANUAL_RETURN) {
                                        showProtocolM = true
                                    }
                                }
                                is TransportAction.ReportFallbackUnavailable -> {
                                    fallbackUnavailableReason = act.reason
                                    _lastTransitionReason.value = "ONLINE -> FALLBACK_UNAVAILABLE (${act.reason})"
                                }
                                else -> Unit
                            }
                        }
                        _stuckExclusionMemberIds.value = stuckMembers
                        _protocolMPromptActive.value = showProtocolM

                        // Forward the decision while discovery is still active. Waiting for Bluetooth
                        // or a silent LiveKit reconnect first can consume the entire remote ACK lease.
                        flushControlBurstIfAlive(membership, out, effectiveSignals, localId, needsBurst)
                        val executor = convoyExecutor
                        val soloRecoveryReady = inOfflineMode &&
                            _localTransportState.value == LocalTransportState.OFFLINE_ACTIVE &&
                            !effectiveSignals.hasValidMeshRoute &&
                            recoveryStable &&
                            !localNetLost &&
                            effectiveSignals.isOnlineRecoveredAndStable() &&
                            offlineEnteredAtMs != null &&
                            (now - offlineEnteredAtMs) >= MeshConfig.SOLO_OFFLINE_RECOVERY_DWELL_MS
                        if (soloRecoveryReady && executor != null && !executor.isInFlight()) {
                            bgSilentProbeJob?.cancelAndJoin()
                            bgSilentProbeJob = null
                            _localTransportState.value = LocalTransportState.STARTING_ONLINE
                            emitEdgeStatusNotifications()
                            val ok = withTimeoutOrNull(MeshConfig.HANDOFF_TIMEOUT_MS) {
                                coordinator.recoverToLiveKit()
                            } == true
                            if (ok) {
                                convoyCoord.resetToOnlineAfterSoloRecovery(now)
                                executor.resetAfterSoloRecovery()
                                burstRetryJob?.cancel()
                                burstRetryJob = null
                                lastConvoyOutput = null
                                pendingControlBurst = false
                                offlineEnteredAtMs = null
                                _convoyModeState.value = ConvoyModeState.ONLINE
                                _localTransportState.value = LocalTransportState.ONLINE_ACTIVE
                                _manualReadyAsserted.value = false
                                _lastTransitionReason.value = "Solo online recovery"
                            } else {
                                _localTransportState.value = LocalTransportState.OFFLINE_ACTIVE
                            }
                        } else if (executor != null) {
                            if (!executor.isInFlight()) {
                                val actual = when (coordinator.audioOwnershipArbiter.owner.value) {
                                    AudioOwner.OFFLINE_MESH -> SingleFlightHandoffExecutor.ActualTransport.OFFLINE
                                    AudioOwner.LIVEKIT -> SingleFlightHandoffExecutor.ActualTransport.ONLINE
                                    AudioOwner.NONE -> executor.currentActualTransport()
                                }
                                executor.setActualTransport(actual)
                            }
                            out.acceptedDecision?.let { executor.onDesiredDecision(it) }
                            val isOnlineCommitted = out.acceptedDecision?.mode == TransportMode.ONLINE &&
                                out.acceptedDecision.phase == com.ridervoice.mesh.convoy.DecisionPhase.ONLINE_COMMITTED
                            val cmd = executor.pollNextCommand(
                                nowMs = now,
                                canFallbackToMesh = offlineAvailable,
                                canRecoverToLiveKit = effectiveSignals.isValidatedInternet && (
                                    effectiveSignals.isLiveKitConnected ||
                                        _manualReadyAsserted.value ||
                                        isOnlineCommitted
                                    )
                            )
                            when (cmd) {
                                is SingleFlightHandoffExecutor.Command.RunFallback -> {
                                    _localTransportState.value = LocalTransportState.STARTING_OFFLINE
                                    emitEdgeStatusNotifications()
                                    val ok = withTimeoutOrNull(MeshConfig.HANDOFF_TIMEOUT_MS) {
                                        coordinator.fallbackToMesh(requireValidRoute = false)
                                    } == true
                                    executor.onHandoffFinished(cmd.decision.decisionId, ok, clock.nowMs())
                                    if (ok) {
                                        val doneMs = clock.nowMs()
                                        convoyCoord.recordActualAudioTransition(doneMs)
                                        offlineEnteredAtMs = doneMs
                                        _localTransportState.value = LocalTransportState.OFFLINE_ACTIVE
                                        _lastTransitionReason.value = "Convoy fallback gen=${cmd.decision.generation}"
                                    } else {
                                        _localTransportState.value = if (executor.hasExhaustedRetries()) {
                                            LocalTransportState.FALLBACK_UNAVAILABLE
                                        } else {
                                            LocalTransportState.STARTING_OFFLINE
                                        }
                                        _lastTransitionReason.value = "Convoy fallback failed gen=${cmd.decision.generation}"
                                    }
                                }
                                is SingleFlightHandoffExecutor.Command.RunRecovery -> {
                                    bgSilentProbeJob?.cancelAndJoin()
                                    bgSilentProbeJob = null
                                    _localTransportState.value = LocalTransportState.STARTING_ONLINE
                                    emitEdgeStatusNotifications()
                                    if (coordinator.liveKitTransport.state.value != VoiceTransportState.CONNECTED) {
                                        if (liveKitManager.connectionState.value == ConnectionState.CONNECTING) {
                                            withTimeoutOrNull(3_000L) {
                                                coordinator.liveKitTransport.state.first {
                                                    it == VoiceTransportState.CONNECTED ||
                                                        it == VoiceTransportState.FAILED ||
                                                        it == VoiceTransportState.STOPPED
                                                }
                                            }
                                        }
                                        if (coordinator.liveKitTransport.state.value != VoiceTransportState.CONNECTED) {
                                            val lkTransport = coordinator.liveKitTransport as? LiveKitVoiceTransport
                                            if (lkTransport != null) {
                                                val probeSession = VoiceSession.Online(
                                                    url = currentRide.livekitUrl?.takeIf { it.isNotBlank() } ?: Constants.LIVEKIT_URL,
                                                    roomId = currentRide.roomId,
                                                    tokenProvider = { activeRideRepository.ensureFreshToken().getOrThrow() },
                                                    expectedLkRoomName = currentRide.lkRoomName
                                                )
                                                com.ridervoice.mesh.util.runCatchingCancellable {
                                                    withTimeoutOrNull(3_000L) {
                                                        lkTransport.connectSilentProbe(probeSession)
                                                    }
                                                }
                                            }
                                        }
                                        if (liveKitManager.connectionState.value == ConnectionState.CONNECTED &&
                                            coordinator.liveKitTransport.state.value != VoiceTransportState.CONNECTED
                                        ) {
                                            withTimeoutOrNull(500L) {
                                                coordinator.liveKitTransport.state.first { it == VoiceTransportState.CONNECTED }
                                            }
                                        }
                                    }
                                    // A peer commit may arrive during a brief local reconnect. Keep mesh audio
                                    // until this phone's signaling link holds continuously as well.
                                    val linkReady = recoveryStable || awaitStableOnline(
                                        coordinator.liveKitTransport.state, convoyConfig.recoveryStabilityMs)
                                    val ok = linkReady && withTimeoutOrNull(MeshConfig.HANDOFF_TIMEOUT_MS) {
                                        coordinator.recoverToLiveKit()
                                    } == true
                                    executor.onHandoffFinished(cmd.decision.decisionId, ok, clock.nowMs())
                                    if (ok) {
                                        convoyCoord.recordActualAudioTransition(clock.nowMs())
                                        offlineEnteredAtMs = null
                                        _localTransportState.value = LocalTransportState.ONLINE_ACTIVE
                                        _manualReadyAsserted.value = false
                                        _lastTransitionReason.value = "Convoy recovery gen=${cmd.decision.generation}"
                                    } else {
                                        _localTransportState.value = if (
                                            coordinator.audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH ||
                                            convoyCoord.currentAcceptedDecision()?.mode == TransportMode.OFFLINE
                                        ) {
                                            LocalTransportState.OFFLINE_ACTIVE
                                        } else {
                                            LocalTransportState.RECOVERY_FAILED
                                        }
                                    }
                                }
                                null -> {
                                    _localTransportState.value = deriveLocalTransportState(
                                        convoyCoord = convoyCoord,
                                        localNetLost = localNetLost,
                                        owner = coordinator.audioOwnershipArbiter.owner.value,
                                        fallbackUnavailable = fallbackUnavailableReason != null
                                    )
                                    if (_localTransportState.value == LocalTransportState.OFFLINE_ACTIVE && offlineEnteredAtMs == null) {
                                        offlineEnteredAtMs = now
                                    } else if (_localTransportState.value == LocalTransportState.ONLINE_ACTIVE) {
                                        offlineEnteredAtMs = null
                                    }
                                }
                            }
                        }

                    } else {
                        stateMachine.evaluate(effectiveSignals, offlineAvailable = offlineAvailable)
                        _localTransportState.value = mapLegacyStateToLocalTransport(stateMachine.state.value, isMeshCapExceeded)
                    }

                    emitEdgeStatusNotifications()

                    // Accelerate mesh peer discovery as soon as local online loss starts so
                    // nearby phones exchange HELLO routes before fallback confirmation expires.
                    val isOwnerOffline = coordinator.audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH
                    val isOwnerLiveKit = coordinator.audioOwnershipArbiter.owner.value == AudioOwner.LIVEKIT
                    val activeControlHelper = lastConvoyOutput?.ackFor != null || burstRetryJob?.isActive == true
                    if (!isMeshCapExceeded && meshTransport.state.value == VoiceTransportState.CONNECTED) {
                        if (!isOwnerOffline) {
                            val suspectOrUnavailable = probeAndLkDown ||
                                (!effectiveSignals.isValidatedInternet && !effectiveSignals.isLiveKitConnected) ||
                                stateMachine.state.value in setOf(AutoSwitchState.ONLINE_SUSPECT, AutoSwitchState.FALLBACK_UNAVAILABLE) ||
                                _localTransportState.value in setOf(LocalTransportState.ONLINE_SUSPECT, LocalTransportState.FALLBACK_UNAVAILABLE)
                            if (suspectOrUnavailable || activeControlHelper) {
                                (meshTransport as? MeshControl)?.setCadence(MeshCadence.BOOST)
                            } else if (isOwnerLiveKit &&
                                effectiveSignals.isValidatedInternet &&
                                effectiveSignals.isLiveKitConnected &&
                                stateMachine.state.value == AutoSwitchState.ONLINE &&
                                _localTransportState.value == LocalTransportState.ONLINE_ACTIVE
                            ) {
                                (meshTransport as? MeshControl)?.setCadence(MeshCadence.STANDBY)
                            }
                        } else if (!activeControlHelper &&
                            _convoyModeState.value != ConvoyModeState.ONLINE_PROPOSED &&
                            offlineEnteredAtMs != null &&
                            (nowSample - offlineEnteredAtMs) >= 5_000L &&
                            meshTransport.cadence.value != MeshCadence.ACTIVE
                        ) {
                            (meshTransport as? MeshControl)?.setCadence(MeshCadence.ACTIVE)
                        }
                    }

                    val isLocalOffline = stateMachine.state.value == AutoSwitchState.OFFLINE_ACTIVE ||
                        coordinator.audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH
                    val unifiedPeers = buildUnifiedParticipantList(isLocalOffline)
                    _groupStatus.value = computeGroupConnectivity(isLocalOffline, unifiedPeers)

                    val isCurrentlyOffline = isLocalOffline ||
                        convoyCoord?.currentAcceptedDecision()?.mode == TransportMode.OFFLINE ||
                        _localTransportState.value == LocalTransportState.OFFLINE_ACTIVE
                    val isSuspectOrStarting =
                        _localTransportState.value == LocalTransportState.ONLINE_SUSPECT ||
                        _localTransportState.value == LocalTransportState.STARTING_OFFLINE ||
                        stateMachine.state.value == AutoSwitchState.ONLINE_SUSPECT ||
                        stateMachine.state.value == AutoSwitchState.STARTING_OFFLINE_MESH
                    val isRecoveringFast =
                        (isCurrentlyOffline && recoveryStableSinceMs != null) ||
                        _convoyModeState.value == ConvoyModeState.ONLINE_PROPOSED ||
                        _localTransportState.value == LocalTransportState.STARTING_ONLINE ||
                        stateMachine.state.value == AutoSwitchState.ONLINE_RECOVERING
                    healthSignalsProvider.setFastProbeMode(isSuspectOrStarting)
                    val tickDelayMs = if (isSuspectOrStarting || isRecoveringFast) MeshConfig.SUSPECT_TICK_MS else 1_000L
                    withTimeoutOrNull(tickDelayMs) { inboundWakeSignal.receive() }
                }
                } finally {
                    rideSyncJob.cancel()
                    convoyExecutor?.interruptHandoff(clock.nowMs())
                    healthSignalsProvider.setFastProbeMode(false)
                }

                if (!OfflineMeshGate.isOfflineAllowed()) {
                    val wasOffOnline = stateMachine.state.value != AutoSwitchState.ONLINE
                    if (wasOffOnline) {
                        stateMachine.beginSession(ride.roomId, clock.nowMs())
                    }
                    _groupStatus.value = GroupConnectivityStatus.ONLINE_ALL
                    if (meshTransport.state.value != VoiceTransportState.STOPPED && !isStandaloneSessionActive()) {
                        meshTransport.stop()
                    }
                    if (wasOffOnline) {
                        coordinator.onOnlineRideEnded(keepStandaloneMesh = false)
                    }
                } else if (meshTransport.state.value != VoiceTransportState.STOPPED &&
                    stateMachine.state.value == AutoSwitchState.ONLINE &&
                    !isStandaloneSessionActive()
                ) {
                    meshTransport.stop()
                }
            }
        }
    }

    internal fun buildUnifiedParticipantList(isLocalOffline: Boolean): List<UnifiedVoicePeer> {
        val rawMesh = (meshTransport.participants as? StateFlow<*>)?.value
        val meshPeers = (rawMesh as? List<*>)?.filterIsInstance<UnifiedVoicePeer>() ?: emptyList()
        if (isLocalOffline) {
            return meshPeers
        }
        val rawLk = (liveKitManager.participants as? StateFlow<*>)?.value
        val lkParticipants = (rawLk as? List<*>)?.filterIsInstance<com.ridervoice.models.Participant>() ?: emptyList()

        val session = secretProvider.backupSession.value
        val payloadKey = if (session != null && !session.isClosed) {
            try { session.payloadKey() } catch (_: IllegalStateException) { null }
        } else {
            null
        }

        val lkPeers = lkParticipants.map { p ->
            val tag = if (payloadKey != null) com.ridervoice.mesh.protocol.PayloadCrypto.computeOnlineIdTag(payloadKey, p.identity) else null
            UnifiedVoicePeer.fromOnline(
                OnlineParticipant(
                    identity = p.identity,
                    displayName = p.displayName?.takeIf { it.isNotBlank() } ?: p.identity,
                    isSpeaking = liveKitManager.activeSpeaker.value == p.identity,
                    isConnected = !p.isGhost
                ),
                onlineIdTag = tag
            )
        }

        val onlineTags = lkPeers.filter { it.isOnline }.mapNotNull { it.onlineIdTag }.toSet()
        val deduplicatedMeshPeers = if (onlineTags.isNotEmpty()) {
            meshPeers.filter { meshPeer ->
                val meshTag = meshPeer.onlineIdTag
                meshTag == null || meshTag !in onlineTags
            }
        } else {
            meshPeers
        }

        return if (deduplicatedMeshPeers.isEmpty()) lkPeers else lkPeers + deduplicatedMeshPeers
    }

    fun stop() {
        healthSignalsProvider.stopWatching()
        drivingJob?.cancel()
        drivingJob = null
        attemptedProvisionAttempts.clear()
        attemptedBackupRoomCodes.clear()
        awareDiscoveryStartedMs = 0L
        wifiAwareLinkController.stop()
        bleChainLinkController.stop()
        val endingSessionId = activeConvoyMembership?.sessionId
        val wasOffline = stateMachine.state.value != AutoSwitchState.ONLINE ||
            _localTransportState.value != LocalTransportState.ONLINE_ACTIVE ||
            coordinator.activeKind.value == PeerTransportKind.OFFLINE_MESH
        clearConvoySessionState()
        val keepStandalone = isStandaloneSessionActive()
        if (!keepStandalone && endingSessionId != null) {
            runCatching { convoyPersistence?.clear(endingSessionId) }
        }
        val cleanupScope = if (scope.isActive) scope else CoroutineScope(SupervisorJob() + dispatcher)
        cleanupScope.launch(kotlinx.coroutines.NonCancellable) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                stateMachine.endSession()
                if (wasOffline || !keepStandalone) {
                    coordinator.onOnlineRideEnded(keepStandaloneMesh = keepStandalone)
                }
                if (!keepStandalone) {
                    runCatching { meshTransport.stop() }
                    sessionHolder?.clearBackup()
                }
            }
        }
    }

    fun close() {
        stop()
        statusNotifier?.release()
        scope.cancel()
    }

    private fun initConvoySessionState(ride: ActiveRideRepository.ActiveRide) {
        val persistedState = convoyPersistence?.load(ConvoyHash.stableSessionUuid(ride.roomId))
        val snap = ride.convoyMembershipSnapshot ?: persistedState?.membership
        activeConvoyMembership = snap
        synchronized(queueLock) {
            inboundDecisionQueue.clear()
            inboundObservationQueue.clear()
        }
        pendingControlBurst = false
        lastBgReconnectAttemptMs = 0L
        bgSilentProbeJob?.cancel()
        bgSilentProbeJob = null
        burstRetryJob?.cancel()
        burstRetryJob = null
        lastNotifiedTransportState = null
        lastNotifiedAwareStatus = null
        lastNotifiedBleStatus = null
        lastStartingOnlineCueMs = 0L
        cachedMeshToOnlineId.clear()
        lastIdentityAnnounceSentMs = 0L
        topologyElectionEpoch = 0
        positionBridge?.clear()
        _topologyPlan.value = null
        _activeOfflineTransportMode.value = ActiveOfflineTransportMode.MANUAL_OR_NONE
        lastConvoyOutput = null
        pendingExclusionRequest = null
        _stuckExclusionMemberIds.value = emptyList()
        _protocolMPromptActive.value = false
        _manualReadyAsserted.value = false

        val localId = localOnlineIdentity()
        if (snap == null || localId.isNullOrBlank()) {
            convoyCoordinator = null
            convoyExecutor = null
            _convoyModeState.value = ConvoyModeState.ONLINE
            _localTransportState.value = LocalTransportState.ONLINE_ACTIVE
            return
        }
        _moreThanSixParticipantsDisabled.value = snap.isMeshCapExceeded
        val coord = ConvoyTransportCoordinator(
            localMemberId = localId,
            clock = MonotonicClock { clock.nowMs() },
            config = convoyConfig,
            persistence = convoyPersistence
        )
        coord.restoreFromPersistence(snap.sessionId)
        (convoyPersistence as? EncryptedConvoyStateStore)?.saveMembership(snap)
        // Reset legacy solo stateMachine when convoy coordinator activates so both machines never diverge
        if (snap.isGroupFallbackEligible) {
            scope.launch { stateMachine.endSession() }
        }
        convoyCoordinator = coord
        convoyExecutor = SingleFlightHandoffExecutor().apply {
            val initialActual = when (coordinator.audioOwnershipArbiter.owner.value) {
                AudioOwner.OFFLINE_MESH -> SingleFlightHandoffExecutor.ActualTransport.OFFLINE
                else -> SingleFlightHandoffExecutor.ActualTransport.ONLINE
            }
            setActualTransport(initialActual)
        }
        localIncarnation = EncryptedConvoyStateStore.generateSenderIncarnation()

        meshTransport.onControlPacketReceived = { pkt ->
            val currentSnap = activeConvoyMembership
            if (currentSnap != null && !currentSnap.isMeshCapExceeded) {
                val discriminator = pkt.payload.firstOrNull()
                if (discriminator == MeshControlExtension.DISCRIMINATOR_POSITION ||
                    discriminator == MeshControlExtension.DISCRIMINATOR_POSITION_V2
                ) {
                    val senderUid = resolveOnlineMemberId(pkt.sourceId, currentSnap)
                    if (senderUid != null && senderUid != localId) {
                        MeshControlExtension.decodePosition(pkt.payload, senderUid)?.let { fix ->
                            positionBridge?.recordRemotePosition(fix)
                        }
                    }
                } else if (discriminator == MeshControlExtension.DISCRIMINATOR_MEMBER_IDENTITY) {
                    MeshControlExtension.decodeMemberIdentity(pkt.payload)?.let { idMsg ->
                        val candidate = currentSnap.meshParticipants.getOrNull(idMsg.rosterIdx)
                        if (candidate != null) {
                            val expectedTag = ConvoyHash.computeProposerTag(currentSnap.sessionId, candidate)
                            if (expectedTag.contentEquals(idMsg.memberTag)) {
                                cachedMeshToOnlineId[pkt.sourceId] = candidate
                            }
                        }
                    }
                } else {
                    val res = ConvoyStateCodec.decode(pkt.payload, currentSnap.meshParticipants.size)
                    if (res is ConvoyStateDecodeResult.Ok) {
                        res.payload.decision?.let { enqueueBoundedDecision(it) }
                        val rxMs = clock.nowMs()
                        for (rec in res.payload.records) {
                            val originId = currentSnap.meshParticipants.getOrNull(rec.rosterIdx) ?: continue
                            enqueueBoundedObservation(rec.toObservation(originId, rxMs))
                        }
                    }
                }
            }
        }
        meshTransport.controlPayloadProvider = {
            val currentSnap = activeConvoyMembership
            val out = lastConvoyOutput
            val uid = localOnlineIdentity()
            val sig = latestSignals
            if (currentSnap != null && !currentSnap.isMeshCapExceeded && out != null && uid != null && sig != null) {
                buildControlPayloadBytes(currentSnap, out, sig, uid)
            } else null
        }
    }

    private fun clearConvoySessionState() {
        convoyCoordinator = null
        convoyExecutor = null
        activeConvoyMembership = null
        lastConvoyOutput = null
        pendingExclusionRequest = null
        synchronized(queueLock) {
            inboundDecisionQueue.clear()
            inboundObservationQueue.clear()
        }
        pendingControlBurst = false
        lastBgReconnectAttemptMs = 0L
        bgSilentProbeJob?.cancel()
        bgSilentProbeJob = null
        burstRetryJob?.cancel()
        burstRetryJob = null
        lastNotifiedTransportState = null
        lastNotifiedAwareStatus = null
        lastNotifiedBleStatus = null
        lastStartingOnlineCueMs = 0L
        cachedMeshToOnlineId.clear()
        lastIdentityAnnounceSentMs = 0L
        topologyElectionEpoch = 0
        positionBridge?.clear()
        _topologyPlan.value = null
        _activeOfflineTransportMode.value = ActiveOfflineTransportMode.MANUAL_OR_NONE
        meshTransport.controlPayloadProvider = null
        meshTransport.onControlPacketReceived = null
        _convoyModeState.value = ConvoyModeState.ONLINE
        _localTransportState.value = LocalTransportState.ONLINE_ACTIVE
        _stuckExclusionMemberIds.value = emptyList()
        _protocolMPromptActive.value = false
        _moreThanSixParticipantsDisabled.value = false
        _manualReadyAsserted.value = false
    }

    private fun buildControlPayloadBytes(
        membership: ConvoyMembershipSnapshot,
        out: CoordinatorOutput,
        signals: LocalHealthSignals,
        localId: String
    ): ByteArray? {
        val coord = convoyCoordinator ?: return null
        if (membership.isMeshCapExceeded) return null
        val meshIdx = membership.indexOfMeshParticipant(localId)
        if (meshIdx !in 0 until ConvoyMembershipSnapshot.MAX_MESH_PARTICIPANTS) return null
        val seq = coord.nextOwnReadinessSeq()
        val ackFor8 = out.ackFor ?: ByteArray(8)
        val ownRec = ConvoyReadinessWireRecord(
            rosterIdx = meshIdx,
            senderIncarnation = localIncarnation,
            seq = seq,
            livekitReady = signals.isLiveKitConnected && signals.isValidatedInternet,
            recoveryEligible = out.localRecoveryEligible,
            meshReady = signals.hasValidMeshRoute,
            netLost = !signals.isValidatedInternet && !signals.isLiveKitConnected,
            localMode = LocalModeWire.fromLocalTransportState(_localTransportState.value),
            readinessSource = out.readinessSource,
            baseGen = out.baseOfflineGen,
            ackFor = ackFor8,
            ageTenthsSec = 0,
            hops = 0
        )
        val now = clock.nowMs()
        val relays = coord.getReAdvertisableObservations(now).mapNotNull { obs ->
            val idx = membership.indexOfMeshParticipant(obs.memberId)
            if (idx !in 0 until ConvoyMembershipSnapshot.MAX_MESH_PARTICIPANTS || idx == meshIdx) return@mapNotNull null
            ConvoyReadinessWireRecord(
                rosterIdx = idx,
                senderIncarnation = obs.senderIncarnation,
                seq = obs.readinessSeq,
                livekitReady = obs.livekitReadiness == LiveKitReadiness.READY,
                recoveryEligible = obs.recoveryEligible,
                meshReady = obs.meshReadiness == com.ridervoice.mesh.convoy.MeshReadiness.ROUTE_AVAILABLE,
                netLost = obs.netState != com.ridervoice.mesh.convoy.NetState.HEALTHY,
                localMode = LocalModeWire.fromLocalTransportState(obs.localExecutionState),
                readinessSource = obs.readinessSource,
                baseGen = obs.baseGen,
                ackFor = obs.ackFor ?: ByteArray(8),
                ageTenthsSec = (obs.ageMs / 100).coerceIn(0, 0xFFFF),
                hops = obs.hops
            )
        }
        val allRecs = (listOf(ownRec) + relays).distinctBy { it.rosterIdx }.take(ConvoyMembershipSnapshot.MAX_MESH_PARTICIPANTS)
        return ConvoyStateCodec.encode(
            ConvoyStateWirePayload(
                decision = out.decisionToAdvertise,
                records = allRecs
            )
        )
    }

    private fun deriveLocalTransportState(
        convoyCoord: ConvoyTransportCoordinator,
        localNetLost: Boolean,
        owner: AudioOwner,
        fallbackUnavailable: Boolean = false
    ): LocalTransportState = when {
        convoyCoord.isGenerationUnknown() -> LocalTransportState.GENERATION_UNKNOWN
        convoyCoord.isGenerationExhausted() -> LocalTransportState.GENERATION_EXHAUSTED
        owner == AudioOwner.OFFLINE_MESH -> LocalTransportState.OFFLINE_ACTIVE
        convoyCoord.currentAcceptedDecision()?.mode == TransportMode.OFFLINE -> LocalTransportState.STARTING_OFFLINE
        fallbackUnavailable -> LocalTransportState.FALLBACK_UNAVAILABLE
        owner == AudioOwner.LIVEKIT && localNetLost -> LocalTransportState.ONLINE_SUSPECT
        owner == AudioOwner.LIVEKIT -> LocalTransportState.ONLINE_ACTIVE
        else -> LocalTransportState.ONLINE_ACTIVE
    }

    private fun mapLegacyStateToLocalTransport(
        state: AutoSwitchState,
        moreThanSix: Boolean
    ): LocalTransportState = when (state) {
        AutoSwitchState.ONLINE -> LocalTransportState.ONLINE_ACTIVE
        AutoSwitchState.ONLINE_SUSPECT -> LocalTransportState.ONLINE_SUSPECT
        AutoSwitchState.STARTING_OFFLINE_MESH -> LocalTransportState.STARTING_OFFLINE
        AutoSwitchState.OFFLINE_ACTIVE -> LocalTransportState.OFFLINE_ACTIVE
        AutoSwitchState.ONLINE_RECOVERING, AutoSwitchState.HANDING_BACK_TO_LIVEKIT -> LocalTransportState.STARTING_ONLINE
        AutoSwitchState.FALLBACK_UNAVAILABLE -> if (moreThanSix) LocalTransportState.VOICE_UNAVAILABLE else LocalTransportState.FALLBACK_UNAVAILABLE
        AutoSwitchState.SESSION_ENDED -> LocalTransportState.ONLINE_ACTIVE
    }

    private fun resolveOnlineMemberId(
        meshDeviceId: String,
        membership: ConvoyMembershipSnapshot,
        nodeOnlineTagOverride: String? = null
    ): String? {
        if (meshDeviceId in membership.meshParticipants) return meshDeviceId
        val peerTag = nodeOnlineTagOverride ?: meshTransport.participants.value
            .filterIsInstance<UnifiedVoicePeer>()
            .firstOrNull { it.id == meshDeviceId }
            ?.onlineIdTag
        if (peerTag != null) {
            if (peerTag in membership.meshParticipants) {
                cachedMeshToOnlineId[meshDeviceId] = peerTag
                return peerTag
            }
            val session = secretProvider.backupSession.value
            val key = if (session != null && !session.isClosed) {
                runCatching { session.payloadKey() }.getOrNull()
            } else null
            if (key != null) {
                val matched = membership.meshParticipants.firstOrNull { uid ->
                    PayloadCrypto.computeOnlineIdTag(key, uid) == peerTag
                }
                if (matched != null) {
                    cachedMeshToOnlineId[meshDeviceId] = matched
                    return matched
                }
            }
        }
        return cachedMeshToOnlineId[meshDeviceId]?.takeIf { it in membership.meshParticipants }
    }

    private fun isMemberPresentOnMesh(
        memberId: String,
        meshPeers: List<UnifiedVoicePeer>
    ): Boolean {
        val rawIds = meshPeers.mapNotNull { it.onlineIdTag ?: it.id }
        if (memberId in rawIds || meshPeers.any { it.id == memberId || cachedMeshToOnlineId[it.id] == memberId }) return true
        val session = secretProvider.backupSession.value
        val key = if (session != null && !session.isClosed) {
            runCatching { session.payloadKey() }.getOrNull()
        } else null
        key ?: return false
        val expectedTag = PayloadCrypto.computeOnlineIdTag(key, memberId)
        return expectedTag in rawIds
    }

    private fun buildOnlineGraphContext(
        membership: ConvoyMembershipSnapshot,
        localId: String
    ): Pair<Map<String, Set<String>>, Set<String>> {
        val snap = runCatching { meshTransport.currentGraphSnapshot() }.getOrNull()
            ?: return emptyMap<String, Set<String>>() to setOf(localId)
        val selfDeviceId = snap.selfId
        fun mapId(rawId: String): String? {
            if (rawId == selfDeviceId) return localId
            val nodeTag = snap.nodes[rawId]?.onlineIdTag
            return resolveOnlineMemberId(rawId, membership, nodeTag)
        }
        val adj = HashMap<String, MutableSet<String>>()
        for (edge in snap.edges) {
            val u = mapId(edge.from) ?: continue
            val v = mapId(edge.to) ?: continue
            if (u == v) continue
            adj.getOrPut(u) { LinkedHashSet() }.add(v)
            adj.getOrPut(v) { LinkedHashSet() }.add(u)
        }
        val reachable = LinkedHashSet<String>()
        val queue = java.util.ArrayDeque<String>()
        reachable.add(localId)
        queue.add(localId)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (nxt in adj[cur].orEmpty()) {
                if (reachable.add(nxt)) queue.add(nxt)
            }
        }
        return adj to reachable
    }

    private fun maybeBroadcastIdentityAndPosition(
        membership: ConvoyMembershipSnapshot,
        localId: String,
        nowMs: Long
    ) {
        val linkAlive = runCatching { meshTransport.isLinkAlive.value }.getOrDefault(false)
        if (!linkAlive) return
        if (positionBridge != null) {
            positionBridge.maybeBuildRichPositionBroadcast(localId)?.let { posFrame ->
                meshTransport.sendControlFrame(posFrame)
            }
        }
        if (lastIdentityAnnounceSentMs == 0L || (nowMs - lastIdentityAnnounceSentMs) >= MeshConfig.TOPOLOGY_SETTLE_MS) {
            val idx = membership.indexOfMeshParticipant(localId)
            if (idx in 0..255) {
                val myTag = ConvoyHash.computeProposerTag(membership.sessionId, localId)
                val frame = MeshControlExtension.encodeMemberIdentity(
                    MeshControlExtension.MemberIdentity(rosterIdx = idx, memberTag = myTag)
                )
                meshTransport.sendControlFrame(frame)
                lastIdentityAnnounceSentMs = nowMs
            }
        }
    }

    private fun ensureChainLinks(
        ride: ActiveRideRepository.ActiveRide,
        membership: ConvoyMembershipSnapshot?,
        backup: com.ridervoice.mesh.session.OfflineSession,
        localId: String?,
        nowMs: Long
    ) {
        val localLinkLevel = ride.meshConfig?.linkLevel ?: RiderLinkLevel.AUTO_AWARE_BLE_CHAIN
        if (!localLinkLevel.supportsAutoLink) {
            _topologyPlan.value = null
            _activeOfflineTransportMode.value = ActiveOfflineTransportMode.MANUAL_OR_NONE
            wifiAwareLinkController.stop()
            bleChainLinkController.stop()
            return
        }

        val isLiveOfflineVoice = _localTransportState.value == LocalTransportState.OFFLINE_ACTIVE ||
            _localTransportState.value == LocalTransportState.FALLBACK_UNAVAILABLE ||
            stateMachine.state.value == AutoSwitchState.OFFLINE_ACTIVE
        val awareStatusNow = wifiAwareLinkController.status.value
        val awareDiscovered = wifiAwareLinkController.discoveredPeerCount.value
        val awareActive = wifiAwareLinkController.activePeerCount.value
        val bleStatusNow = bleChainLinkController.status.value
        val bleActive = bleChainLinkController.activePeerCount.value

        val bleSupported = (ride.meshConfig?.bleChainSupported == true) ||
            bleChainLinkController.isBleSupported.value ||
            bleStatusNow !in setOf(BleChainStatus.UNSUPPORTED, BleChainStatus.MISSING_PERMISSION)
        val mode = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = localLinkLevel,
                awareStatus = awareStatusNow,
                bleSupported = bleSupported,
                bleAdapterEnabled = bleChainLinkController.isBluetoothAdapterEnabled(),
                awareActivePeers = awareActive,
                awareDiscoveredPeers = awareDiscovered
            )
        )
        _activeOfflineTransportMode.value = mode

        val effectiveLocalId = localId?.takeIf { it.isNotBlank() } ?: "local"
        val effectiveParticipants = if (membership != null && membership.isMeshParticipant(effectiveLocalId)) {
            membership.meshParticipants
        } else {
            listOf(effectiveLocalId)
        }
        val positionsMap = positionBridge?.snapshotPositions(effectiveLocalId).orEmpty()
        val plan = TopologyEngine.computePlan(
            meshParticipants = effectiveParticipants,
            positions = positionsMap,
            currentHostId = ride.hostUserId,
            electionEpoch = topologyElectionEpoch,
            preferChainMode = true
        )
        _topologyPlan.value = plan

        val (adj, reachable) = if (membership != null && membership.isMeshParticipant(effectiveLocalId)) {
            buildOnlineGraphContext(membership, effectiveLocalId)
        } else {
            emptyMap<String, Set<String>>() to setOf(effectiveLocalId)
        }
        val localPos = positionsMap[effectiveLocalId]
        val directTimeoutMs = runCatching { meshTransport.currentDirectTimeoutMs() }
            .getOrDefault(MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS)
        val expectUdp = meshTransport.state.value == VoiceTransportState.CONNECTED &&
            runCatching { meshTransport.isLinkAlive.value }.getOrDefault(false)

        val keepAwareAlive = (localLinkLevel == RiderLinkLevel.AUTO_AWARE_BLE_CHAIN ||
            localLinkLevel == RiderLinkLevel.AUTO_AWARE_CHAIN) &&
            awareStatusNow !in setOf(WifiAwareStatus.UNSUPPORTED, WifiAwareStatus.MISSING_PERMISSION)
        if (keepAwareAlive) {
            wifiAwareLinkController.ensureActive(
                session = backup,
                runtimeContext = AwareRuntimeContext(
                    localMemberId = effectiveLocalId,
                    meshParticipants = effectiveParticipants,
                    plannedChain = plan.orderedChain,
                    localLatE6 = localPos?.latE6 ?: 0,
                    localLonE6 = localPos?.lonE6 ?: 0,
                    hasValidGps = localPos?.isAccurate() == true,
                    isLiveOfflineVoice = isLiveOfflineVoice,
                    directTimeoutMs = directTimeoutMs,
                    graphAdjacency = adj,
                    reachableMemberIds = reachable,
                    p2pFallbackReady = false,
                    expectUdpTraffic = expectUdp
                )
            )
        } else {
            wifiAwareLinkController.pauseForFallback()
        }

        val keepBleAlive = (localLinkLevel == RiderLinkLevel.AUTO_AWARE_BLE_CHAIN ||
            localLinkLevel == RiderLinkLevel.AUTO_BLE_CHAIN) &&
            bleSupported &&
            bleStatusNow !in setOf(BleChainStatus.UNSUPPORTED, BleChainStatus.MISSING_PERMISSION)
        if (!keepAwareAlive || awareDiscovered > 0 || awareActive > 0) {
            awareDiscoveryStartedMs = 0L
        } else if (awareStatusNow == WifiAwareStatus.DISCOVERING && awareDiscoveryStartedMs == 0L) {
            awareDiscoveryStartedMs = nowMs
        }
        if (keepBleAlive) {
            val awareUsableForBle = keepAwareAlive && (
                awareActive > 0 ||
                    awareDiscovered > 0 ||
                    awareStatusNow == WifiAwareStatus.ATTACHING ||
                    (awareStatusNow == WifiAwareStatus.DISCOVERING &&
                        (awareDiscoveryStartedMs == 0L || (nowMs - awareDiscoveryStartedMs) < 8_000L))
                )
            bleChainLinkController.ensureActive(
                session = backup,
                runtimeContext = BleRuntimeContext(
                    localMemberId = effectiveLocalId,
                    meshParticipants = effectiveParticipants,
                    plannedChain = plan.orderedChain,
                    isWifiAwareSupported = awareUsableForBle,
                    activeAwarePeerTags = wifiAwareLinkController.activePeerMemberTags.value,
                    isLiveOfflineVoice = isLiveOfflineVoice,
                    graphAdjacency = adj
                )
            )
        } else {
            bleChainLinkController.stop()
        }

        if (membership != null && localId != null && membership.isMeshParticipant(localId)) {
            maybeBroadcastIdentityAndPosition(membership, localId, nowMs)
        }

        val chainText = if (plan.isChainMode && plan.orderedChain.isNotEmpty()) {
            plan.orderedChain.joinToString("↔") { it.take(4) }
        } else {
            "${awareActive + bleActive} links"
        }
        val topoSummary = when (mode) {
            ActiveOfflineTransportMode.HYBRID_AWARE_BLE_CHAIN -> "HYBRID CHAIN ($chainText)"
            ActiveOfflineTransportMode.WIFI_AWARE_CHAIN -> "AWARE CHAIN ($chainText)"
            ActiveOfflineTransportMode.BLE_L2CAP_CHAIN -> "BLE L2CAP CHAIN ($chainText)"
            else -> "CHAIN IDLE"
        }
        val awareDiag = wifiAwareLinkController.status.value.name +
            (runCatching { wifiAwareLinkController.lastErrorDetail.value }.getOrNull()?.let { " ($it)" } ?: "")
        val bleDiag = bleChainLinkController.status.value.name +
            (runCatching { bleChainLinkController.lastErrorDetail.value }.getOrNull()?.let { " ($it)" } ?: "")
        runCatching {
            meshTransport.diagnosticsRepo.updateLinkMetadata(
                linkLevel = localLinkLevel.wireName,
                p2pStatus = "BLE:$bleDiag",
                p2pGoIp = "",
                selectedGoId = "",
                awareCapability = if (ride.meshConfig?.wifiAwareSupported == true) "SUPPORTED" else "UNSUPPORTED",
                awareStatus = awareDiag,
                activeTransportMode = mode.wireName,
                topologySummary = topoSummary
            )
        }
    }

    private fun emitEdgeStatusNotifications() {
        val notifier = statusNotifier ?: return
        val deafened = runCatching { meshTransport.deafened.value }.getOrDefault(false)
        val curState = _localTransportState.value
        val prevState = lastNotifiedTransportState
        val nowMs = clock.nowMs()
        if (curState != prevState) {
            lastNotifiedTransportState = curState
            val event = when (curState) {
                LocalTransportState.STARTING_OFFLINE -> if (prevState !in setOf(
                        LocalTransportState.STARTING_OFFLINE,
                        LocalTransportState.FALLBACK_UNAVAILABLE
                    )
                ) MeshStatusEvent.STARTING_OFFLINE else null
                LocalTransportState.OFFLINE_ACTIVE -> if (prevState !in setOf(
                        LocalTransportState.OFFLINE_ACTIVE,
                        LocalTransportState.STARTING_ONLINE,
                        LocalTransportState.RECOVERY_FAILED
                    )
                ) MeshStatusEvent.OFFLINE_ACTIVE else null
                LocalTransportState.STARTING_ONLINE -> {
                    if (lastStartingOnlineCueMs == 0L || (nowMs - lastStartingOnlineCueMs) >= 12_000L) {
                        lastStartingOnlineCueMs = nowMs
                        MeshStatusEvent.STARTING_ONLINE
                    } else null
                }
                LocalTransportState.ONLINE_ACTIVE -> if (prevState in setOf(
                        LocalTransportState.OFFLINE_ACTIVE,
                        LocalTransportState.STARTING_ONLINE,
                        LocalTransportState.RECOVERY_FAILED
                    )
                ) {
                    lastStartingOnlineCueMs = 0L
                    MeshStatusEvent.ONLINE_RECOVERED
                } else null
                else -> null
            }
            event?.let { notifier.notify(it, isDeafened = deafened) }
        }

        val curAware = wifiAwareLinkController.status.value
        val prevAware = lastNotifiedAwareStatus
        val curBle = bleChainLinkController.status.value
        val prevBle = lastNotifiedBleStatus
        if (curAware != prevAware || curBle != prevBle) {
            lastNotifiedAwareStatus = curAware
            lastNotifiedBleStatus = curBle
            if (curAware == WifiAwareStatus.DISABLED_WIFI_OFF && prevAware != WifiAwareStatus.DISABLED_WIFI_OFF) {
                val bleDown = curBle in setOf(BleChainStatus.DISABLED_BT_OFF, BleChainStatus.UNSUPPORTED, BleChainStatus.IDLE)
                // Always post notification/alert when Wi-Fi turns off (suppress audio speech only if BLE keeps mesh alive).
                notifier.notifyWifiOffStatus(bleBackupActive = !bleDown, isDeafened = deafened || !bleDown)
            } else if (curAware != WifiAwareStatus.DISABLED_WIFI_OFF && prevAware == WifiAwareStatus.DISABLED_WIFI_OFF) {
                notifier.clearWifiOffAlert()
            }
        }
    }
}
