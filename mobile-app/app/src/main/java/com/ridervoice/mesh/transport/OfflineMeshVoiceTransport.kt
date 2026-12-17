package com.ridervoice.mesh.transport

import androidx.annotation.VisibleForTesting
import com.ridervoice.mesh.audio.AudioTrackSink
import com.ridervoice.mesh.audio.HardwarePttPort
import com.ridervoice.mesh.audio.MeshAudioRouteController
import com.ridervoice.mesh.audio.MeshVoxBridge
import com.ridervoice.mesh.audio.MicController
import com.ridervoice.mesh.audio.MicControllerImpl
import com.ridervoice.mesh.audio.MicRules
import com.ridervoice.mesh.audio.MicInputs
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.MeshLog
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.audio.AudioRecordSource
import com.ridervoice.mesh.audio.CaptureStart
import com.ridervoice.mesh.audio.MultiSourceJitterBufferManager
import com.ridervoice.mesh.audio.OfflineAudioCapture
import com.ridervoice.mesh.audio.OfflineAudioPlayback
import com.ridervoice.mesh.diagnostics.MeshDiagnosticsRepository
import com.ridervoice.mesh.diagnostics.MeshDiagnosticsSnapshot
import com.ridervoice.mesh.forwarding.ForwardingEngine
import com.ridervoice.mesh.forwarding.TtlPolicy
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.identity.MeshIdentity
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.MeshLink
import com.ridervoice.mesh.link.MeshLinkState
import com.ridervoice.mesh.link.NoOpWifiNetworkWatcher
import com.ridervoice.mesh.link.WifiNetworkWatcher
import com.ridervoice.mesh.link.NetworkLocks
import com.ridervoice.mesh.link.NoNetworkLocks
import com.ridervoice.mesh.link.UdpMeshLink
import com.ridervoice.mesh.protocol.ReplayWindow
import com.ridervoice.mesh.protocol.ShortIdDirectory
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.SessionManager
import com.ridervoice.mesh.util.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Full offline mesh implementation of [VoiceTransport] and [MeshControl].
 * Manages the mesh network lifecycle, forwarding engine, jitter buffer, and audio capture/playback.
 */
class OfflineMeshVoiceTransport(
    val audioOwnershipArbiter: AudioOwnershipArbiter,
    private val onAudioRouteChanged: (AudioRoute) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val monotonicClock: () -> Long = {
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrNull()?.takeIf { it != 0L }
            ?: (System.nanoTime() / 1_000_000L)
    },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val gateAllowed: () -> Boolean = { OfflineMeshGate.isOfflineAllowed() },
    private val linkFactory: () -> MeshLink = {
        UdpMeshLink(
            bindPort = MeshConfig.MESH_PORT,
            gateAllowed = gateAllowed,
            dispatcher = dispatcher,
            clock = clock,
            monotonicClock = monotonicClock
        )
    },
    private val locks: NetworkLocks = NoNetworkLocks,
    private val wifiWatcher: WifiNetworkWatcher = NoOpWifiNetworkWatcher,
    val diagnosticsRepo: MeshDiagnosticsRepository = MeshDiagnosticsRepository(),
    private val broadcastProvider: () -> List<MeshEndpoint> = {
        UdpMeshLink.discoverBroadcastEndpoints(MeshConfig.MESH_PORT)
    },
    private val hasMicPermission: () -> Boolean = { true },
    private val audioRecordFactory: (() -> AudioRecordSource?)? = null,
    private val audioTrackFactory: (() -> AudioTrackSink?)? = null,
    val routeController: MeshAudioRouteController? = null,
    val hardwarePttPort: HardwarePttPort? = null,
    private val identityProvider: () -> MeshIdentity,
    private val peerFilterPort: com.ridervoice.mesh.forwarding.PeerFilterPort =
        com.ridervoice.mesh.forwarding.PeerFilterPort { id ->
            com.ridervoice.mesh.forwarding.PeerFilterHolder.port?.shouldAccept(id) ?: true
        },
    var onlineIdentitySupplier: () -> String? = { null }
) : VoiceTransport, MeshControl {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    @Volatile var controlPayloadProvider: (() -> ByteArray?)? = null
    @Volatile var onControlPacketReceived: ((com.ridervoice.mesh.protocol.MeshPacket) -> Unit)? = null
    @Volatile var onSosReceived: ((com.ridervoice.mesh.topology.MeshControlExtension.MeshSosAlert) -> Unit)? = null
    private val seenSosAlertIds = java.util.Collections.synchronizedSet(HashSet<String>())
    private val _incomingSosAlert = MutableStateFlow<com.ridervoice.mesh.topology.MeshControlExtension.MeshSosAlert?>(null)
    val incomingSosAlert: StateFlow<com.ridervoice.mesh.topology.MeshControlExtension.MeshSosAlert?> = _incomingSosAlert.asStateFlow()

    fun dismissIncomingSosAlert() {
        _incomingSosAlert.value = null
    }
    private var sessionExpiryJob: Job? = null
    private val startMutex = Mutex()
    private var locksHeld = false
    private var multicastHeld = false
    private val linkRestartMutex = Mutex()
    private var linkSupervisorJob: Job? = null
    private var wifiWatcherJob: Job? = null
    private val _state = MutableStateFlow(VoiceTransportState.STOPPED)
    override val state: StateFlow<VoiceTransportState> = _state.asStateFlow()

    val diagnostics: StateFlow<MeshDiagnosticsSnapshot> = diagnosticsRepo.snapshot

    private val _isLinkAlive = MutableStateFlow(true)
    private var activeIdentity: MeshIdentity? = null

    val currentIdentity: MeshIdentity
        get() = activeIdentity ?: identityProvider().also { activeIdentity = it }

    fun updateLocalDisplayName(displayName: String) {
        val trimmed = displayName.trim()
        if (trimmed.isNotEmpty() && activeIdentity?.displayName != trimmed) {
            activeIdentity = currentIdentity.copy(displayName = trimmed)
        }
    }

    private fun currentProjector(): MeshPeerProjector =
        MeshPeerProjector(currentIdentity, diagnosticsRepo, monotonicClock)

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var lastForwardingEngineForTest: ForwardingEngine? = null

    override val isLinkAlive: StateFlow<Boolean> = _isLinkAlive.asStateFlow()

    val helloIntervalMs = java.util.concurrent.atomic.AtomicLong(MeshConfig.HELLO_INTERVAL_MS)
    private val _cadence = MutableStateFlow(MeshCadence.STANDBY)
    override val cadence: StateFlow<MeshCadence> = _cadence.asStateFlow()
    @Volatile
    private var timeoutPolicy: CadenceTimeoutPolicy? = null
    private val cadenceWakeSignal = Channel<Unit>(Channel.CONFLATED)
    override fun setHelloIntervalMs(intervalMs: Long) {
        val prev = helloIntervalMs.getAndSet(intervalMs)
        if (intervalMs < prev) {
            cadenceWakeSignal.trySend(Unit)
        }
    }

    override fun setCadence(cadence: MeshCadence) {
        if (cadence == _cadence.value) return
        _cadence.value = cadence
        timeoutPolicy?.onCadenceChanged(cadence)
        setHelloIntervalMs(cadence.intervalMs)
    }

    private val _audioRoute = MutableStateFlow(AudioRoute.SPEAKER)
    val audioRoute: StateFlow<AudioRoute> = routeController?.activeRoute ?: _audioRoute.asStateFlow()

    private val _deafened = MutableStateFlow(false)
    val deafened: StateFlow<Boolean> = _deafened.asStateFlow()
    @Volatile private var preDeafenUserMuted: Boolean = false
    @Volatile var hardwarePttEnabled: Boolean = true
        private set
    @Volatile var noiseCancellationEnabled: Boolean = true
        private set

    fun setHybridVoxMode(enabled: Boolean) {
        micController.setHybridVoxMode(enabled)
    }

    fun setHardwarePttEnabled(enabled: Boolean) {
        hardwarePttEnabled = enabled
        if (!enabled && micController.pttHeld.value) {
            micController.setPttPressed(false)
        }
    }

    fun setNoiseCancellationEnabled(enabled: Boolean) {
        noiseCancellationEnabled = enabled
        audioCapture?.setNoiseSuppressionEnabled(enabled)
    }

    override val micController: MicController = MicControllerImpl(
        audioEnabled = { audioPlayback != null },
        applyCapture = { syncMicCaptureLocked() },
        voxDetector = com.ridervoice.audio.VoxDetector(
            cfg = com.ridervoice.audio.VoxConfig(
                initialFloor = 260f,
                minFloor = 140f,
                openRatio = 3.1f,
                closeRatio = 1.8f,
                attackMs = 60,
                holdMs = 950,
                lpCutoffHz = 3400f,
                minOpenThreshold = 760f
            )
        ),
        scope = scope,
        clock = clock
    )

    private suspend fun syncMicCaptureLocked() = startMutex.withLock {
        val effectiveWant = MicRules.captureWanted(
            MicInputs(
                audioEnabled = audioPlayback != null,
                micToggleOn = micController.micToggleOn.value,
                pttHeld = micController.pttHeld.value,
                voxEnabled = micController.voxEnabled.value,
                voxArmed = micController.voxArmed.value,
                userMuted = micController.userMuted.value
            )
        )
        applyCaptureLocked(effectiveWant)
    }

    private suspend fun applyCaptureLocked(want: Boolean) {
        micWanted = want
        val cap = audioCapture
        if (cap == null) {
            _micState.value = if (want) (if (hasMicPermission()) MicState.STARTING else MicState.PERMISSION_DENIED) else MicState.OFF
            return
        }
        if (paused) {
            _micState.value = MicState.MUTED
            return
        }
        cap.setMicEnabled(want)
        if (want) {
            if (_state.value == VoiceTransportState.CONNECTED &&
                audioOwnershipArbiter.owner.value !in setOf(AudioOwner.OFFLINE_MESH, AudioOwner.LIVEKIT)
            ) {
                audioOwnershipArbiter.tryClaimOfflineMesh()
            }
            var res = cap.start()
            if (res == CaptureStart.HardwareFailed) {
                for (attempt in 1..2) {
                    delay(120L)
                    res = cap.start()
                    if (res != CaptureStart.HardwareFailed) break
                }
            }
            _micState.value = res.toMicState()
            if (res == CaptureStart.HardwareFailed) {
                scheduleHardwareBusyCaptureRetryLocked(cap)
            }
        } else {
            captureRetryJob?.cancel()
            captureRetryJob = null
            cap.stop()
            _currentAmplitude.value = 0f
            _micState.value = MicState.OFF
        }
    }

    private fun scheduleHardwareBusyCaptureRetryLocked(aCapture: OfflineAudioCapture) {
        captureRetryJob?.cancel()
        captureRetryJob = transportScope?.launch {
            for (waitMs in longArrayOf(400L, 800L, 1_200L)) {
                delay(waitMs)
                val shouldStop = startMutex.withLock {
                    if (!isActive || audioOwnershipArbiter.owner.value != AudioOwner.OFFLINE_MESH || audioCapture !== aCapture) {
                        return@withLock true
                    }
                    if (_micState.value != MicState.HARDWARE_BUSY || paused || !micWanted) {
                        return@withLock true
                    }
                    val retryRes = aCapture.start()
                    _micState.value = retryRes.toMicState()
                    retryRes != CaptureStart.HardwareFailed
                }
                if (shouldStop) break
            }
        }
    }

    @Volatile var hardwarePttEnabledProvider: () -> Boolean = { true }

    val voxBridge: MeshVoxBridge = MeshVoxBridge(
        this,
        hardwarePttPort = hardwarePttPort,
        dispatcher = dispatcher,
        hardwarePttEnabledProvider = { hardwarePttEnabledProvider() }
    )

    private val _currentAmplitude = MutableStateFlow(0f)
    val currentAmplitude: StateFlow<Float> = _currentAmplitude.asStateFlow()

    private fun updateAmplitudeFromPcm(pcm: ByteArray) {
        if (pcm.size < 2) {
            _currentAmplitude.value = 0f
            return
        }
        var sumSq = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
            sumSq += sample * sample
            count++
            i += 2
        }
        _currentAmplitude.value = if (count > 0) kotlin.math.sqrt(sumSq / count).toFloat() else 0f
    }

    private val _micState = MutableStateFlow(MicState.OFF)
    override val micState: StateFlow<MicState> = _micState.asStateFlow()

    private val _participants = MutableStateFlow<List<UnifiedVoicePeer>>(emptyList())
    override val participants: StateFlow<List<UnifiedVoicePeer>> = _participants.asStateFlow()

    private val _activeSpeakers = MutableStateFlow<Set<String>>(emptySet())
    override val activeSpeakers: StateFlow<Set<String>> = _activeSpeakers.asStateFlow()

    override val audioOwner: StateFlow<AudioOwner> = audioOwnershipArbiter.owner

    private val _audioFailure = MutableStateFlow<EnableAudioResult.Failure?>(null)
    val audioFailure: StateFlow<EnableAudioResult.Failure?> = _audioFailure.asStateFlow()

    private val _hasValidRoute = MutableStateFlow(false)
    override val hasValidRoute: StateFlow<Boolean> = _hasValidRoute.asStateFlow()

    private var transportScope: CoroutineScope? = null
    private var heartbeatJob: Job? = null
    private var frameListenerJob: Job? = null
    private var peerProjectorJob: Job? = null
    private var expireJob: Job? = null
    private var playbackSpeakersJob: Job? = null
    private var howlingMonitorJob: Job? = null
    @Volatile private var captureRetryJob: Job? = null
    private var voiceTxJob: Job? = null
    internal data class CapturedAudioFrame(val pcm: ByteArray, val captureNanos: Long = 0L, val isGated: Boolean = false)
    private var voiceTxChannel: Channel<CapturedAudioFrame>? = null
    val voiceTxChannelDrops = java.util.concurrent.atomic.AtomicLong(0L)

    /** Optional announcement hooks wired by DI (keeps mesh/ isolated from announcements/ UI). */
    var onPeerPresenceAnnouncement: ((connected: Boolean, peerId: String, displayName: String?, isDeafened: Boolean) -> Unit)? = null
    var onHowlingAnnouncement: ((isDeafened: Boolean) -> Unit)? = null
    var onWarmUpAnnouncements: (() -> Unit)? = null
    private val peerAnnounceLock = Any()
    private val announcedConnectedPeers = LinkedHashMap<String, String>()
    private var peerPresenceSeeded = false

    @Volatile private var cachedLocalIp: String = ""
    @Volatile private var cachedBroadcastAddr: String = "255.255.255.255"
    @Volatile private var zeroNeighborsSinceMs: Long = clock()

    private var sessionManager: SessionManager? = null
    private var link: MeshLink? = null
    private var graphRepository: MeshGraphRepository? = null
    private var routingTable: RoutingTable? = null
    private var forwardingEngine: ForwardingEngine? = null
    private var jitterManager: MultiSourceJitterBufferManager? = null
    private var audioCapture: OfflineAudioCapture? = null
    private var audioPlayback: OfflineAudioPlayback? = null

    private var currentSession: OfflineSession? = null

    override suspend fun startDiscoveryOnly(session: OfflineSession) {
        val running = currentSession
        val active = _state.value == VoiceTransportState.CONNECTED || _state.value == VoiceTransportState.STARTING
        if (active && running != null && running.sessionId != session.sessionId) {
            stop()
        }
        startMutex.withLock {
            if (_state.value == VoiceTransportState.CONNECTED || _state.value == VoiceTransportState.STARTING) {
                if (currentSession?.sessionId == session.sessionId) return@withLock
            }

            if (!gateAllowed() || session.isClosed) {
                _state.value = VoiceTransportState.FAILED
                return@withLock
            }

            _state.value = VoiceTransportState.STARTING
            currentSession = session
            zeroNeighborsSinceMs = clock()
            helloIntervalMs.set(MeshConfig.STANDBY_HELLO_INTERVAL_MS)

            val currentIdentity = identityProvider()
            activeIdentity = currentIdentity

            val sManager = SessionManager(session, currentIdentity.deviceId, clock, monotonicClock)
            sessionManager = sManager

            val policy = CadenceTimeoutPolicy(monotonicClock).also { timeoutPolicy = it }
            _cadence.value = MeshCadence.STANDBY

            val gRepo = MeshGraphRepository(
                selfId = currentIdentity.deviceId,
                selfName = currentIdentity.displayName,
                clock = clock,
                monotonicClock = monotonicClock,
                neighborTimeoutMsProvider = { policy.directTimeoutMs() },
                remoteReportTimeoutMsProvider = { policy.remoteReportTimeoutMs() }
            ).apply {
                selfOnlineTagProvider = {
                    if (session.isClosed) {
                        null
                    } else {
                        onlineIdentitySupplier()?.let { onlineId ->
                            try {
                                if (!session.isClosed) {
                                    com.ridervoice.mesh.protocol.PayloadCrypto.computeOnlineIdTag(session.payloadKey(), onlineId)
                                } else {
                                    null
                                }
                            } catch (_: IllegalStateException) {
                                null
                            }
                        }
                    }
                }
            }
            graphRepository = gRepo

            val rTable = RoutingTable()
            routingTable = rTable

            val replayWindow = ReplayWindow()
            val shortIdDir = ShortIdDirectory()
            val ttlPolicy = TtlPolicy(clock = clock, monotonicClock = monotonicClock)

            val jManager = MultiSourceJitterBufferManager(clock = monotonicClock)
            jitterManager = jManager

            val uLink = linkFactory()
            (uLink as? UdpMeshLink)?.setExpiryWindowProvider { policy.directTimeoutMs() }
            (uLink as? com.ridervoice.mesh.link.CompositeMeshLink)?.apply {
                setExpiryWindowProvider { policy.directTimeoutMs() }
                onNewAwareEndpoint = { cadenceWakeSignal.trySend(Unit) }
            }
            link = uLink

            val fEngine = ForwardingEngine(
                selfId = currentIdentity.deviceId,
                selfName = currentIdentity.displayName,
                sessionManager = sManager,
                graphRepository = gRepo,
                routingTable = rTable,
                replayWindow = replayWindow,
                shortIdDirectory = shortIdDir,
                ttlPolicy = ttlPolicy,
                link = uLink,
                clock = clock,
                monotonicClock = monotonicClock,
                onLocalVoicePacket = { pkt ->
                    jManager.onVoicePacket(pkt.sourceId, pkt.sequence, pkt.payload, pkt.epoch, pkt.audioFormat)
                },
                peerFilterPort = peerFilterPort,
                onlineIdentitySupplier = { onlineIdentitySupplier() },
                onLocalControlPacket = { pkt ->
                    val sos = com.ridervoice.mesh.topology.MeshControlExtension.decodeSos(pkt.payload)
                    if (sos != null) {
                        if (seenSosAlertIds.add(sos.alertId)) {
                            _incomingSosAlert.value = sos
                            onSosReceived?.invoke(sos)
                        }
                    } else {
                        onControlPacketReceived?.invoke(pkt)
                    }
                },
                neighborTimeoutMsProvider = { policy.directTimeoutMs() }
            )
            fEngine.onFormatChangedListener = {
                if (!com.ridervoice.mesh.FeatureFlags.OFFLINE_FORMAT_SWITCH_PRESERVE_OTHER_SOURCES) {
                    jManager.resetAll()
                }
            }
            forwardingEngine = fEngine
            lastForwardingEngineForTest = fEngine

            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            transportScope = scope

            // Start incoming frame listener BEFORE starting link
            frameListenerJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                uLink.incomingFrames.collect { frame: MeshFrame ->
                    com.ridervoice.diagnostics.PowerProbe.recordMeshPacket()
                    fEngine.onIncomingFrame(frame)
                }
            }

            uLink.start()
            if (uLink.state.value != com.ridervoice.mesh.link.MeshLinkState.RUNNING) {
                frameListenerJob?.cancel()
                frameListenerJob = null
                scope.cancel()
                transportScope = null
                link = null
                _state.value = VoiceTransportState.FAILED
                _isLinkAlive.value = false
                if (locksHeld) {
                    locks.release()
                    locksHeld = false
                }
                return@withLock
            }

            locks.acquireMulticast()
            multicastHeld = true
            wifiWatcher.start()

            var restartJob: Job? = null
            linkSupervisorJob = scope.launch {
                uLink.state.collect { linkState ->
                    val isRunning = linkState == MeshLinkState.RUNNING
                    _isLinkAlive.value = isRunning
                    if (linkState == MeshLinkState.FAILED &&
                        (_state.value == VoiceTransportState.CONNECTED || _state.value == VoiceTransportState.STARTING) &&
                        restartJob?.isActive != true
                    ) {
                        restartJob = launch {
                            var backoffMs = 250L
                            val failureStartMs = clock()
                            while (isActive && uLink.state.value != MeshLinkState.RUNNING && (_state.value == VoiceTransportState.CONNECTED || _state.value == VoiceTransportState.STARTING)) {
                                val now = clock()
                                if (now - failureStartMs >= 30_000L) {
                                    MeshLog.w("MeshTransport", "Link supervisor: persistent restart failure for 30s -> marking FAILED")
                                    _state.value = VoiceTransportState.FAILED
                                    _isLinkAlive.value = false
                                    break
                                }
                                delay(backoffMs)
                                backoffMs = (backoffMs * 2).coerceAtMost(4_000L)
                                linkRestartMutex.withLock {
                                    try {
                                        if (uLink.state.value != MeshLinkState.RUNNING) {
                                            if (uLink is com.ridervoice.mesh.link.CompositeMeshLink) {
                                                uLink.restartPrimaryOnly()
                                            } else {
                                                uLink.stop()
                                                uLink.start()
                                            }
                                        }
                                    } catch (e: Exception) {
                                        if (e is CancellationException) throw e
                                        MeshLog.w("MeshTransport", "Link supervisor restart failed: ${e.message}")
                                    }
                                }
                            }
                            _isLinkAlive.value = (uLink.state.value == MeshLinkState.RUNNING)
                            updateProjectedPeers(gRepo.currentSnapshot())
                        }
                    } else if (isRunning) {
                        restartJob?.cancel()
                        restartJob = null
                    }
                    updateProjectedPeers(gRepo.currentSnapshot())
                }
            }

            wifiWatcherJob = scope.launch {
                @OptIn(kotlinx.coroutines.FlowPreview::class)
                wifiWatcher.wifiEvents.debounce(500L).collect { event ->
                    if (_state.value == VoiceTransportState.CONNECTED) {
                        MeshLog.d("MeshTransport", "Wi-Fi change ($event): rebinding primary UDP link")
                        linkRestartMutex.withLock {
                            try {
                                if (uLink is com.ridervoice.mesh.link.CompositeMeshLink) {
                                    uLink.restartPrimaryOnly()
                                } else {
                                    uLink.stop()
                                    uLink.start()
                                }
                                _isLinkAlive.value = (uLink.state.value == MeshLinkState.RUNNING)
                                cachedLocalIp = UdpMeshLink.getLocalIpAddress() ?: ""
                                cachedBroadcastAddr = UdpMeshLink.getLocalBroadcastAddress()
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                MeshLog.w("MeshTransport", "Link restart on Wi-Fi change failed: ${e.message}")
                            }
                        }
                    }
                }
            }

            // Periodic discovery / heartbeat job (every 1.5s)
            heartbeatJob = scope.launch {
                cachedLocalIp = UdpMeshLink.getLocalIpAddress() ?: ""
                cachedBroadcastAddr = UdpMeshLink.getLocalBroadcastAddress()
                while (isActive && !session.isClosed) {
                    val broadcastEndpoints = broadcastProvider()
                    cachedBroadcastAddr = broadcastEndpoints.firstOrNull()?.host ?: cachedBroadcastAddr
                    if (cachedLocalIp.isBlank()) {
                        cachedLocalIp = UdpMeshLink.getLocalIpAddress() ?: ""
                    }
                    try {
                        if (!isActive || session.isClosed) break
                        fEngine.originateHello(broadcastEndpoints)
                        controlPayloadProvider?.invoke()?.let { ctrlBytes ->
                            if (ctrlBytes.size <= MeshConfig.MAX_CONTROL_PAYLOAD_BYTES && !session.isClosed) {
                                fEngine.originateControl(ctrlBytes, broadcastEndpoints)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalStateException) {
                        if (session.isClosed) {
                            MeshLog.d("MeshTransport", "Heartbeat stopped cleanly (${e.message})")
                            break
                        }
                        MeshLog.w("MeshTransport", "Transient heartbeat IllegalStateException (retrying): ${e.message}")
                    } catch (e: Exception) {
                        MeshLog.w("MeshTransport", "Transient heartbeat error (retrying): ${e.message}")
                    }
                    com.ridervoice.diagnostics.PowerProbe.recordMeshPacket()
                    kotlinx.coroutines.withTimeoutOrNull(helloIntervalMs.get()) {
                        cadenceWakeSignal.receive()
                    }
                }
            }

            // Periodic graph expiry sweep (every 500ms)
            expireJob = scope.launch {
                while (isActive) {
                    delay(500L)
                    val expired = gRepo.expire()
                    if (expired) {
                        rTable.recompute(gRepo.currentSnapshot(), monotonicClock())
                    }
                    updateProjectedPeers(gRepo.currentSnapshot())
                }
            }

            // Project mesh peers to UnifiedVoicePeer flow and monitor route availability
            peerProjectorJob = scope.launch {
                gRepo.snapshots.collect { snapshot ->
                    updateProjectedPeers(snapshot)
                }
            }

            updateProjectedPeers(gRepo.currentSnapshot())

            // Periodic session expiry sweep
            sessionExpiryJob?.cancel()
            val remaining = session.expiresAt - clock()
            if (remaining > 0L) {
                sessionExpiryJob = scope.launch {
                    delay(remaining)
                    MeshLog.w("MeshTransport", "session expired id=${session.sessionId.take(8)}")
                    stop()
                }
            }

            _state.value = VoiceTransportState.CONNECTED
        }
    }

    private fun updateProjectedPeers(snapshot: com.ridervoice.mesh.graph.MeshGraphSnapshot) {
        val now = clock()
        val monoNow = monotonicClock()
        val speakers = audioPlayback?.activeSpeakers?.value ?: emptySet()
        val directAlive = graphRepository?.directNeighbors()?.count { (monoNow - it.lastSeen) <= 10_000L } ?: 0
        val endpointAlive = link?.endpoints()?.size ?: 0
        val authNeighbors10s = maxOf(directAlive, endpointAlive)
        if (authNeighbors10s > 0) {
            zeroNeighborsSinceMs = now
        }
        val zeroSecs = if (authNeighbors10s > 0) 0L else ((now - zeroNeighborsSinceMs) / 1000L).coerceAtLeast(0L)

        val rates = link?.datagramRates() ?: Pair(0, 0)
        val byteRates = link?.byteRates() ?: Pair(0, 0)
        val jStats = jitterManager?.stats()
        val underruns = audioPlayback?.underrunCount ?: 0L
        val trackUnderruns = audioPlayback?.trackUnderrunCount ?: 0L
        val concealedMid = audioPlayback?.concealedMidTalkspurt ?: 0L
        val rxToPlayout = jitterManager?.averagePlayoutDelayMs() ?: 0.0
        val bleDrops = (link as? com.ridervoice.mesh.link.CompositeMeshLink)?.droppedBleOutgoingFrames() ?: 0L
        val capOverruns = audioCapture?.overrunCount?.get() ?: 0L

        val result = currentProjector().project(
            snapshot = snapshot,
            sessionManager = sessionManager,
            routingTable = routingTable,
            forwardingEngine = forwardingEngine,
            speakers = speakers,
            linkState = link?.state?.value ?: MeshLinkState.STOPPED,
            localIp = cachedLocalIp,
            broadcastAddress = cachedBroadcastAddr,
            authenticatedNeighborsLast10s = authNeighbors10s,
            secondsWithZeroNeighbours = zeroSecs,
            selfIdOverride = currentIdentity.deviceId,
            txDatagramsPerSec = rates.first,
            rxDatagramsPerSec = rates.second,
            txBytesPerSec = byteRates.first,
            rxBytesPerSec = byteRates.second,
            jitterStats = jStats,
            playoutUnderruns = underruns,
            trackUnderrunCount = trackUnderruns,
            concealedMidTalkspurt = concealedMid,
            rxToPlayoutMs = rxToPlayout,
            voiceTxChannelDrops = voiceTxChannelDrops.get(),
            bleOutgoingDrops = bleDrops,
            captureOverruns = capOverruns
        ) ?: return

        _hasValidRoute.value = result.hasValidRoute
        _activeSpeakers.value = result.activeSpeakers
        _participants.value = result.participants

        val peerCb = onPeerPresenceAnnouncement
        val offlineAudioActive = audioPlayback != null && audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH
        if (peerCb != null && offlineAudioActive) {
            val currentOnline = LinkedHashMap<String, String>()
            for (p in result.participants) {
                if (p.id != currentIdentity.deviceId && p.isOnline) {
                    currentOnline[p.id] = p.name
                }
            }
            val joined = mutableListOf<Pair<String, String>>()
            val left = mutableListOf<Pair<String, String>>()
            synchronized(peerAnnounceLock) {
                if (!peerPresenceSeeded) {
                    // The first snapshot can already contain the peer who just joined.
                    currentOnline.forEach { (id, name) -> joined.add(id to name) }
                    announcedConnectedPeers.clear()
                    announcedConnectedPeers.putAll(currentOnline)
                    peerPresenceSeeded = true
                } else {
                    for ((id, name) in currentOnline) {
                        if (!announcedConnectedPeers.containsKey(id)) {
                            joined.add(id to name)
                        }
                    }
                    for ((id, prevName) in announcedConnectedPeers) {
                        if (!currentOnline.containsKey(id)) {
                            left.add(id to prevName)
                        }
                    }
                    announcedConnectedPeers.clear()
                    announcedConnectedPeers.putAll(currentOnline)
                }
            }
            val isDeaf = _deafened.value
            for ((id, name) in joined) {
                peerCb(true, id, name, isDeaf)
            }
            for ((id, prevName) in left) {
                peerCb(false, id, prevName, isDeaf)
            }
        }
    }

    private fun failEnable(failure: EnableAudioResult.Failure): EnableAudioResult.Failure {
        playbackSpeakersJob?.cancel()
        playbackSpeakersJob = null
        howlingMonitorJob?.cancel()
        howlingMonitorJob = null
        captureRetryJob?.cancel()
        captureRetryJob = null
        synchronized(peerAnnounceLock) {
            announcedConnectedPeers.clear()
            peerPresenceSeeded = false
        }
        voiceTxJob?.cancel()
        voiceTxJob = null
        voiceTxChannel?.close()
        voiceTxChannel = null
        audioCapture?.stop()
        audioCapture = null
        _currentAmplitude.value = 0f
        audioPlayback?.stop()
        audioPlayback = null
        micController.setRemotePlaybackActive(false, clock())
        routeController?.releaseCommunicationMode()
        if (locksHeld) {
            locks.release()
            locksHeld = false
        }
        audioOwnershipArbiter.releaseSync(AudioOwner.OFFLINE_MESH)
        _micState.value = MicState.OFF
        return failure
    }

    override suspend fun enableAudio(): EnableAudioResult = startMutex.withLock {
        try {
            enableAudioLocked()
        } catch (e: Exception) {
            failEnable(EnableAudioResult.Failure(EnableAudioResult.Failure.Code.UNEXPECTED, e.javaClass.simpleName))
            throw e
        }
    }

    private suspend fun enableAudioLocked(): EnableAudioResult {
        if (_state.value != VoiceTransportState.CONNECTED) {
            return failEnable(EnableAudioResult.Failure(EnableAudioResult.Failure.Code.NOT_CONNECTED, "Mesh transport must be in discovery/CONNECTED state before enabling audio"))
        }
        if (audioPlayback != null && audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH) {
            return EnableAudioResult.Success // Already enabled
        }

        val roomAlreadyOwnedPttSession = (hardwarePttPort?.isSessionActive == true) ||
            (hardwarePttPort?.onMicToggleRequest != null) ||
            (audioOwnershipArbiter.owner.value == AudioOwner.LIVEKIT)

        if (!audioOwnershipArbiter.tryClaimOfflineMesh()) {
            return failEnable(EnableAudioResult.Failure.OwnershipDenied)
        }

        val jManager = jitterManager ?: return failEnable(EnableAudioResult.Failure(EnableAudioResult.Failure.Code.NOT_INITIALIZED, "JitterManager not initialized"))
        val fEngine = forwardingEngine ?: return failEnable(EnableAudioResult.Failure(EnableAudioResult.Failure.Code.NOT_INITIALIZED, "ForwardingEngine not initialized"))

        val aPlayback = OfflineAudioPlayback(
            jitterManager = jManager,
            gateAllowed = gateAllowed,
            dispatcher = dispatcher,
            audioTrackFactory = audioTrackFactory
        )
        audioPlayback = aPlayback
        aPlayback.setDeafened(_deafened.value)
        aPlayback.setDucking(duckingActive)
        val playbackStarted = aPlayback.start()
        val hasHardwareAudioTrack = try {
            android.media.AudioTrack.getMinBufferSize(
                MeshConfig.SAMPLE_RATE,
                android.media.AudioFormat.CHANNEL_OUT_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT
            ) > 0
        } catch (_: Exception) {
            false
        }
        if (!playbackStarted && (audioTrackFactory != null || hasHardwareAudioTrack)) {
            return failEnable(EnableAudioResult.Failure(EnableAudioResult.Failure.Code.PLAYBACK_START_FAILED))
        }

        playbackSpeakersJob?.cancel()
        playbackSpeakersJob = transportScope?.launch {
            aPlayback.activeSpeakers.collectLatest { speakers ->
                _activeSpeakers.value = speakers
                micController.setRemotePlaybackActive(speakers.isNotEmpty() && !_deafened.value, clock())
                graphRepository?.currentSnapshot()?.let { updateProjectedPeers(it) }
            }
        }
        howlingMonitorJob?.cancel()
        howlingMonitorJob = transportScope?.launch {
            var lastAlertTs = micController.howlingAlert.value
            micController.howlingAlert.collect { ts ->
                if (ts > 0L && ts != lastAlertTs) {
                    lastAlertTs = ts
                    onHowlingAnnouncement?.invoke(_deafened.value)
                }
            }
        }
        onWarmUpAnnouncements?.invoke()

        if (!locksHeld) {
            locks.acquire()
            locksHeld = true
        }
        routeController?.acquireCommunicationMode()
        routeController?.activeRoute?.value?.let { route ->
            _audioRoute.value = route
            micController.setOpenRatio(openRatioForRoute(route))
            micController.setSpeakerRoute(route == AudioRoute.SPEAKER)
        }

        val txProcessor = com.ridervoice.mesh.audio.VoiceAudioProcessor(
            enableHighPass = true,
            targetRms = 5_200.0,
            minSpeechRms = 180.0,
            minGain = 1.0,
            maxGain = 3.2
        )
        val txChannel = Channel<CapturedAudioFrame>(
            capacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            onUndeliveredElement = { voiceTxChannelDrops.incrementAndGet() }
        )
        voiceTxChannel = txChannel
        voiceTxJob?.cancel()
        voiceTxJob = transportScope?.launch {
            for (frame in txChannel) {
                fEngine.originateVoice(frame.pcm, frame.captureNanos, frame.isGated)
            }
        }

        val aCapture = OfflineAudioCapture(
            gateAllowed = gateAllowed,
            canClaimAudio = { audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH },
            hasMicPermission = hasMicPermission,
            dispatcher = dispatcher,
            audioRecordFactory = audioRecordFactory,
            onPcmFrame = { pcm ->
                val ch = voiceTxChannel
                if (ch != null) {
                    ch.trySend(CapturedAudioFrame(pcm, 0L))
                } else {
                    fEngine.originateVoice(pcm, 0L)
                }
            }
        )
        val readFailures = ArrayDeque<Long>()
        aCapture.onReadFailure = { generation ->
            transportScope?.launch {
                startMutex.withLock {
                    if (audioCapture !== aCapture || !aCapture.canRetryRead(generation) || paused || !micWanted ||
                        audioOwnershipArbiter.owner.value != AudioOwner.OFFLINE_MESH) return@withLock
                    _micState.value = MicState.HARDWARE_BUSY
                    // Avoid an infinite restart loop on devices that repeatedly lose AudioRecord.
                    val now = clock()
                    while (readFailures.isNotEmpty() && now - readFailures.first() >= 30_000L) readFailures.removeFirst()
                    if (readFailures.size < 3) {
                        readFailures.addLast(now)
                        scheduleHardwareBusyCaptureRetryLocked(aCapture)
                    }
                }
            }
        }
        aCapture.setNoiseSuppressionEnabled(noiseCancellationEnabled)
        aCapture.setHardwareAecEnabled(_audioRoute.value != AudioRoute.BLUETOOTH)
        aCapture.onFrameWithTimestamp = { pcm, nanos ->
            val ch = voiceTxChannel
            if (ch != null) {
                ch.trySend(CapturedAudioFrame(pcm, nanos))
            } else {
                fEngine.originateVoice(pcm, nanos)
            }
        }
        aCapture.onGatedFrame = { pcm, nanos ->
            val ch = voiceTxChannel
            if (ch != null) {
                ch.trySend(CapturedAudioFrame(pcm, nanos, isGated = true))
            } else {
                fEngine.originateVoice(pcm, nanos, isGated = true)
            }
        }
        aCapture.frameGate = { pcm: ByteArray ->
            updateAmplitudeFromPcm(pcm)
            val transmit = micController.shouldTransmitPcmFrame(pcm)
            if (transmit) {
                txProcessor.processFrame(pcm, inPlace = true)
            } else {
                txProcessor.onSilence()
            }
            transmit
        }
        micController.onPreRollFrames = { preRoll ->
            val ch = voiceTxChannel
            for (f in preRoll) {
                val conditioned = txProcessor.processFrame(f, inPlace = false)
                if (ch != null) {
                    ch.trySend(CapturedAudioFrame(conditioned, 0L))
                } else {
                    fEngine.originateVoice(conditioned, 0L)
                }
            }
        }
        val wantCapture = MicRules.captureWanted(
            MicInputs(
                audioEnabled = true,
                micToggleOn = micController.micToggleOn.value,
                pttHeld = micController.pttHeld.value,
                voxEnabled = micController.voxEnabled.value,
                voxArmed = micController.voxArmed.value,
                userMuted = micController.userMuted.value
            )
        )
        audioCapture = aCapture
        aCapture.setMicEnabled(wantCapture)

        if (wantCapture) {
            micWanted = true
            _micState.value = MicState.STARTING
            var res = aCapture.start()
            if (res == CaptureStart.HardwareFailed) {
                for (attempt in 1..2) {
                    delay(120L)
                    res = aCapture.start()
                    if (res != CaptureStart.HardwareFailed) break
                }
            }
            _micState.value = res.toMicState()
            when (res) {
                CaptureStart.GateClosed -> return failEnable(EnableAudioResult.Failure.GateClosed)
                CaptureStart.NotOwner   -> return failEnable(EnableAudioResult.Failure.OwnershipDenied)
                CaptureStart.HardwareFailed -> {
                    // Schedule bounded background capture retry so receive-only fallback auto-recovers
                    // once WebRTC finishes asynchronous AudioRecord disposal (>240 ms).
                    scheduleHardwareBusyCaptureRetryLocked(aCapture)
                }
                else -> Unit    // NoPermission: receive-only, reported through micState
            }
        }
        voxBridge.attach(roomAlreadyOwnedPttSession)
        return EnableAudioResult.Success
    }

    override suspend fun disableAudio() = startMutex.withLock {
        captureRetryJob?.cancel()
        captureRetryJob = null
        voxBridge.detach()
        routeController?.releaseCommunicationMode()
        playbackSpeakersJob?.cancel()
        playbackSpeakersJob = null
        howlingMonitorJob?.cancel()
        howlingMonitorJob = null
        synchronized(peerAnnounceLock) {
            announcedConnectedPeers.clear()
            peerPresenceSeeded = false
        }
        voiceTxJob?.cancel()
        voiceTxJob = null
        voiceTxChannel?.close()
        voiceTxChannel = null
        audioCapture?.stop()
        audioCapture = null
        _currentAmplitude.value = 0f
        _micState.value = MicState.OFF

        audioPlayback?.stop()
        audioPlayback = null
        micController.setRemotePlaybackActive(false, clock())

        if (locksHeld) {
            locks.release()
            locksHeld = false
        }
        audioOwnershipArbiter.release(AudioOwner.OFFLINE_MESH)
    }

    override suspend fun pauseCaptureOnly() {
        startMutex.withLock {
            captureRetryJob?.cancel()
            captureRetryJob = null
            audioCapture?.stop()
            _micState.value = MicState.MUTED
        }
    }

    override suspend fun resumeCaptureOnly() {
        startMutex.withLock {
            if (audioOwnershipArbiter.owner.value == AudioOwner.OFFLINE_MESH) {
                val cap = audioCapture
                if (cap != null) {
                    val wantCapture = MicRules.captureWanted(
                        MicInputs(
                            audioEnabled = true,
                            micToggleOn = micController.micToggleOn.value,
                            pttHeld = micController.pttHeld.value,
                            voxEnabled = micController.voxEnabled.value,
                            voxArmed = micController.voxArmed.value,
                            userMuted = micController.userMuted.value
                        )
                    )
                    if (wantCapture) {
                        micWanted = true
                        _micState.value = MicState.STARTING
                        var res = cap.start()
                        if (res == CaptureStart.HardwareFailed) {
                            for (attempt in 1..2) {
                                delay(120L)
                                res = cap.start()
                                if (res != CaptureStart.HardwareFailed) break
                            }
                        }
                        _micState.value = res.toMicState()
                        if (res == CaptureStart.HardwareFailed) {
                            scheduleHardwareBusyCaptureRetryLocked(cap)
                        }
                    } else {
                        micWanted = false
                        _micState.value = MicState.OFF
                    }
                }
            }
        }
    }

    override suspend fun start(session: VoiceSession) {
        val offlineSession = when (session) {
            is VoiceSession.Offline -> session.session
            is VoiceSession.Online -> throw IllegalArgumentException("OfflineMeshVoiceTransport cannot start online session")
        }
        _audioFailure.value = null
        try {
            startDiscoveryOnly(offlineSession)
            setCadence(MeshCadence.ACTIVE)
            if (_state.value == VoiceTransportState.CONNECTED) {
                val audioRes = runCatchingCancellable { enableAudio() }.getOrElse { err ->
                    EnableAudioResult.Failure(EnableAudioResult.Failure.Code.UNEXPECTED, err.javaClass.simpleName)
                }
                if (audioRes is EnableAudioResult.Failure) {
                    com.ridervoice.mesh.MeshLog.w("MeshTransport", "enableAudio failed during start: ${audioRes.code} - stopping transport")
                    stop()
                    _audioFailure.value = audioRes
                    _state.value = VoiceTransportState.FAILED
                    return
                }
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { stop() }
            throw ce
        }
    }

    override suspend fun stop() = startMutex.withLock {
        withContext(NonCancellable) {
            voxBridge.detach()
            _state.value = VoiceTransportState.STOPPED
            runCatching { forwardingEngine?.originateBye() }

            sessionExpiryJob?.cancel()
            sessionExpiryJob = null

            linkSupervisorJob?.cancel()
            linkSupervisorJob = null
            wifiWatcherJob?.cancel()
            wifiWatcherJob = null
            wifiWatcher.stop()
            if (multicastHeld) {
                locks.releaseMulticast()
                multicastHeld = false
            }
            _isLinkAlive.value = false
            heartbeatJob?.cancel()
            heartbeatJob = null
            frameListenerJob?.cancel()
            frameListenerJob = null
            peerProjectorJob?.cancel()
            peerProjectorJob = null
            expireJob?.cancel()
            expireJob = null
            playbackSpeakersJob?.cancel()
            playbackSpeakersJob = null
            howlingMonitorJob?.cancel()
            howlingMonitorJob = null
            captureRetryJob?.cancel()
            captureRetryJob = null
            synchronized(peerAnnounceLock) {
                announcedConnectedPeers.clear()
                peerPresenceSeeded = false
            }
            voiceTxJob?.cancel()
            voiceTxJob = null
            voiceTxChannel?.close()
            voiceTxChannel = null

            audioCapture?.stop()
            audioCapture = null

            audioPlayback?.stop()
            audioPlayback = null
            routeController?.releaseCommunicationMode()

            link?.stop()
            link = null

            transportScope?.cancel()
            transportScope = null
            sessionManager = null
            graphRepository = null
            routingTable = null
            forwardingEngine?.close()
            forwardingEngine = null
            jitterManager = null
            currentSession = null

            _hasValidRoute.value = false
            _participants.value = emptyList()
            _activeSpeakers.value = emptySet()
            diagnosticsRepo.reset()
            if (locksHeld) {
                locks.release()
                locksHeld = false
            }
            audioOwnershipArbiter.release(AudioOwner.OFFLINE_MESH)

            micController.reset()
            micWanted = false
            paused = false
            _audioFailure.value = null
            _micState.value = MicState.OFF
        }
    }

    @Volatile private var micWanted = false
    @Volatile private var paused = false

    override suspend fun pause() = startMutex.withLock {
        if (paused || _state.value != VoiceTransportState.CONNECTED) return@withLock
        paused = true
        captureRetryJob?.cancel()
        captureRetryJob = null
        _micState.value = MicState.MUTED
        audioCapture?.stop()
        audioPlayback?.stop()
        if (locksHeld) {
            locks.release()
            locksHeld = false
        }
        audioOwnershipArbiter.release(AudioOwner.OFFLINE_MESH)
    }

    override suspend fun resume() = startMutex.withLock {
        if (!paused) return@withLock
        if (!audioOwnershipArbiter.tryClaimOfflineMesh()) return@withLock
        paused = false
        if (!locksHeld) {
            locks.acquire()
            locksHeld = true
        }
        val playbackStarted = audioPlayback?.start() ?: true
        if (!playbackStarted) {
            MeshLog.w("OfflineMeshVoiceTransport", "audioPlayback.start() failed on resume(); retrying once")
            val retried = audioPlayback?.start() ?: false
            if (!retried) {
                MeshLog.w("OfflineMeshVoiceTransport", "audioPlayback.start() retry failed on resume()")
            }
        }
        if (micWanted) {
            val res = audioCapture?.start()
            _micState.value = res.toMicState()
        }
    }

    override suspend fun setMicrophoneEnabled(enabled: Boolean) = startMutex.withLock {
        micController.setMicToggled(enabled)
        val want = MicRules.captureWanted(
            MicInputs(
                audioEnabled = audioPlayback != null,
                micToggleOn = enabled,
                pttHeld = micController.pttHeld.value,
                voxEnabled = micController.voxEnabled.value,
                voxArmed = micController.voxArmed.value,
                userMuted = micController.userMuted.value
            )
        )
        applyCaptureLocked(want)
    }

    @Volatile private var duckingActive: Boolean = false

    fun setDucking(ducking: Boolean) {
        duckingActive = ducking
        audioPlayback?.setDucking(ducking)
    }

    override suspend fun setDeafened(deafened: Boolean) {
        val prev = _deafened.value
        _deafened.value = deafened
        audioPlayback?.setDeafened(deafened)
        if (deafened) {
            micController.setRemotePlaybackActive(false, clock())
        }
        if (deafened && !prev) {
            preDeafenUserMuted = micController.userMuted.value
            micController.setUserMuted(true)
        } else if (!deafened && prev) {
            if (!preDeafenUserMuted) {
                micController.setUserMuted(false)
            }
        }
    }

    private fun openRatioForRoute(route: AudioRoute): Float = when (route) {
        AudioRoute.BLUETOOTH -> 2.95f
        AudioRoute.WIRED -> 2.85f
        AudioRoute.EARPIECE -> 3.0f
        AudioRoute.SPEAKER -> 3.3f
    }

    override suspend fun setAudioRoute(route: AudioRoute) {
        _audioRoute.value = route
        routeController?.setRoute(route)
        micController.setOpenRatio(openRatioForRoute(route))
        micController.setSpeakerRoute(route == AudioRoute.SPEAKER)
        onAudioRouteChanged(route)
    }

    fun sendControlFrame(payload: ByteArray): Boolean {
        val fEngine = forwardingEngine ?: return false
        if (payload.size > MeshConfig.MAX_CONTROL_PAYLOAD_BYTES) return false
        fEngine.originateControl(payload, broadcastProvider())
        com.ridervoice.diagnostics.PowerProbe.recordMeshPacket()
        return true
    }

    override fun sendSos(alertId: String, callsign: String, lat: Double?, lng: Double?): Boolean {
        val alert = com.ridervoice.mesh.topology.MeshControlExtension.MeshSosAlert(
            alertId = alertId.ifBlank { java.util.UUID.randomUUID().toString() },
            callsign = callsign.ifBlank { currentIdentity.displayName },
            lat = lat,
            lng = lng,
            timestampMs = clock()
        )
        seenSosAlertIds.add(alert.alertId)
        val payload = com.ridervoice.mesh.topology.MeshControlExtension.encodeSos(alert)
        return sendControlFrame(payload)
    }

    fun isCapturing(): Boolean = audioCapture?.isCapturing?.value == true
    fun isPlaying(): Boolean = audioPlayback?.isPlaying?.value == true
    fun currentGraphSnapshot(): com.ridervoice.mesh.graph.MeshGraphSnapshot? = graphRepository?.currentSnapshot()
    fun currentDirectTimeoutMs(): Long = timeoutPolicy?.directTimeoutMs() ?: MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS

    fun close() {
        voxBridge.close()
        transportScope?.cancel()
        scope.cancel()
    }
}

private fun CaptureStart?.toMicState(paused: Boolean = false): MicState = when (this) {
    CaptureStart.Started -> MicState.ON
    CaptureStart.NoPermission -> MicState.PERMISSION_DENIED
    CaptureStart.NotOwner -> MicState.OWNERSHIP_DENIED
    CaptureStart.HardwareFailed -> MicState.HARDWARE_BUSY
    CaptureStart.GateClosed, null -> if (paused) MicState.MUTED else MicState.OFF
}
