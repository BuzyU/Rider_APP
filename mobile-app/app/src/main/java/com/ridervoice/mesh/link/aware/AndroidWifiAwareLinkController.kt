package com.ridervoice.mesh.link.aware

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.system.OsConstants
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.MeshLog
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.session.OfflineSession
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.hypot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Android API 29+ Wi-Fi Aware (NAN) Bus/Chain link controller.
 *
 * Establishes simultaneous IPv6 link-local UDP Data Paths (NDPs) to adjacent riders in the convoy
 * without requiring Mobile Hotspot or tearing down cellular 4G/5G connectivity.
 */
class AndroidWifiAwareLinkController(
    private val context: Context,
    private val gateOpen: () -> Boolean = { OfflineMeshGate.isBuildGateOpen() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrNull()?.takeIf { it != 0L }
            ?: (System.nanoTime() / 1_000_000L)
    },
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : WifiAwareLinkController {

    companion object {
        private const val TAG = "WifiAwareLink"
        private const val BEACON_UPDATE_MIN_INTERVAL_MS = MeshConfig.AWARE_BEACON_UPDATE_MIN_INTERVAL_MS
        private const val PLANNER_TICK_MS = 1_000L
        private const val CONNECT_REQ_RETRY_MS = 3_500L
        private const val DEFAULT_MAX_NDPS = 2
        private const val SESSION_HEALTH_GRACE_MS = 5_000L
        private const val UNAVAILABLE_GRACE_MS = 5_000L
        private const val HAL_TEARDOWN_SETTLE_MS = 250L
        private const val INSTANT_COMM_FALLBACK_MS = 12_000L
        private const val IDLE_RESUBSCRIBE_MIN_MS = 45_000L
        private const val WIFI_LOCK_MAX_HOLD_MS = 4 * 60 * 60 * 1000L // 4 hours safety cap (WP-29)
        private const val RESPONDER_ARM_YIELD_MS = MeshConfig.AWARE_RESPONDER_ARM_YIELD_MS
        private val TERMINAL_PRESERVED_STATUSES = setOf(
            WifiAwareStatus.UNSUPPORTED,
            WifiAwareStatus.DISABLED_WIFI_OFF,
            WifiAwareStatus.MISSING_PERMISSION,
            WifiAwareStatus.UNAVAILABLE,
            WifiAwareStatus.FAILED
        )
    }

    private data class PeerRecord(
        val subPeerHandle: PeerHandle,
        val memberId: String,
        val memberTag: ByteArray,
        val rosterIdx: Int,
        var componentRootTag: ByteArray,
        var activeNdpCount: Int,
        var maxNdpSessions: Int,
        var latE6: Int,
        var lonE6: Int,
        var hasValidGps: Boolean,
        val discoveredAtMs: Long,
        @Volatile var lastBeaconMs: Long,
        @Volatile var rejectedUntilMs: Long = 0L,
        @Volatile var isLost: Boolean = false,
        var peerIpv6: InetAddress? = null,
        var peerUdpPort: Int = 0
    )

    private class NdpChannel(
        @Volatile var peerId: String,
        val peerTagHex: String,
        val peerHandle: PeerHandle,
        val isInitiator: Boolean,
        val epoch: Int,
        @Volatile var establishedAtMs: Long,
        var socket: DatagramSocket? = null,
        var localPort: Int = 0,
        var network: Network? = null,
        @Volatile var ifaceName: String? = null,
        @Volatile var resolvedScopeId: Int = 0,
        @Volatile var networkCallback: ConnectivityManager.NetworkCallback? = null,
        val unregistered: AtomicBoolean = AtomicBoolean(false),
        @Volatile var receiveJob: Job? = null,
        @Volatile var peerIpv6: InetAddress? = null,
        @Volatile var peerUdpPort: Int = 0,
        @Volatile var lastConnectReqSentMs: Long = establishedAtMs,
        @Volatile private var _lastUdpAliveMs: Long = 0L,
        @Volatile var hasVerifiedUdp: Boolean = false,
        @Volatile var activeEndpoint: MeshEndpoint? = null,
        @Volatile var state: AwareChainLinkPlanner.AwareLinkState = AwareChainLinkPlanner.AwareLinkState.CONNECTING
    ) {
        var lastUdpAliveMs: Long
            get() = _lastUdpAliveMs
            set(value) { _lastUdpAliveMs = value }
    }

    private data class PendingL2Send(
        val usePublishSession: Boolean,
        val peerHandle: PeerHandle,
        val bytes: ByteArray,
        val attempt: Int,
        val peerId: String?,
        val isConnectReq: Boolean,
        val channelEpoch: Int
    )

    private val appContext = context.applicationContext ?: context
    private val awareManager = runCatching {
        appContext.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
    }.getOrNull()
    private val wifiManager = runCatching {
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }.getOrNull()
    private val connectivityManager = runCatching {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val l2NonceSeq = AtomicInteger(0)
    private val seenL2Nonces = LinkedHashSet<Long>()

    private fun encodeSignedL2(session: OfflineSession, msg: AwareSignalingMessage): ByteArray? =
        AwareSignalingMessage.encodeAuthenticated(msg, session, l2NonceSeq.incrementAndGet())

    private val _status = MutableStateFlow(WifiAwareStatus.IDLE)
    override val status: StateFlow<WifiAwareStatus> = _status.asStateFlow()

    private val _isAwareAvailable = MutableStateFlow(false)
    override val isAwareAvailable: StateFlow<Boolean> = _isAwareAvailable.asStateFlow()

    private val _activePeerCount = MutableStateFlow(0)
    override val activePeerCount: StateFlow<Int> = _activePeerCount.asStateFlow()

    private val _discoveredPeerCount = MutableStateFlow(0)
    override val discoveredPeerCount: StateFlow<Int> = _discoveredPeerCount.asStateFlow()

    private val _maxNdpSessions = MutableStateFlow(0)
    override val maxNdpSessions: StateFlow<Int> = _maxNdpSessions.asStateFlow()

    private val _activePeerEndpoints = MutableStateFlow<List<MeshEndpoint>>(emptyList())
    override val activePeerEndpoints: StateFlow<List<MeshEndpoint>> = _activePeerEndpoints.asStateFlow()

    private val _activePeerMemberTags = MutableStateFlow<Set<String>>(emptySet())
    override val activePeerMemberTags: StateFlow<Set<String>> = _activePeerMemberTags.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 256)
    override val incomingFrames: Flow<MeshFrame> = _incomingFrames.asSharedFlow()

    private val _lastErrorDetail = MutableStateFlow<String?>(null)
    override val lastErrorDetail: StateFlow<String?> = _lastErrorDetail.asStateFlow()

    @Volatile
    override var onEndpointReady: (() -> Unit)? = null

    private val stateLock = Any()
    private val channelLock = Any()
    private var receiverRegistered = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var handlerThread: HandlerThread? = null
    private var callbackHandler: Handler? = null

    @Volatile private var activeSession: OfflineSession? = null
    @Volatile private var activeServiceName: String? = null
    @Volatile private var latestContext: AwareRuntimeContext? = null

    @Volatile private var awareSession: WifiAwareSession? = null
    @Volatile private var publishSession: PublishDiscoverySession? = null
    @Volatile private var subscribeSession: SubscribeDiscoverySession? = null
    @Volatile private var attachInFlight = false
    @Volatile private var attachedAtMs = 0L
    @Volatile private var lastAttachFailedMs = 0L
    @Volatile private var instantCommFailed = false
    @Volatile private var preferStandardNan = false
    @Volatile private var discoveryStartedAtMs = 0L
    @Volatile private var unavailableSinceMs = 0L
    private var plannerJob: Job? = null

    private val peersByMemberId = ConcurrentHashMap<String, PeerRecord>()
    private val memberIdByTagHex = ConcurrentHashMap<String, String>()
    private val channelsByPeerId = ConcurrentHashMap<String, NdpChannel>()
    private val channelByEndpoint = ConcurrentHashMap<MeshEndpoint, NdpChannel>()
    private val pendingAcceptPeers = ConcurrentHashMap.newKeySet<String>()
    private val pendingL2Sends = ConcurrentHashMap<Int, PendingL2Send>()
    @Volatile private var idleSubscribeSinceMs = 0L

    private val messageIdSeq = AtomicInteger(1)
    private val ndpEpochSeq = AtomicInteger(1)
    private var lastBeaconSentMs = 0L
    private var lastBeaconBytes: ByteArray? = null

    private val txCount = AtomicLong(0L)
    private val rxCount = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val rxBytes = AtomicLong(0L)
    @Volatile private var lastRateCalcMs = 0L
    @Volatile private var lastTxSnapshot = 0L
    @Volatile private var lastRxSnapshot = 0L
    @Volatile private var currentTxRate = 0
    @Volatile private var currentRxRate = 0
    @Volatile private var lastTxBytesSnapshot = 0L
    @Volatile private var lastRxBytesSnapshot = 0L
    @Volatile private var currentTxByteRate = 0
    @Volatile private var currentRxByteRate = 0

    private val awareReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    if (state == WifiManager.WIFI_STATE_DISABLED && !isWifiRadioEnabled()) {
                        unavailableSinceMs = 0L
                        _lastErrorDetail.value = "WIFI_OFF"
                        handleRadioUnavailable(WifiAwareStatus.DISABLED_WIFI_OFF)
                    } else if (state == WifiManager.WIFI_STATE_ENABLED || isWifiRadioEnabled()) {
                        retriggerIfActive()
                    }
                }
                WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED -> {
                    val available = runCatching { awareManager?.isAvailable == true }.getOrDefault(false)
                    _isAwareAvailable.value = available
                    if (!available) {
                        if (!isWifiRadioEnabled()) {
                            unavailableSinceMs = 0L
                            _lastErrorDetail.value = "WIFI_OFF"
                            handleRadioUnavailable(WifiAwareStatus.DISABLED_WIFI_OFF)
                        } else {
                            // Transient unavailable transitions right after AP disconnect are tolerated up to UNAVAILABLE_GRACE_MS.
                            if (unavailableSinceMs == 0L) unavailableSinceMs = clock()
                            retriggerIfActive()
                        }
                    } else {
                        unavailableSinceMs = 0L
                        _lastErrorDetail.value = null
                        retriggerIfActive()
                    }
                }
            }
        }
    }

    override fun ensureActive(session: OfflineSession, runtimeContext: AwareRuntimeContext) {
        if (!gateOpen()) return
        if (!hasHardwareFeature() || sdkInt < Build.VERSION_CODES.Q || awareManager == null || connectivityManager == null) {
            _isAwareAvailable.value = false
            _lastErrorDetail.value = "HARDWARE_UNSUPPORTED"
            _status.value = WifiAwareStatus.UNSUPPORTED
            return
        }
        val serviceName = WifiAwareCredentials.deriveServiceName(session) ?: return

        synchronized(stateLock) {
            registerReceiverLocked()
            val sessionChanged = activeSession?.sessionId != session.sessionId || activeServiceName != serviceName
            activeSession = session
            activeServiceName = serviceName
            latestContext = runtimeContext

            if (!isWifiRadioEnabled()) {
                unavailableSinceMs = 0L
                _lastErrorDetail.value = "WIFI_OFF"
                releaseWifiLockLocked()
                _status.value = WifiAwareStatus.DISABLED_WIFI_OFF
                return
            }
            // Hold low-latency Wi-Fi lock whenever Wi-Fi radio is on and offline session is armed,
            // so OEM adaptive Wi-Fi power-saving does not turn Wi-Fi off when unassociated outdoors.
            acquireWifiLockLocked()
            if (!hasRequiredPermissions()) {
                unavailableSinceMs = 0L
                _lastErrorDetail.value = "MISSING_PERMISSION"
                _status.value = WifiAwareStatus.MISSING_PERMISSION
                return
            }
            if (!isLocationEnabledForAware()) {
                unavailableSinceMs = 0L
                _lastErrorDetail.value = "LOCATION_OFF"
                _status.value = WifiAwareStatus.UNAVAILABLE
                return
            }

            val avail = runCatching { awareManager?.isAvailable == true }.getOrDefault(false)
            _isAwareAvailable.value = avail
            if (!avail) {
                val now = clock()
                if (unavailableSinceMs == 0L) unavailableSinceMs = now
                if ((now - unavailableSinceMs) >= UNAVAILABLE_GRACE_MS) {
                    _lastErrorDetail.value = "AWARE_UNAVAILABLE"
                    _status.value = WifiAwareStatus.UNAVAILABLE
                } else {
                    _lastErrorDetail.value = "AWARE_WARMING_UP"
                    if (_status.value !in setOf(WifiAwareStatus.DISCOVERING, WifiAwareStatus.ACTIVE_CHAIN)) {
                        _status.value = WifiAwareStatus.ATTACHING
                    }
                    if (plannerJob?.isActive != true) {
                        startPlannerLoopLocked()
                    }
                }
                return
            }
            unavailableSinceMs = 0L

            updateHardwareCharacteristics()

            val brokenDiscovery = awareSession != null && !attachInFlight &&
                (publishSession == null || subscribeSession == null) &&
                (instantCommFailed || (clock() - attachedAtMs) > SESSION_HEALTH_GRACE_MS)

            if (sessionChanged) {
                instantCommFailed = false
                preferStandardNan = false
                discoveryStartedAtMs = 0L
                lastAttachFailedMs = 0L
                configRetryAttempts.set(0)
                teardownAwareSessionsLocked()
                attachIfNeededLocked()
            } else if (brokenDiscovery) {
                teardownAwareSessionsLocked()
                attachIfNeededLocked()
            } else if (awareSession == null && !attachInFlight && (clock() - lastAttachFailedMs) >= 3_000L) {
                attachIfNeededLocked()
            }

            if (plannerJob?.isActive != true) {
                startPlannerLoopLocked()
            }
        }
    }

    override fun pauseForFallback() {
        synchronized(stateLock) {
            plannerJob?.cancel()
            plannerJob = null
            lastBeaconBytes = null
            unavailableSinceMs = 0L
            releaseWifiLockLocked()
            teardownAwareSessionsLocked()
            // Keep BroadcastReceiver + activeSession registered for automatic radio recovery
            if (_status.value !in TERMINAL_PRESERVED_STATUSES) {
                _status.value = WifiAwareStatus.IDLE
            }
        }
        _activePeerCount.value = 0
        _discoveredPeerCount.value = 0
        _activePeerEndpoints.value = emptyList()
        _activePeerMemberTags.value = emptySet()
    }

    override fun stop() {
        synchronized(stateLock) {
            plannerJob?.cancel()
            plannerJob = null
            activeSession = null
            activeServiceName = null
            latestContext = null
            lastBeaconBytes = null
            unavailableSinceMs = 0L
            releaseWifiLockLocked()
            teardownAwareSessionsLocked()
            unregisterReceiverLocked()
            handlerThread?.quitSafely()
            handlerThread = null
            callbackHandler = null
        }
        _lastErrorDetail.value = null
        _status.value = WifiAwareStatus.IDLE
        _activePeerCount.value = 0
        _discoveredPeerCount.value = 0
        _activePeerEndpoints.value = emptyList()
        _activePeerMemberTags.value = emptySet()
    }

    override fun handlesEndpoint(endpoint: MeshEndpoint): Boolean {
        synchronized(channelLock) {
            if (channelByEndpoint.containsKey(endpoint)) return true
            val strippedTarget = stripIpv6Zone(endpoint.host) ?: return false
            return channelsByPeerId.values.any { ch ->
                ch.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE &&
                    stripIpv6Zone(ch.peerIpv6?.hostAddress) == strippedTarget
            }
        }
    }

    override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
        if (!gateOpen()) return false
        val channel = findChannelForEndpoint(endpoint) ?: return false
        val sock = channel.socket ?: return false
        val rawPeerAddr = channel.peerIpv6 ?: return false
        val peerAddr = if (rawPeerAddr is Inet6Address && rawPeerAddr.isLinkLocalAddress && rawPeerAddr.scopeId == 0) {
            scopeIpv6Address(rawPeerAddr, channel.ifaceName, channel.resolvedScopeId)
        } else {
            rawPeerAddr
        }
        val targetPort = if (channel.peerUdpPort > 0) channel.peerUdpPort else endpoint.port
        if (targetPort <= 0) return false
        return try {
            val pkt = DatagramPacket(payload, payload.size, peerAddr, targetPort)
            sock.send(pkt)
            txCount.incrementAndGet()
            txBytes.addAndGet(payload.size.toLong())
            true
        } catch (e: Exception) {
            MeshLog.w(TAG, "Aware UDP send failed to ${channel.peerId.take(8)}: ${e.javaClass.simpleName}")
            false
        }
    }

    override fun noteAuthenticatedUdpFrom(endpoint: MeshEndpoint, nowMs: Long) {
        var newlyVerified = false
        findChannelForEndpoint(endpoint)?.let { ch ->
            ch.lastUdpAliveMs = nowMs
            if (!ch.hasVerifiedUdp) {
                ch.hasVerifiedUdp = true
                newlyVerified = true
            }
        }
        if (newlyVerified) {
            publishEndpointMetrics()
        }
    }

    private fun findChannelForEndpoint(endpoint: MeshEndpoint): NdpChannel? {
        synchronized(channelLock) {
            channelByEndpoint[endpoint]?.let { return it }
            val exactHostMatch = channelsByPeerId.values.firstOrNull { ch ->
                ch.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE &&
                    ch.peerIpv6?.hostAddress == endpoint.host
            }
            if (exactHostMatch != null) return exactHostMatch
            val stripped = stripIpv6Zone(endpoint.host) ?: return null
            return channelsByPeerId.values.firstOrNull { ch ->
                ch.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE &&
                    stripIpv6Zone(ch.peerIpv6?.hostAddress) == stripped
            }
        }
    }

    private fun stripIpv6Zone(host: String?): String? {
        if (host.isNullOrBlank() || !host.contains(':')) return null
        val pct = host.indexOf('%')
        return if (pct >= 0) host.substring(0, pct) else host
    }

    override fun datagramRates(): Pair<Int, Int> = calculateRates(clock())
    override fun byteRates(): Pair<Int, Int> = calculateByteRates(clock())

    private fun calculateRates(nowMs: Long): Pair<Int, Int> = synchronized(this) {
        val dt = nowMs - lastRateCalcMs
        if (dt >= 1000L) {
            val curTx = txCount.get()
            val curRx = rxCount.get()
            val curTxB = txBytes.get()
            val curRxB = rxBytes.get()
            currentTxRate = if (lastRateCalcMs == 0L) 0 else (((curTx - lastTxSnapshot) * 1000L) / dt).toInt()
            currentRxRate = if (lastRateCalcMs == 0L) 0 else (((curRx - lastRxSnapshot) * 1000L) / dt).toInt()
            currentTxByteRate = if (lastRateCalcMs == 0L) 0 else (((curTxB - lastTxBytesSnapshot) * 1000L) / dt).toInt()
            currentRxByteRate = if (lastRateCalcMs == 0L) 0 else (((curRxB - lastRxBytesSnapshot) * 1000L) / dt).toInt()
            lastRateCalcMs = nowMs
            lastTxSnapshot = curTx
            lastRxSnapshot = curRx
            lastTxBytesSnapshot = curTxB
            lastRxBytesSnapshot = curRxB
        }
        Pair(currentTxRate, currentRxRate)
    }

    private fun calculateByteRates(nowMs: Long): Pair<Int, Int> = synchronized(this) {
        if (nowMs - lastRateCalcMs >= 1000L) calculateRates(nowMs)
        Pair(currentTxByteRate, currentRxByteRate)
    }

    private fun handleRadioUnavailable(targetStatus: WifiAwareStatus) {
        synchronized(stateLock) {
            if (targetStatus == WifiAwareStatus.DISABLED_WIFI_OFF || !isWifiRadioEnabled()) {
                releaseWifiLockLocked()
            }
            teardownAwareSessionsLocked()
            if (activeSession != null) {
                _status.value = targetStatus
            }
        }
        _activePeerCount.value = 0
        _discoveredPeerCount.value = 0
        _activePeerEndpoints.value = emptyList()
    }

    private var wifiLockTimeoutJob: Job? = null

    private fun acquireWifiLockLocked() {
        val wm = wifiManager ?: return
        if (wifiLock?.isHeld == true) return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        runCatching {
            wifiLock = wm.createWifiLock(mode, "rider-aware-wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            wifiLockTimeoutJob?.cancel()
            wifiLockTimeoutJob = scope.launch {
                delay(WIFI_LOCK_MAX_HOLD_MS)
                synchronized(stateLock) {
                    MeshLog.w(TAG, "Wi-Fi Aware WifiLock reached 4h safety cap; auto-releasing")
                    releaseWifiLockLocked()
                }
            }
        }
    }

    private fun releaseWifiLockLocked() {
        wifiLockTimeoutJob?.cancel()
        wifiLockTimeoutJob = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun retriggerIfActive() {
        synchronized(stateLock) {
            val sess = activeSession ?: return
            val ctx = latestContext ?: return
            scope.launch { ensureActive(sess, ctx) }
        }
    }

    private fun updateHardwareCharacteristics() {
        val mgr = awareManager ?: return
        val maxNdps = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                mgr.characteristics?.numberOfSupportedDataPaths ?: DEFAULT_MAX_NDPS
            } else {
                DEFAULT_MAX_NDPS
            }
        }.getOrDefault(DEFAULT_MAX_NDPS).coerceAtLeast(1)
        _maxNdpSessions.value = maxNdps
    }

    private fun getOrCreateHandlerLocked(): Handler {
        callbackHandler?.let { return it }
        val thread = HandlerThread("RiderVoice-WifiAware").apply { start() }
        handlerThread = thread
        return Handler(thread.looper).also { callbackHandler = it }
    }

    @SuppressLint("NewApi")
    private fun buildPublishConfig(serviceName: String, beaconBytes: ByteArray): PublishConfig {
        val builder = PublishConfig.Builder()
            .setServiceName(serviceName)
            .setServiceSpecificInfo(beaconBytes)
            .setPublishType(PublishConfig.PUBLISH_TYPE_UNSOLICITED)
        if (!instantCommFailed && !preferStandardNan && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            val instantSupported = runCatching {
                awareManager?.characteristics?.isInstantCommunicationModeSupported == true
            }.getOrDefault(false)
            if (instantSupported) {
                runCatching {
                    builder.setInstantCommunicationModeEnabled(true, ScanResult.WIFI_BAND_24_GHZ)
                }
            }
        }
        return builder.build()
    }

    @SuppressLint("NewApi")
    private fun buildSubscribeConfig(serviceName: String): SubscribeConfig {
        val builder = SubscribeConfig.Builder()
            .setServiceName(serviceName)
            .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_PASSIVE)
        if (!instantCommFailed && !preferStandardNan && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            val instantSupported = runCatching {
                awareManager?.characteristics?.isInstantCommunicationModeSupported == true
            }.getOrDefault(false)
            if (instantSupported) {
                runCatching {
                    builder.setInstantCommunicationModeEnabled(true, ScanResult.WIFI_BAND_24_GHZ)
                }
            }
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    private fun attachIfNeededLocked() {
        val mgr = awareManager ?: return
        val session = activeSession ?: return
        val serviceName = activeServiceName ?: return
        if (awareSession != null || attachInFlight) return
        attachInFlight = true
        _status.value = WifiAwareStatus.ATTACHING
        val handler = getOrCreateHandlerLocked()

        try {
            mgr.attach(object : AttachCallback() {
                override fun onAttached(sessionObj: WifiAwareSession) {
                    synchronized(stateLock) {
                        attachInFlight = false
                        if (activeSession?.sessionId != session.sessionId) {
                            runCatching { sessionObj.close() }
                            return
                        }
                        awareSession = sessionObj
                        attachedAtMs = clock()
                        _lastErrorDetail.value = null
                        _status.value = WifiAwareStatus.DISCOVERING
                        startPublishAndSubscribeLocked(sessionObj, serviceName, handler)
                    }
                }

                override fun onAttachFailed() {
                    synchronized(stateLock) {
                        attachInFlight = false
                        awareSession = null
                        lastAttachFailedMs = clock()
                        _lastErrorDetail.value = "ATTACH_FAILED"
                        _status.value = WifiAwareStatus.FAILED
                    }
                }
            }, handler)
        } catch (e: Exception) {
            attachInFlight = false
            lastAttachFailedMs = clock()
            _lastErrorDetail.value = "${e.javaClass.simpleName}: ${e.message?.take(60)}"
            MeshLog.w(TAG, "Wi-Fi Aware attach failed: ${e.javaClass.simpleName}: ${e.message}")
            _status.value = WifiAwareStatus.FAILED
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun startPublishAndSubscribeLocked(
        sessionObj: WifiAwareSession,
        serviceName: String,
        handler: Handler
    ) {
        val initialBeacon = buildLocalBeaconBytes()
        lastBeaconBytes = initialBeacon
        lastBeaconSentMs = clock()

        val pubConfig = buildPublishConfig(serviceName, initialBeacon)
        runCatching {
            sessionObj.publish(pubConfig, object : DiscoverySessionCallback() {
                override fun onPublishStarted(session: PublishDiscoverySession) {
                    synchronized(stateLock) {
                        if (awareSession !== sessionObj) {
                            runCatching { session.close() }
                            return
                        }
                        publishSession = session
                    }
                    MeshLog.d(TAG, "Wi-Fi Aware publish started ($serviceName)")
                    if (subscribeSession != null) configRetryAttempts.set(0)
                }

                override fun onSessionConfigFailed() {
                    synchronized(stateLock) {
                        if (awareSession !== sessionObj) return
                        publishSession = null
                        instantCommFailed = true
                        _lastErrorDetail.value = "PUB_CONFIG_FAILED"
                        _status.value = WifiAwareStatus.FAILED
                    }
                    MeshLog.w(TAG, "Wi-Fi Aware publish config failed ($serviceName)")
                    scheduleSessionConfigRetry()
                }

                override fun onSessionTerminated() {
                    synchronized(stateLock) {
                        if (awareSession !== sessionObj) return
                        publishSession = null
                    }
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    handleL2Message(peerHandle, message, viaPublish = true)
                }

                override fun onMessageSendSucceeded(messageId: Int) {
                    pendingL2Sends.remove(messageId)
                }

                override fun onMessageSendFailed(messageId: Int) {
                    handleL2SendFailure(messageId)
                }
            }, handler)
        }

        idleSubscribeSinceMs = clock()
        discoveryStartedAtMs = idleSubscribeSinceMs
        startSubscribeLocked(sessionObj, serviceName, handler)
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun startSubscribeLocked(
        sessionObj: WifiAwareSession,
        serviceName: String,
        handler: Handler
    ) {
        val subConfig = buildSubscribeConfig(serviceName)
        runCatching {
            sessionObj.subscribe(subConfig, object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                    synchronized(stateLock) {
                        if (awareSession !== sessionObj) {
                            runCatching { session.close() }
                            return
                        }
                        subscribeSession = session
                    }
                    MeshLog.d(TAG, "Wi-Fi Aware subscribe started ($serviceName)")
                    if (publishSession != null) configRetryAttempts.set(0)
                }

                override fun onSessionConfigFailed() {
                    synchronized(stateLock) {
                        if (awareSession !== sessionObj) return
                        subscribeSession = null
                        instantCommFailed = true
                        _lastErrorDetail.value = "SUB_CONFIG_FAILED"
                        _status.value = WifiAwareStatus.FAILED
                    }
                    MeshLog.w(TAG, "Wi-Fi Aware subscribe config failed ($serviceName)")
                    scheduleSessionConfigRetry()
                }

                override fun onSessionTerminated() {
                    synchronized(stateLock) {
                        if (awareSession !== sessionObj) return
                        subscribeSession = null
                    }
                }

                override fun onServiceDiscovered(
                    peerHandle: PeerHandle,
                    serviceSpecificInfo: ByteArray?,
                    matchFilter: MutableList<ByteArray>?
                ) {
                    if (serviceSpecificInfo != null) {
                        handleDiscoveredBeacon(peerHandle, serviceSpecificInfo)
                    }
                }

                override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                    val now = clock()
                    peersByMemberId.values.firstOrNull { it.subPeerHandle == peerHandle }?.let { rec ->
                        rec.isLost = true
                        rec.lastBeaconMs = minOf(rec.lastBeaconMs, now)
                    }
                    pruneAndUpdateDiscoveredCount(now)
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    handleL2Message(peerHandle, message, viaPublish = false)
                }

                override fun onMessageSendSucceeded(messageId: Int) {
                    pendingL2Sends.remove(messageId)
                }

                override fun onMessageSendFailed(messageId: Int) {
                    handleL2SendFailure(messageId)
                }
            }, handler)
        }
    }

    private fun pruneAndUpdateDiscoveredCount(nowMs: Long) {
        val stalePresenceMs = MeshConfig.AWARE_BEACON_TTL_MS * 2L
        val hardExpireMs = MeshConfig.AWARE_BEACON_TTL_MS * 4L
        val activeChannelPeers = synchronized(channelLock) { channelsByPeerId.keys.toSet() }
        for (rec in peersByMemberId.values) {
            if (!rec.isLost && rec.memberId !in activeChannelPeers && (nowMs - rec.lastBeaconMs) > stalePresenceMs) {
                rec.isLost = true
            }
        }
        peersByMemberId.entries.removeIf { it.value.isLost && (nowMs - it.value.lastBeaconMs) > hardExpireMs }
        _discoveredPeerCount.value = peersByMemberId.values.count { !it.isLost }
    }

    private fun handleDiscoveredBeacon(peerHandle: PeerHandle, rawBeacon: ByteArray) {
        val beacon = AwareDiscoveryBeacon.decode(rawBeacon) ?: return
        val session = activeSession ?: return
        val ctx = latestContext ?: return
        val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
        if (beacon.memberTag.contentEquals(myTag)) return
        val memberId = resolveMemberId(session.sessionId, ctx.meshParticipants, beacon.memberTag)
        if (memberId == ctx.localMemberId) return

        val now = clock()
        idleSubscribeSinceMs = 0L
        val hex = beacon.memberTag.toHex()
        if (!memberId.startsWith("tag:")) {
            peersByMemberId.remove("tag:$hex")
        }
        memberIdByTagHex[hex] = memberId
        val existing = peersByMemberId[memberId]
        if (existing == null) {
            peersByMemberId[memberId] = PeerRecord(
                subPeerHandle = peerHandle,
                memberId = memberId,
                memberTag = beacon.memberTag,
                rosterIdx = beacon.rosterIdx,
                componentRootTag = beacon.componentRootTag,
                activeNdpCount = beacon.activeNdpCount,
                maxNdpSessions = beacon.maxNdpSessions.coerceAtLeast(1),
                latE6 = beacon.latE6,
                lonE6 = beacon.lonE6,
                hasValidGps = beacon.hasValidGps,
                discoveredAtMs = now,
                lastBeaconMs = now,
                isLost = false
            )
        } else {
            peersByMemberId[memberId] = existing.copy(
                subPeerHandle = peerHandle,
                rosterIdx = beacon.rosterIdx,
                componentRootTag = beacon.componentRootTag,
                activeNdpCount = beacon.activeNdpCount,
                maxNdpSessions = beacon.maxNdpSessions.coerceAtLeast(1),
                latE6 = beacon.latE6,
                lonE6 = beacon.lonE6,
                hasValidGps = beacon.hasValidGps,
                lastBeaconMs = now,
                isLost = false
            )
        }
        pruneAndUpdateDiscoveredCount(now)
    }

    private fun handleL2Message(peerHandle: PeerHandle, message: ByteArray, viaPublish: Boolean) {
        val session = activeSession ?: return
        val decoded = AwareSignalingMessage.decodeAuthenticated(session, message, seenL2Nonces) ?: return
        val ctx = latestContext ?: return
        val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
        if (decoded.senderMemberTag.contentEquals(myTag)) return
        val hex = decoded.senderMemberTag.toHex()
        val senderId = resolveMemberId(session.sessionId, ctx.meshParticipants, decoded.senderMemberTag)
        if (senderId == ctx.localMemberId) return
        memberIdByTagHex[hex] = senderId

        when (decoded) {
            is AwareSignalingMessage.ConnectReq -> {
                if (!viaPublish) return
                val decision = AwareChainLinkPlanner.evaluateIncoming(
                    fromPeerId = senderId,
                    input = buildPlannerInput(session.sessionId, ctx, clock())
                )
                when (decision) {
                    is AwareChainLinkPlanner.IncomingDecision.Accept -> {
                        acceptIncomingNdp(session, ctx, senderId, decoded.senderMemberTag, peerHandle, decoded.udpPort, decoded.epoch)
                    }
                    is AwareChainLinkPlanner.IncomingDecision.AcceptAfterEvict -> {
                        if (!pendingAcceptPeers.add(senderId)) return
                        evictChannel(decision.evictPeerId, AwareSignalingMessage.REASON_REPLACED)
                        scope.launch {
                            try {
                                delay(HAL_TEARDOWN_SETTLE_MS)
                                val curSess = activeSession
                                val curCtx = latestContext
                                if (curSess != null && curSess.sessionId == session.sessionId && curCtx != null) {
                                    acceptIncomingNdp(curSess, curCtx, senderId, decoded.senderMemberTag, peerHandle, decoded.udpPort, decoded.epoch)
                                }
                            } finally {
                                pendingAcceptPeers.remove(senderId)
                            }
                        }
                    }
                    is AwareChainLinkPlanner.IncomingDecision.RejectFull -> {
                        sendL2ToPeer(publishSession, true, peerHandle, buildRejectBytes(session.sessionId, ctx.localMemberId, AwareSignalingMessage.REASON_FULL))
                    }
                    is AwareChainLinkPlanner.IncomingDecision.RejectNotNeeded -> {
                        sendL2ToPeer(publishSession, true, peerHandle, buildRejectBytes(session.sessionId, ctx.localMemberId, AwareSignalingMessage.REASON_NOT_NEEDED))
                    }
                }
            }
            is AwareSignalingMessage.ConnectAck -> {
                if (viaPublish) return
                val ch = synchronized(channelLock) {
                    channelsByPeerId[senderId] ?: channelsByPeerId.values.firstOrNull { it.peerTagHex == hex }
                } ?: return
                if (ch.epoch != decoded.epoch || !ch.isInitiator) return
                ch.peerUdpPort = decoded.udpPort
                startInitiatorNdp(session, ctx, ch.peerId, decoded.senderMemberTag, peerHandle, ch)
            }
            is AwareSignalingMessage.ConnectReject -> {
                peersByMemberId[senderId]?.let { it.rejectedUntilMs = clock() + MeshConfig.AWARE_REJECT_COOLDOWN_MS }
                evictChannel(senderId, sendTeardown = false, reasonCode = decoded.reasonCode)
            }
            is AwareSignalingMessage.LinkNudge -> {
                if (viaPublish && WifiAwareCredentials.isInitiatorByTags(myTag, decoded.senderMemberTag)) {
                    initiateNdpIfEligible(session, ctx, senderId)
                }
            }
            is AwareSignalingMessage.LinkTeardown -> {
                evictChannel(senderId, sendTeardown = false, reasonCode = decoded.reasonCode)
            }
        }
    }

    private fun startPlannerLoopLocked() {
        plannerJob?.cancel()
        plannerJob = scope.launch {
            while (isActive) {
                delay(PLANNER_TICK_MS)
                val session = activeSession ?: break
                val svcName = activeServiceName ?: continue
                val ctx = latestContext ?: continue
                if (!isWifiRadioEnabled() || !hasRequiredPermissions()) continue

                val now = clock()
                if (awareSession == null && !attachInFlight) {
                    val availNow = runCatching { awareManager?.isAvailable == true }.getOrDefault(false)
                    _isAwareAvailable.value = availNow
                    if (availNow && (now - lastAttachFailedMs) >= 3_000L) {
                        synchronized(stateLock) {
                            unavailableSinceMs = 0L
                            _lastErrorDetail.value = null
                            updateHardwareCharacteristics()
                            attachIfNeededLocked()
                        }
                    } else if (!availNow && unavailableSinceMs > 0L && (now - unavailableSinceMs) >= UNAVAILABLE_GRACE_MS) {
                        _lastErrorDetail.value = "AWARE_UNAVAILABLE"
                        _status.value = WifiAwareStatus.UNAVAILABLE
                    }
                    continue
                }
                if (awareSession != null && !attachInFlight &&
                    (publishSession == null || subscribeSession == null) &&
                    (now - attachedAtMs) > SESSION_HEALTH_GRACE_MS
                ) {
                    synchronized(stateLock) {
                        teardownAwareSessionsLocked()
                        attachIfNeededLocked()
                    }
                    continue
                }

                val hasAnyLivePeer = peersByMemberId.values.any { !it.isLost }
                val hasChannels = synchronized(channelLock) { channelsByPeerId.isNotEmpty() }
                if (!hasAnyLivePeer && !hasChannels && subscribeSession != null) {
                    if (!preferStandardNan && !instantCommFailed && discoveryStartedAtMs > 0L &&
                        (now - discoveryStartedAtMs) >= INSTANT_COMM_FALLBACK_MS
                    ) {
                        // Fall back once from 2.4GHz InstantComm (30s expiry / cross-OEM NAN mismatch) to standard NAN.
                        preferStandardNan = true
                        idleSubscribeSinceMs = now
                        val sessObj = awareSession
                        if (sessObj != null) {
                            synchronized(stateLock) {
                                val updatedBeacon = buildLocalBeaconBytes()
                                runCatching {
                                    publishSession?.updatePublish(buildPublishConfig(svcName, updatedBeacon))
                                }
                                lastBeaconBytes = updatedBeacon
                                lastBeaconSentMs = now
                                runCatching { subscribeSession?.close() }
                                subscribeSession = null
                                startSubscribeLocked(sessObj, svcName, getOrCreateHandlerLocked())
                            }
                        }
                    } else if (idleSubscribeSinceMs == 0L) {
                        idleSubscribeSinceMs = now
                    } else if ((now - idleSubscribeSinceMs) >= maxOf(MeshConfig.AWARE_RESUBSCRIBE_IDLE_MS, IDLE_RESUBSCRIBE_MIN_MS)) {
                        idleSubscribeSinceMs = now
                        val sessObj = awareSession
                        if (sessObj != null) {
                            synchronized(stateLock) {
                                runCatching { subscribeSession?.close() }
                                subscribeSession = null
                                startSubscribeLocked(sessObj, svcName, getOrCreateHandlerLocked())
                            }
                        }
                    }
                } else {
                    idleSubscribeSinceMs = 0L
                }

                // Retry unacknowledged ConnectReq on initiator CONNECTING channels every 3.5s
                val connectReqRetries = synchronized(channelLock) {
                    channelsByPeerId.values.filter {
                        it.isInitiator &&
                            it.state == AwareChainLinkPlanner.AwareLinkState.CONNECTING &&
                            it.networkCallback == null &&
                            !it.unregistered.get() &&
                            (now - it.lastConnectReqSentMs) >= CONNECT_REQ_RETRY_MS &&
                            (now - it.establishedAtMs) < MeshConfig.AWARE_CONNECT_TIMEOUT_MS
                    }.toList()
                }
                for (ch in connectReqRetries) {
                    val myIdx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
                    val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
                    val reqBytes = encodeSignedL2(session, AwareSignalingMessage.ConnectReq(myTag, myIdx, ch.localPort, ch.epoch)) ?: continue
                    ch.lastConnectReqSentMs = now
                    sendL2ToPeer(
                        session = subscribeSession,
                        usePublishSession = false,
                        peerHandle = ch.peerHandle,
                        bytes = reqBytes,
                        peerId = ch.peerId,
                        isConnectReq = true,
                        channelEpoch = ch.epoch
                    )
                }

                val hasConnecting = synchronized(channelLock) {
                    channelsByPeerId.values.any { it.state == AwareChainLinkPlanner.AwareLinkState.CONNECTING }
                }
                val pub = publishSession
                if (pub != null && !hasConnecting && (now - lastBeaconSentMs) >= BEACON_UPDATE_MIN_INTERVAL_MS) {
                    val newBeacon = buildLocalBeaconBytes()
                    if (lastBeaconBytes == null || !newBeacon.contentEquals(lastBeaconBytes)) {
                        val updated = runCatching {
                            pub.updatePublish(buildPublishConfig(svcName, newBeacon))
                        }.isSuccess
                        if (updated) {
                            lastBeaconBytes = newBeacon
                            lastBeaconSentMs = now
                        }
                    }
                }

                val decision = AwareChainLinkPlanner.planLinks(buildPlannerInput(session.sessionId, ctx, now))
                for (evictId in decision.peersToEvict) {
                    evictChannel(evictId, AwareSignalingMessage.REASON_REPLACED)
                }
                for (initId in decision.peersToInitiate) {
                    initiateNdpIfEligible(session, ctx, initId)
                }
                for (nudgeId in decision.peersToNudge) {
                    val peer = peersByMemberId[nudgeId] ?: continue
                    val idx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
                    val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
                    encodeSignedL2(session, AwareSignalingMessage.LinkNudge(myTag, idx))?.let { nudgeBytes ->
                        sendL2ToPeer(subscribeSession, false, peer.subPeerHandle, nudgeBytes)
                    }
                }

                pruneAndUpdateDiscoveredCount(now)
                publishEndpointMetrics()
            }
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun initiateNdpIfEligible(
        session: OfflineSession,
        ctx: AwareRuntimeContext,
        peerId: String
    ) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        val sub = subscribeSession ?: return
        val peer = peersByMemberId[peerId] ?: return

        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                runCatching { receiveBufferSize = 256 * 1024 }
                runCatching { sendBufferSize = 128 * 1024 }
                bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(16)), 0))
            }
        } catch (e: Exception) {
            MeshLog.w(TAG, "Failed opening initiator UDP socket: ${e.javaClass.simpleName}")
            return
        }

        val epoch = ndpEpochSeq.incrementAndGet()
        val peerTagHex = peer.memberTag.toHex()
        val channel = NdpChannel(
            peerId = peerId,
            peerTagHex = peerTagHex,
            peerHandle = peer.subPeerHandle,
            isInitiator = true,
            epoch = epoch,
            establishedAtMs = clock(),
            socket = socket,
            localPort = socket.localPort,
            state = AwareChainLinkPlanner.AwareLinkState.CONNECTING
        )
        val maxNdps = _maxNdpSessions.value.let { if (it > 0) it else DEFAULT_MAX_NDPS }.coerceIn(1, 3)
        val inserted = synchronized(channelLock) {
            val reserved = pendingAcceptPeers.count { it != peerId && !channelsByPeerId.containsKey(it) }
            val dupTag = channelsByPeerId.values.any { it.peerTagHex == peerTagHex }
            if (channelsByPeerId.containsKey(peerId) || dupTag || (channelsByPeerId.size + reserved) >= maxNdps) {
                false
            } else {
                channelsByPeerId[peerId] = channel
                true
            }
        }
        if (!inserted) {
            runCatching { socket.close() }
            return
        }

        val myIdx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
        val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
        val reqBytes = encodeSignedL2(session, AwareSignalingMessage.ConnectReq(myTag, myIdx, socket.localPort, epoch))
        if (reqBytes == null || !sendL2ToPeer(sub, false, peer.subPeerHandle, reqBytes, peerId = peerId, isConnectReq = true, channelEpoch = epoch)) {
            evictChannel(peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_ZOMBIE)
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun startInitiatorNdp(
        session: OfflineSession,
        ctx: AwareRuntimeContext,
        peerId: String,
        peerTag: ByteArray,
        peerHandle: PeerHandle,
        channel: NdpChannel
    ) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        if (channel.networkCallback != null) return
        val sub = subscribeSession ?: return
        val cm = connectivityManager ?: return
        val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
        val psk = WifiAwareCredentials.derivePairPassphraseByTags(session, myTag, peerTag) ?: return

        val spec = WifiAwareNetworkSpecifier.Builder(sub, peerHandle)
            .setPskPassphrase(psk)
            .build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(spec)
            .build()
        val cb = buildNetworkCallback(peerId, channel)
        channel.networkCallback = cb
        val handler = synchronized(stateLock) { getOrCreateHandlerLocked() }
        try {
            cm.requestNetwork(req, cb, handler, MeshConfig.AWARE_CONNECT_TIMEOUT_MS.toInt())
        } catch (e: Exception) {
            _lastErrorDetail.value = "${e.javaClass.simpleName}: ${e.message?.take(60)}"
            MeshLog.w(TAG, "requestNetwork (initiator) failed: ${e.javaClass.simpleName}: ${e.message}")
            evictChannel(peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_ZOMBIE)
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun acceptIncomingNdp(
        session: OfflineSession,
        ctx: AwareRuntimeContext,
        peerId: String,
        peerTag: ByteArray,
        peerHandle: PeerHandle,
        remoteUdpPort: Int,
        epoch: Int
    ) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        val pub = publishSession ?: return
        val cm = connectivityManager ?: return
        val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
        val psk = WifiAwareCredentials.derivePairPassphraseByTags(session, myTag, peerTag) ?: return

        val existing = synchronized(channelLock) { channelsByPeerId[peerId] }
        if (existing != null) {
            if (existing.epoch == epoch && existing.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE) return
            if (existing.epoch == epoch &&
                !existing.isInitiator &&
                existing.state == AwareChainLinkPlanner.AwareLinkState.CONNECTING &&
                (clock() - existing.establishedAtMs) < MeshConfig.AWARE_CONNECT_TIMEOUT_MS
            ) {
                // Initiator retry arrived while responder's requestNetwork is still arming;
                // re-send CONNECT_ACK for the existing NDP instead of tearing it down mid-flight.
                val myIdx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
                val ackBytes = encodeSignedL2(session, AwareSignalingMessage.ConnectAck(myTag, myIdx, existing.localPort, epoch)) ?: return
                sendL2ToPeer(pub, true, peerHandle, ackBytes, peerId = peerId)
                return
            }
            if (existing.epoch == epoch &&
                existing.isInitiator &&
                WifiAwareCredentials.isInitiatorByTags(myTag, peerTag)
            ) {
                // Deterministic epoch-1 glare tie-breaker: retain canonical initiator's outgoing NDP.
                return
            }
            evictChannel(peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_REPLACED)
        }

        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                runCatching { receiveBufferSize = 256 * 1024 }
                runCatching { sendBufferSize = 128 * 1024 }
                bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(16)), 0))
            }
        } catch (e: Exception) {
            MeshLog.w(TAG, "Failed opening responder UDP socket: ${e.javaClass.simpleName}")
            return
        }

        val peerTagHex = peerTag.toHex()
        val channel = NdpChannel(
            peerId = peerId,
            peerTagHex = peerTagHex,
            peerHandle = peerHandle,
            isInitiator = false,
            epoch = epoch,
            establishedAtMs = clock(),
            socket = socket,
            localPort = socket.localPort,
            peerUdpPort = remoteUdpPort,
            state = AwareChainLinkPlanner.AwareLinkState.CONNECTING
        )
        val maxNdps = _maxNdpSessions.value.let { if (it > 0) it else DEFAULT_MAX_NDPS }.coerceIn(1, 3)
        val accepted = synchronized(channelLock) {
            val reservedOther = pendingAcceptPeers.count { it != peerId && !channelsByPeerId.containsKey(it) }
            if (!channelsByPeerId.containsKey(peerId) && (channelsByPeerId.size + reservedOther) >= maxNdps) {
                false
            } else {
                channelsByPeerId[peerId] = channel
                true
            }
        }
        if (!accepted) {
            runCatching { socket.close() }
            sendL2ToPeer(pub, true, peerHandle, buildRejectBytes(session.sessionId, ctx.localMemberId, AwareSignalingMessage.REASON_FULL))
            return
        }

        val spec = WifiAwareNetworkSpecifier.Builder(pub, peerHandle)
            .setPskPassphrase(psk)
            .setPort(socket.localPort)
            .setTransportProtocol(OsConstants.IPPROTO_UDP)
            .build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(spec)
            .build()
        val cb = buildNetworkCallback(peerId, channel)
        channel.networkCallback = cb
        val handler = synchronized(stateLock) { getOrCreateHandlerLocked() }
        try {
            cm.requestNetwork(req, cb, handler, MeshConfig.AWARE_CONNECT_TIMEOUT_MS.toInt())
            val myIdx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
            val ackBytes = encodeSignedL2(session, AwareSignalingMessage.ConnectAck(myTag, myIdx, socket.localPort, epoch)) ?: return
            // Wait RESPONDER_ARM_YIELD_MS so ConnectivityService finishes arming Responder's pending NDP before Initiator calls requestNetwork
            scope.launch {
                delay(RESPONDER_ARM_YIELD_MS)
                val stillValid = synchronized(channelLock) {
                    !channel.unregistered.get() && channelsByPeerId[peerId] === channel
                }
                if (stillValid) {
                    sendL2ToPeer(publishSession, true, peerHandle, ackBytes, peerId = peerId)
                }
            }
        } catch (e: Exception) {
            _lastErrorDetail.value = "${e.javaClass.simpleName}: ${e.message?.take(60)}"
            MeshLog.w(TAG, "requestNetwork (responder) failed: ${e.javaClass.simpleName}: ${e.message}")
            evictChannel(peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_ZOMBIE)
        }
    }

    @SuppressLint("NewApi")
    private fun buildNetworkCallback(peerId: String, channel: NdpChannel): ConnectivityManager.NetworkCallback {
        return object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val sock = synchronized(channelLock) {
                    if (channel.unregistered.get() || channelsByPeerId[peerId] !== channel) return
                    channel.network = network
                    channel.socket
                }
                if (sock == null || sock.isClosed) {
                    evictChannel(peerId, AwareSignalingMessage.REASON_ZOMBIE, sendTeardown = false)
                    return
                }
                val bindResult = runCatching { network.bindSocket(sock) }
                if (bindResult.isFailure) {
                    MeshLog.w(TAG, "network.bindSocket failed for ${peerId.take(8)}: ${bindResult.exceptionOrNull()?.javaClass?.simpleName}")
                    evictChannel(peerId, AwareSignalingMessage.REASON_ZOMBIE, sendTeardown = true)
                    return
                }
                runCatching { connectivityManager?.getLinkProperties(network)?.interfaceName }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { channel.ifaceName = it }

                val hasReadyEndpoint = synchronized(channelLock) {
                    if (channel.unregistered.get() || channelsByPeerId[peerId] !== channel) return
                    channel.state = AwareChainLinkPlanner.AwareLinkState.ACTIVE
                    channel.establishedAtMs = clock()
                    channel.activeEndpoint != null && !isUnscopedLinkLocal(channel.peerIpv6)
                }
                startReceiveLoop(channel)
                publishEndpointMetrics()
                if (hasReadyEndpoint) {
                    onEndpointReady?.invoke()
                }
                runCatching { connectivityManager?.getNetworkCapabilities(network) }
                    .getOrNull()
                    ?.let { caps -> updatePeerEndpointFromCapabilities(peerId, channel, caps) }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val iface = linkProperties.interfaceName?.takeIf { it.isNotBlank() }
                val lpScopeId = linkProperties.linkAddresses
                    .firstNotNullOfOrNull { la ->
                        (la.address as? Inet6Address)
                            ?.takeIf { a -> a.isLinkLocalAddress && a.scopeId != 0 }
                            ?.scopeId
                    } ?: 0
                if (iface == null && lpScopeId == 0) return
                var endpointChanged = false
                var readyPort = 0
                var needsCapsCheck = false
                synchronized(channelLock) {
                    if (channel.unregistered.get() || channelsByPeerId[peerId] !== channel) return
                    if (iface != null) channel.ifaceName = iface
                    if (lpScopeId != 0) channel.resolvedScopeId = lpScopeId
                    val curAddr = channel.peerIpv6
                    if (curAddr is Inet6Address) {
                        val scoped = if (curAddr.isLinkLocalAddress && curAddr.scopeId == 0) {
                            scopeIpv6Address(curAddr, channel.ifaceName, channel.resolvedScopeId)
                        } else {
                            curAddr
                        }
                        if (!isUnscopedLinkLocal(scoped) && (scoped !== curAddr || channel.activeEndpoint == null)) {
                            channel.peerIpv6 = scoped
                            val port = channel.peerUdpPort
                            val host = scoped.hostAddress
                            if (host != null && port > 0) {
                                val ep = MeshEndpoint(host, port)
                                if (channel.activeEndpoint != ep) {
                                    channel.activeEndpoint?.let { channelByEndpoint.remove(it) }
                                    channel.activeEndpoint = ep
                                    channelByEndpoint[ep] = channel
                                    endpointChanged = true
                                }
                                readyPort = port
                                peersByMemberId[peerId]?.let { rec ->
                                    rec.peerIpv6 = scoped
                                    rec.peerUdpPort = port
                                }
                            }
                        }
                    } else {
                        needsCapsCheck = true
                    }
                }
                if (endpointChanged) {
                    publishEndpointMetrics()
                    if (readyPort > 0) onEndpointReady?.invoke()
                }
                if (needsCapsCheck) {
                    runCatching { connectivityManager?.getNetworkCapabilities(network) }
                        .getOrNull()
                        ?.let { caps -> updatePeerEndpointFromCapabilities(peerId, channel, caps) }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                updatePeerEndpointFromCapabilities(peerId, channel, caps)
            }

            override fun onLost(network: Network) {
                val isCurrent = synchronized(channelLock) {
                    !channel.unregistered.get() && channelsByPeerId[peerId] === channel
                }
                if (isCurrent) {
                    evictChannel(peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_ZOMBIE)
                }
            }

            override fun onUnavailable() {
                val isCurrent = synchronized(channelLock) {
                    !channel.unregistered.get() && channelsByPeerId[peerId] === channel
                }
                if (isCurrent) {
                    evictChannel(peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_ZOMBIE)
                }
            }
        }
    }

    @SuppressLint("NewApi")
    private fun updatePeerEndpointFromCapabilities(
        peerId: String,
        channel: NdpChannel,
        caps: NetworkCapabilities
    ) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
        val rawAddr: Inet6Address = runCatching { info.peerIpv6Addr }.getOrNull() ?: return
        var isNewEp = false
        var effectivePort = 0
        synchronized(channelLock) {
            if (channel.unregistered.get() || channelsByPeerId[peerId] !== channel) return
            val iface = channel.ifaceName
                ?: runCatching { channel.network?.let { connectivityManager?.getLinkProperties(it)?.interfaceName } }.getOrNull()
                    ?.also { channel.ifaceName = it }
            if (channel.resolvedScopeId == 0) {
                runCatching {
                    channel.network?.let { connectivityManager?.getLinkProperties(it)?.linkAddresses }
                        ?.firstNotNullOfOrNull { la ->
                            (la.address as? Inet6Address)?.takeIf { a -> a.isLinkLocalAddress && a.scopeId != 0 }?.scopeId
                        } ?: 0
                }.getOrDefault(0).takeIf { it > 0 }?.let { channel.resolvedScopeId = it }
            }
            val scopedAddr = scopeIpv6Address(rawAddr, iface, channel.resolvedScopeId)
            channel.peerIpv6 = scopedAddr
            val portFromInfo = runCatching { info.port }.getOrDefault(0)
            if (portFromInfo > 0 && (channel.isInitiator || channel.peerUdpPort <= 0)) {
                channel.peerUdpPort = portFromInfo
            }
            effectivePort = channel.peerUdpPort
            if (effectivePort <= 0) return
            peersByMemberId[peerId]?.let { rec ->
                rec.peerIpv6 = scopedAddr
                rec.peerUdpPort = effectivePort
            }
            // Wait for onLinkPropertiesChanged if the link-local address still has scopeId == 0;
            // publishing an unscoped fe80:: endpoint sends UDP straight into EINVAL and tears down BLE.
            if (isUnscopedLinkLocal(scopedAddr)) return
            val host = scopedAddr.hostAddress ?: return
            val ep = MeshEndpoint(host, effectivePort)
            isNewEp = channel.activeEndpoint == null || channel.activeEndpoint != ep
            channel.activeEndpoint?.let { old -> channelByEndpoint.remove(old) }
            channel.activeEndpoint = ep
            channelByEndpoint[ep] = channel
        }
        publishEndpointMetrics()
        if (isNewEp && effectivePort > 0) {
            onEndpointReady?.invoke()
        }
    }

    private fun isUnscopedLinkLocal(addr: InetAddress?): Boolean =
        addr is Inet6Address && addr.isLinkLocalAddress && addr.scopeId == 0

    private fun scopeIpv6Address(
        addr: Inet6Address,
        ifaceName: String?,
        cachedScopeId: Int = 0
    ): Inet6Address {
        if (!addr.isLinkLocalAddress || addr.scopeId != 0) return addr
        if (ifaceName.isNullOrBlank() && cachedScopeId <= 0) return addr
        return runCatching {
            val nif = ifaceName?.takeIf { it.isNotBlank() }?.let { name ->
                runCatching { NetworkInterface.getByName(name) }.getOrNull()
                    ?: runCatching {
                        NetworkInterface.getNetworkInterfaces()?.asSequence()?.firstOrNull { it.name == name }
                    }.getOrNull()
            }
            if (nif != null) {
                runCatching { Inet6Address.getByAddress(null, addr.address, nif) }.getOrNull()
                    ?.takeIf { it.scopeId != 0 }
                    ?.let { return@runCatching it }
            }
            val scopeId = (nif?.index ?: 0).takeIf { it > 0 }
                ?: ifaceName?.takeIf { it.isNotBlank() }
                    ?.let { name -> runCatching { android.system.Os.if_nametoindex(name) }.getOrDefault(0) }
                    ?.takeIf { it > 0 }
                ?: cachedScopeId
            if (scopeId > 0) {
                Inet6Address.getByAddress(null, addr.address, scopeId)
            } else {
                addr
            }
        }.getOrDefault(addr)
    }

    private fun startReceiveLoop(channel: NdpChannel) {
        if (channel.receiveJob?.isActive == true) return
        val sock = channel.socket ?: return
        channel.receiveJob = scope.launch {
            val buf = ByteArray(2048)
            while (isActive && !sock.isClosed && !channel.unregistered.get()) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    rxCount.incrementAndGet()
                    rxBytes.addAndGet(pkt.length.toLong())
                    val srcAddr = pkt.address ?: continue
                    val scopedSrcAddr = if (srcAddr is Inet6Address && srcAddr.isLinkLocalAddress && srcAddr.scopeId == 0) {
                        scopeIpv6Address(srcAddr, channel.ifaceName, channel.resolvedScopeId)
                    } else {
                        srcAddr
                    }
                    val host = scopedSrcAddr.hostAddress ?: continue
                    val ep = MeshEndpoint(host, pkt.port)
                    var epUpdated = false
                    if (!isUnscopedLinkLocal(scopedSrcAddr)) {
                        synchronized(channelLock) {
                            if (!channel.unregistered.get() && channelsByPeerId[channel.peerId] === channel) {
                                if (channel.peerIpv6 == null || isUnscopedLinkLocal(channel.peerIpv6)) {
                                    channel.peerIpv6 = scopedSrcAddr
                                }
                                if (channel.peerUdpPort <= 0 && pkt.port > 0) {
                                    channel.peerUdpPort = pkt.port
                                }
                                if (channel.activeEndpoint != ep) {
                                    channel.activeEndpoint?.let { old -> channelByEndpoint.remove(old) }
                                    channel.activeEndpoint = ep
                                    channelByEndpoint[ep] = channel
                                    epUpdated = true
                                }
                            }
                        }
                    }
                    if (epUpdated) publishEndpointMetrics()
                    val copy = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                    _incomingFrames.tryEmit(MeshFrame(ep, copy))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (sock.isClosed || !isActive || channel.unregistered.get()) break
                }
            }
        }
    }

    private fun evictChannel(peerId: String, reasonCode: Int, sendTeardown: Boolean = true) {
        val ch = synchronized(channelLock) {
            val removed = channelsByPeerId.remove(peerId) ?: return
            removed.unregistered.set(true)
            removed.activeEndpoint?.let { channelByEndpoint.remove(it) }
            removed.activeEndpoint = null
            removed
        }
        if (sendTeardown) {
            val session = activeSession
            val ctx = latestContext
            if (session != null && ctx != null) {
                val myTag = memberTagBytes(session.sessionId, ctx.localMemberId)
                val discSession: DiscoverySession? = if (ch.isInitiator) subscribeSession else publishSession
                encodeSignedL2(session, AwareSignalingMessage.LinkTeardown(myTag, reasonCode))?.let { tdBytes ->
                    sendL2ToPeer(discSession, !ch.isInitiator, ch.peerHandle, tdBytes)
                }
            }
        }
        ch.receiveJob?.cancel()
        ch.receiveJob = null
        runCatching { ch.socket?.close() }
        ch.socket = null
        val cb = ch.networkCallback
        if (cb != null) {
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        publishEndpointMetrics()
    }

    private val configRetryScheduled = AtomicBoolean(false)
    private val configRetryAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    private fun scheduleSessionConfigRetry() {
        val attempt = configRetryAttempts.get()
        if (attempt >= 3) {
            MeshLog.w(TAG, "Wi-Fi Aware config retry limit reached ($attempt); staying on fallback link until radio/session change")
            return
        }
        if (!configRetryScheduled.compareAndSet(false, true)) return
        val nextAttempt = configRetryAttempts.incrementAndGet()
        val backoffMs = 1_500L shl (nextAttempt - 1).coerceIn(0, 2)
        scope.launch {
            try {
                delay(backoffMs)
                val ctx = latestContext ?: return@launch
                val sess = activeSession ?: return@launch
                ensureActive(sess, ctx)
            } finally {
                configRetryScheduled.set(false)
            }
        }
    }

    private fun publishEndpointMetrics() {
        val eps: List<MeshEndpoint>
        val tags: Set<String>
        val activeCount: Int
        val expectUdp = latestContext?.expectUdpTraffic ?: true
        synchronized(channelLock) {
            val active = channelsByPeerId.values.filter { it.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE }
            eps = active.mapNotNull { ch ->
                val ep = ch.activeEndpoint ?: return@mapNotNull null
                if (isUnscopedLinkLocal(ch.peerIpv6)) null else ep
            }
            // Only evict BLE bridges after Aware has a scoped endpoint AND (outside UDP voice, or >= 1 verified UDP frame).
            tags = active.filter { ch ->
                ch.activeEndpoint != null &&
                    !isUnscopedLinkLocal(ch.peerIpv6) &&
                    (!expectUdp || ch.hasVerifiedUdp)
            }.map { it.peerTagHex }.toSet()
            activeCount = active.size
        }
        _activePeerEndpoints.value = eps
        _activePeerMemberTags.value = tags
        _activePeerCount.value = activeCount
        val curStatus = _status.value
        if (activeCount > 0) {
            _lastErrorDetail.value = null
        }
        if (curStatus in setOf(WifiAwareStatus.DISCOVERING, WifiAwareStatus.ACTIVE_CHAIN)) {
            _status.value = if (activeCount > 0) WifiAwareStatus.ACTIVE_CHAIN else WifiAwareStatus.DISCOVERING
        }
    }

    private fun teardownAwareSessionsLocked() {
        val peerIds = synchronized(channelLock) { channelsByPeerId.keys.toList() }
        for (peerId in peerIds) {
            evictChannel(peerId, AwareSignalingMessage.REASON_REPLACED, sendTeardown = true)
        }
        synchronized(channelLock) {
            channelByEndpoint.clear()
        }
        pendingAcceptPeers.clear()
        pendingL2Sends.clear()
        peersByMemberId.clear()
        memberIdByTagHex.clear()
        idleSubscribeSinceMs = 0L
        runCatching { publishSession?.close() }
        publishSession = null
        runCatching { subscribeSession?.close() }
        subscribeSession = null
        runCatching { awareSession?.close() }
        awareSession = null
        attachInFlight = false
    }

    private fun buildPlannerInput(
        sessionId: String,
        ctx: AwareRuntimeContext,
        nowMs: Long
    ): AwareChainLinkPlanner.PlannerInput {
        val uuid = ConvoyHash.stableSessionUuid(sessionId)
        val localIdx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
        val clampedCap = _maxNdpSessions.value.let { if (it > 0) it else DEFAULT_MAX_NDPS }.coerceIn(1, 3)
        val reservedPending = pendingAcceptPeers.count { p -> !channelsByPeerId.containsKey(p) }
        val maxNdps = (clampedCap - reservedPending).coerceAtLeast(0)

        val activeMap: Map<String, AwareChainLinkPlanner.ActiveAwareLink>
        synchronized(channelLock) {
            activeMap = channelsByPeerId.mapValues { (id, ch) ->
                AwareChainLinkPlanner.ActiveAwareLink(
                    peerId = id,
                    state = ch.state,
                    establishedAtMs = ch.establishedAtMs,
                    lastUdpAliveMs = ch.lastUdpAliveMs,
                    isInitiator = ch.isInitiator
                )
            }
        }

        // In Lobby (expectUdpTraffic == false), synthesize adjacency from local active NDPs so connected peers aren't treated as isolated
        val adj: Map<String, Set<String>>
        val reachable: Set<String>
        if (!ctx.expectUdpTraffic && ctx.graphAdjacency.isEmpty()) {
            val activeIds = activeMap.values
                .filter { it.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE }
                .map { it.peerId }
                .toSet()
            val synthAdj = HashMap<String, MutableSet<String>>()
            if (activeIds.isNotEmpty()) {
                synthAdj[ctx.localMemberId] = activeIds.toMutableSet()
                activeIds.forEach { p -> synthAdj[p] = mutableSetOf(ctx.localMemberId) }
            }
            adj = synthAdj
            reachable = activeIds + ctx.localMemberId
        } else {
            adj = ctx.graphAdjacency
            reachable = ctx.reachableMemberIds.ifEmpty { setOf(ctx.localMemberId) }
        }

        val compRoot = computeComponentRootTag(uuid, ctx.localMemberId, reachable)
        val cosLat = cos(Math.toRadians(ctx.localLatE6 / 1_000_000.0))

        val discMap = LinkedHashMap<String, AwareChainLinkPlanner.DiscoveredAwarePeer>(peersByMemberId.size)
        for ((id, rec) in peersByMemberId) {
            val distM = if (ctx.hasValidGps && rec.hasValidGps) {
                val dx = ((rec.lonE6 - ctx.localLonE6) / 1_000_000.0) * 111_320.0 * cosLat
                val dy = ((rec.latE6 - ctx.localLatE6) / 1_000_000.0) * 111_132.0
                hypot(dx, dy)
            } else {
                null
            }
            discMap[id] = AwareChainLinkPlanner.DiscoveredAwarePeer(
                memberId = id,
                rosterIdx = rec.rosterIdx,
                componentRootTag = rec.componentRootTag,
                activeNdpCount = rec.activeNdpCount,
                maxNdpSessions = rec.maxNdpSessions,
                distanceM = distM,
                discoveredAtMs = rec.discoveredAtMs,
                lastBeaconMs = rec.lastBeaconMs,
                rejectedUntilMs = rec.rejectedUntilMs,
                isLost = rec.isLost
            )
        }

        return AwareChainLinkPlanner.PlannerInput(
            localMemberId = ctx.localMemberId,
            localRosterIdx = localIdx,
            localComponentRootTag = compRoot,
            maxNdpSessions = maxNdps,
            plannedChain = ctx.plannedChain,
            discoveredPeers = discMap,
            activeLinks = activeMap,
            graphAdjacency = adj,
            reachableMemberIds = reachable,
            nowMs = nowMs,
            directTimeoutMs = ctx.directTimeoutMs,
            isLiveOfflineVoice = ctx.isLiveOfflineVoice,
            expectUdpTraffic = ctx.expectUdpTraffic,
            useEdgeTriggeredPresence = true,
            isInitiatorFn = { local, peer ->
                WifiAwareCredentials.isInitiatorByTags(
                    memberTagBytes(sessionId, local),
                    memberTagBytes(sessionId, peer)
                )
            }
        )
    }

    private fun buildLocalBeaconBytes(): ByteArray {
        val sess = activeSession
        val ctx = latestContext
        if (sess == null || ctx == null) {
            return ByteArray(AwareDiscoveryBeacon.ENCODED_SIZE_BYTES)
        }
        val uuid = ConvoyHash.stableSessionUuid(sess.sessionId)
        val myIdx = ctx.meshParticipants.indexOf(ctx.localMemberId).let { if (it >= 0) it else 0xFF }
        val myTag = memberTagBytes(sess.sessionId, ctx.localMemberId)

        var connectedMask = 0
        val activeCountSnapshot: Int
        val activeDirectIds = LinkedHashSet<String>()
        synchronized(channelLock) {
            activeCountSnapshot = channelsByPeerId.size
            for ((peerId, ch) in channelsByPeerId) {
                if (ch.state == AwareChainLinkPlanner.AwareLinkState.ACTIVE) {
                    activeDirectIds.add(peerId)
                    val pIdx = ctx.meshParticipants.indexOf(peerId)
                    if (pIdx in 0..15) connectedMask = connectedMask or (1 shl pIdx)
                }
            }
        }
        val effectiveReachable = if (ctx.expectUdpTraffic) {
            ctx.reachableMemberIds
        } else {
            ctx.reachableMemberIds + activeDirectIds
        }
        val compRoot = computeComponentRootTag(uuid, ctx.localMemberId, effectiveReachable)
        var flags = 0
        // Never leak rider GPS coordinates in cleartext over public NAN discovery beacons;
        // rider positions are sent encrypted inside V4 CONTROL POSITION_V2 packets over NDP.
        if (ctx.isLiveOfflineVoice) flags = flags or AwareDiscoveryBeacon.FLAG_OFFLINE_VOICE
        if (ctx.p2pFallbackReady) flags = flags or AwareDiscoveryBeacon.FLAG_P2P_FALLBACK_READY

        var reachableMask = 0
        for (memberId in effectiveReachable) {
            val rIdx = ctx.meshParticipants.indexOf(memberId)
            if (rIdx in 0..15) reachableMask = reachableMask or (1 shl rIdx)
        }
        if (myIdx in 0..15) reachableMask = reachableMask or (1 shl myIdx)

        return AwareDiscoveryBeacon(
            rosterIdx = myIdx,
            flags = flags,
            activeNdpCount = activeCountSnapshot.coerceIn(0, 15),
            maxNdpSessions = _maxNdpSessions.value.coerceIn(1, 15),
            memberTag = myTag,
            componentRootTag = compRoot,
            latE6 = 0,
            lonE6 = 0,
            connectedMask = connectedMask,
            reachableMask = reachableMask
        ).encode()
    }

    private fun computeComponentRootTag(
        sessionUuid: UUID,
        localMemberId: String,
        reachableIds: Set<String>
    ): ByteArray {
        var best = ConvoyHash.computeProposerTag(sessionUuid, localMemberId)
        for (id in reachableIds) {
            val tag = if (id.startsWith("tag:")) hexToBytes8(id.removePrefix("tag:")) ?: continue
            else ConvoyHash.computeProposerTag(sessionUuid, id)
            if (ConvoyHash.compareUnsignedBytes(tag, best) < 0) {
                best = tag
            }
        }
        return best
    }

    private fun resolveMemberId(
        sessionId: String,
        participants: List<String>,
        tag8: ByteArray
    ): String {
        val hex = tag8.toHex()
        val uuid = ConvoyHash.stableSessionUuid(sessionId)
        val matchedUid = participants.firstOrNull { ConvoyHash.computeProposerTag(uuid, it).contentEquals(tag8) }
        if (matchedUid != null) {
            val tagKey = "tag:$hex"
            peersByMemberId.remove(tagKey)?.let { oldPeer ->
                peersByMemberId.putIfAbsent(matchedUid, oldPeer.copy(memberId = matchedUid))
            }
            synchronized(channelLock) {
                val oldChannel = channelsByPeerId[tagKey]
                if (oldChannel != null && channelsByPeerId.remove(tagKey, oldChannel)) {
                    oldChannel.peerId = matchedUid
                    channelsByPeerId.putIfAbsent(matchedUid, oldChannel)
                }
            }
            return matchedUid
        }
        val existingChannelPeer = synchronized(channelLock) {
            channelsByPeerId.values.firstOrNull { it.peerTagHex == hex }?.peerId
        }
        if (existingChannelPeer != null) return existingChannelPeer
        return "tag:$hex"
    }

    private fun memberTagBytes(sessionId: String, memberIdOrTag: String): ByteArray {
        if (memberIdOrTag.startsWith("tag:")) {
            hexToBytes8(memberIdOrTag.removePrefix("tag:"))?.let { return it }
        }
        return ConvoyHash.computeProposerTag(ConvoyHash.stableSessionUuid(sessionId), memberIdOrTag)
    }

    private fun hexToBytes8(hex: String): ByteArray? {
        if (hex.length != 16) return null
        val out = ByteArray(8)
        for (i in 0 until 8) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun buildRejectBytes(sessionId: String, localMemberId: String, reason: Int): ByteArray {
        val tag = memberTagBytes(sessionId, localMemberId)
        val msg = AwareSignalingMessage.ConnectReject(tag, reason)
        val session = activeSession
        return if (session != null) {
            encodeSignedL2(session, msg) ?: msg.encode()
        } else {
            msg.encode()
        }
    }

    private fun sendL2ToPeer(
        session: DiscoverySession?,
        usePublishSession: Boolean,
        peerHandle: PeerHandle,
        bytes: ByteArray,
        attempt: Int = 1,
        peerId: String? = null,
        isConnectReq: Boolean = false,
        channelEpoch: Int = 0
    ): Boolean {
        session ?: return false
        val msgId = messageIdSeq.incrementAndGet()
        pendingL2Sends[msgId] = PendingL2Send(
            usePublishSession = usePublishSession,
            peerHandle = peerHandle,
            bytes = bytes,
            attempt = attempt,
            peerId = peerId,
            isConnectReq = isConnectReq,
            channelEpoch = channelEpoch
        )
        return try {
            session.sendMessage(peerHandle, msgId, bytes)
            true
        } catch (e: Exception) {
            pendingL2Sends.remove(msgId)
            MeshLog.w(TAG, "L2 sendMessage failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun handleL2SendFailure(messageId: Int) {
        val pending = pendingL2Sends.remove(messageId) ?: return
        if (pending.attempt < MeshConfig.AWARE_L2_MAX_ATTEMPTS) {
            val backoffMs = MeshConfig.AWARE_L2_RETRY_BASE_MS shl (pending.attempt - 1)
            scope.launch {
                delay(backoffMs)
                val targetSession: DiscoverySession? = if (pending.usePublishSession) publishSession else subscribeSession
                sendL2ToPeer(
                    session = targetSession,
                    usePublishSession = pending.usePublishSession,
                    peerHandle = pending.peerHandle,
                    bytes = pending.bytes,
                    attempt = pending.attempt + 1,
                    peerId = pending.peerId,
                    isConnectReq = pending.isConnectReq,
                    channelEpoch = pending.channelEpoch
                )
            }
        } else if (pending.isConnectReq && pending.peerId != null) {
            val shouldEvict = synchronized(channelLock) {
                val ch = channelsByPeerId[pending.peerId]
                ch != null && ch.epoch == pending.channelEpoch && ch.state == AwareChainLinkPlanner.AwareLinkState.CONNECTING
            }
            if (shouldEvict) {
                evictChannel(pending.peerId, sendTeardown = false, reasonCode = AwareSignalingMessage.REASON_ZOMBIE)
            }
        }
    }

    private fun hasHardwareFeature(): Boolean =
        runCatching { appContext.packageManager?.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) == true }
            .getOrDefault(false)

    private fun isWifiRadioEnabled(): Boolean = runCatching {
        wifiManager?.isWifiEnabled != false
    }.getOrDefault(true)

    @SuppressLint("InlinedApi")
    private fun hasRequiredPermissions(): Boolean {
        val changeWifi = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.CHANGE_WIFI_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val changeNetwork = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.CHANGE_NETWORK_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val nearbyOrLoc = if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
        return changeWifi && changeNetwork && nearbyOrLoc
    }

    private fun isLocationEnabledForAware(): Boolean {
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) return true
        val lm = runCatching {
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        }.getOrNull() ?: return true
        return runCatching { LocationManagerCompat.isLocationEnabled(lm) }.getOrDefault(true)
    }

    private fun registerReceiverLocked() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                awareReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        }
    }

    private fun unregisterReceiverLocked() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(awareReceiver) }
        receiverRegistered = false
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
