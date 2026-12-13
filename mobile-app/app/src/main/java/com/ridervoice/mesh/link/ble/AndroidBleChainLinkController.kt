package com.ridervoice.mesh.link.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.MeshLog
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.ble.BleChainProtocol.toHex
import com.ridervoice.mesh.session.OfflineSession
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Android API 29+ BLE L2CAP Connection-Oriented Channel (CoC) pure-chain link controller.
 *
 * Bridges any convoy phones regardless of Wi-Fi Aware hardware support and operates even when
 * the user disables Wi-Fi in a dead zone, forming a linear chain / daisy-hop over L2CAP CoC.
 */
class AndroidBleChainLinkController(
    private val context: Context,
    private val gateOpen: () -> Boolean = { OfflineMeshGate.isBuildGateOpen() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrNull()?.takeIf { it != 0L }
            ?: (System.nanoTime() / 1_000_000L)
    },
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : BleChainLinkController {

    companion object {
        private const val TAG = "BleChainLink"
        private const val PEER_STALE_MS = 18_000L
        private const val PLANNER_TICK_MS = 1_200L
        private const val CONNECT_COOLDOWN_MS = 2_000L
        private const val CONNECT_ATTEMPT_TIMEOUT_MS = 4_500L
        private const val POST_CONNECT_HCI_SETTLE_MS = 250L
        private const val SCAN_YIELD_MIN_INTERVAL_MS = 7_000L
        private const val SCAN_YIELD_SETTLE_MS = 120L
        private const val ADV_RETRY_MIN_MS = 2_000L
        private const val ADV_RETRY_MAX_MS = 8_000L
        private const val SIMULTANEOUS_GLARE_WINDOW_MS = 4_000L
    }

    private data class DiscoveredBlePeer(
        val device: BluetoothDevice,
        val psm: Int,
        val memberTagHex: String,
        val isAwareCapable: Boolean,
        val firstSeenMs: Long,
        @Volatile var lastSeenMs: Long,
        @Volatile var nextRetryMs: Long = 0L
    )

    private class BleChannel(
        val peerTagHex: String,
        val psm: Int,
        val socket: BluetoothSocket,
        val endpoint: MeshEndpoint,
        val isOutgoing: Boolean,
        val admittedAtMs: Long,
        val outbound: BlePriorityOutboundQueue = BlePriorityOutboundQueue(),
        val closed: AtomicBoolean = AtomicBoolean(false),
        var readerJob: Job? = null,
        var writerJob: Job? = null
    )

    private val appContext = context.applicationContext ?: context
    private val btManager = runCatching {
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }.getOrNull()

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _status = MutableStateFlow(BleChainStatus.IDLE)
    override val status: StateFlow<BleChainStatus> = _status.asStateFlow()

    private val _isBleSupported = MutableStateFlow(false)
    override val isBleSupported: StateFlow<Boolean> = _isBleSupported.asStateFlow()

    private val _activePeerCount = MutableStateFlow(0)
    override val activePeerCount: StateFlow<Int> = _activePeerCount.asStateFlow()

    private val _discoveredPeerCount = MutableStateFlow(0)
    override val discoveredPeerCount: StateFlow<Int> = _discoveredPeerCount.asStateFlow()

    private val _activePeerEndpoints = MutableStateFlow<List<MeshEndpoint>>(emptyList())
    override val activePeerEndpoints: StateFlow<List<MeshEndpoint>> = _activePeerEndpoints.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 256)
    override val incomingFrames: Flow<MeshFrame> = _incomingFrames.asSharedFlow()

    private val _lastErrorDetail = MutableStateFlow<String?>(null)
    override val lastErrorDetail: StateFlow<String?> = _lastErrorDetail.asStateFlow()

    @Volatile
    override var onEndpointReady: (() -> Unit)? = null

    private val stateLock = Any()
    private val channelLock = Any()
    private val connectMutex = Mutex()
    private var receiverRegistered = false

    @Volatile private var activeSession: OfflineSession? = null
    @Volatile private var latestContext: BleRuntimeContext? = null
    @Volatile private var localSessionTag: ByteArray? = null
    @Volatile private var localMemberTag: ByteArray? = null
    @Volatile private var localMemberTagHex: String = ""

    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var serverPsm: Int = 0
    @Volatile private var advertiser: BluetoothLeAdvertiser? = null
    @Volatile private var scanner: BluetoothLeScanner? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var acceptJob: Job? = null
    private var plannerJob: Job? = null

    private val discoveredByTagHex = ConcurrentHashMap<String, DiscoveredBlePeer>()
    private val channelsByTagHex = ConcurrentHashMap<String, BleChannel>()
    private val channelByEndpoint = ConcurrentHashMap<MeshEndpoint, BleChannel>()
    private val connectingTags = ConcurrentHashMap.newKeySet<String>()

    private val txCount = AtomicLong(0L)
    private val rxCount = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val rxBytes = AtomicLong(0L)
    private val closedChannelsDropped = AtomicLong(0L)
    @Volatile private var lastRateCalcMs = 0L
    @Volatile private var lastTxSnapshot = 0L
    @Volatile private var lastRxSnapshot = 0L
    @Volatile private var currentTxRate = 0
    @Volatile private var currentRxRate = 0
    @Volatile private var lastTxBytesSnapshot = 0L
    @Volatile private var lastRxBytesSnapshot = 0L
    @Volatile private var lastByteRateCalcMs = 0L
    @Volatile private var currentTxByteRate = 0
    @Volatile private var currentRxByteRate = 0
    @Volatile private var nextScanRetryMs = 0L
    @Volatile private var nextAdvertiseRetryMs = 0L
    @Volatile private var advFailureStreak = 0
    @Volatile private var useSplitScanResponseAdvert = false
    @Volatile private var lastScanYieldMs = 0L
    @Volatile private var lastScanStartedMs = 0L
    private val recentScanStartsMs = ArrayDeque<Long>()
    @Volatile private var activeConnectSocket: BluetoothSocket? = null

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    synchronized(stateLock) {
                        teardownBleLocked()
                        if (activeSession != null) {
                            _lastErrorDetail.value = "BT_OFF"
                            _status.value = BleChainStatus.DISABLED_BT_OFF
                        }
                    }
                }
                BluetoothAdapter.STATE_ON -> {
                    val sess = activeSession
                    val rctx = latestContext
                    if (sess != null && rctx != null) {
                        ensureActive(sess, rctx)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun isBluetoothAdapterEnabled(): Boolean = runCatching {
        btManager?.adapter?.isEnabled == true
    }.getOrDefault(false)

    @SuppressLint("MissingPermission", "NewApi")
    override fun ensureActive(session: OfflineSession, runtimeContext: BleRuntimeContext) {
        if (!gateOpen()) return
        val supported = hasHardwareSupport()
        _isBleSupported.value = supported
        if (!supported) {
            _lastErrorDetail.value = "BLE_L2CAP_UNSUPPORTED"
            _status.value = BleChainStatus.UNSUPPORTED
            return
        }
        val sessionTag = BleChainProtocol.computeSessionTag4(session) ?: return
        val memberTag = ConvoyHash.computeProposerTag(
            ConvoyHash.stableSessionUuid(session.sessionId),
            runtimeContext.localMemberId
        )

        synchronized(stateLock) {
            registerReceiverLocked()
            val sessionChanged = activeSession?.sessionId != session.sessionId
            activeSession = session
            latestContext = runtimeContext
            localSessionTag = sessionTag
            localMemberTag = memberTag
            localMemberTagHex = memberTag.toHex()

            if (!isBluetoothAdapterEnabled()) {
                teardownBleLocked()
                _lastErrorDetail.value = "BT_OFF"
                _status.value = BleChainStatus.DISABLED_BT_OFF
                return
            }
            if (!hasRequiredPermissions()) {
                teardownBleLocked()
                _lastErrorDetail.value = "MISSING_BLE_PERMISSION"
                _status.value = BleChainStatus.MISSING_PERMISSION
                return
            }

            if (sessionChanged || serverSocket == null || serverPsm <= 0) {
                nextScanRetryMs = 0L
                nextAdvertiseRetryMs = 0L
                advFailureStreak = 0
                teardownBleLocked()
                startBleRadioLocked(session, runtimeContext, sessionTag, memberTag)
            } else {
                if (scanCallback == null && clock() >= nextScanRetryMs) {
                    btManager?.adapter?.let { startScanningLocked(it, sessionTag) }
                }
                // Do NOT restart an active advertisement on flag toggles (Aware/live-voice):
                // stopping & restarting legacy advertising rotates Android's BLE RPA MAC address.
                if (advertiseCallback == null && clock() >= nextAdvertiseRetryMs) {
                    refreshAdvertisingLocked(runtimeContext, sessionTag, memberTag)
                }
            }

            if (plannerJob?.isActive != true) {
                startPlannerLoopLocked()
            }
        }
    }

    override fun stop() {
        synchronized(stateLock) {
            plannerJob?.cancel()
            plannerJob = null
            activeSession = null
            latestContext = null
            localSessionTag = null
            localMemberTag = null
            localMemberTagHex = ""
            teardownBleLocked()
            unregisterReceiverLocked()
        }
        _lastErrorDetail.value = null
        _status.value = BleChainStatus.IDLE
        _activePeerCount.value = 0
        _discoveredPeerCount.value = 0
        _activePeerEndpoints.value = emptyList()
    }

    override fun handlesEndpoint(endpoint: MeshEndpoint): Boolean {
        if (!endpoint.host.startsWith(BleChainLinkController.ENDPOINT_HOST_PREFIX)) return false
        synchronized(channelLock) {
            if (channelByEndpoint.containsKey(endpoint)) return true
            val tagHex = endpoint.host.removePrefix(BleChainLinkController.ENDPOINT_HOST_PREFIX)
            return channelsByTagHex.containsKey(tagHex)
        }
    }

    override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
        if (!gateOpen()) return false
        if (payload.isEmpty() || payload.size > MeshConfig.BLE_MAX_FRAME_BYTES) return false
        val ch = synchronized(channelLock) {
            channelByEndpoint[endpoint] ?: run {
                val tagHex = endpoint.host.removePrefix(BleChainLinkController.ENDPOINT_HOST_PREFIX)
                channelsByTagHex[tagHex]
            }
        } ?: return false
        if (ch.closed.get()) return false
        return ch.outbound.offer(payload)
    }

    override fun droppedOutgoingFrames(): Long {
        var total = closedChannelsDropped.get()
        synchronized(channelLock) {
            for (ch in channelsByTagHex.values) {
                total += ch.outbound.droppedVoiceCount.get() + ch.outbound.droppedControlCount.get()
            }
        }
        return total
    }

    override fun datagramRates(): Pair<Int, Int> = calculateRates(clock())
    override fun byteRates(): Pair<Int, Int> = calculateByteRates(clock())

    private fun calculateRates(nowMs: Long): Pair<Int, Int> = synchronized(this) {
        val dt = nowMs - lastRateCalcMs
        if (dt >= 1000L) {
            val curTx = txCount.get()
            val curRx = rxCount.get()
            currentTxRate = ((curTx - lastTxSnapshot) * 1000L / dt).toInt().coerceAtLeast(0)
            currentRxRate = ((curRx - lastRxSnapshot) * 1000L / dt).toInt().coerceAtLeast(0)
            lastTxSnapshot = curTx
            lastRxSnapshot = curRx
            lastRateCalcMs = nowMs
        }
        Pair(currentTxRate, currentRxRate)
    }

    private fun calculateByteRates(nowMs: Long): Pair<Int, Int> = synchronized(this) {
        val dt = nowMs - lastByteRateCalcMs
        if (dt >= 1000L) {
            val curTxB = txBytes.get()
            val curRxB = rxBytes.get()
            currentTxByteRate = ((curTxB - lastTxBytesSnapshot) * 1000L / dt).toInt().coerceAtLeast(0)
            currentRxByteRate = ((curRxB - lastRxBytesSnapshot) * 1000L / dt).toInt().coerceAtLeast(0)
            lastTxBytesSnapshot = curTxB
            lastRxBytesSnapshot = curRxB
            lastByteRateCalcMs = nowMs
        }
        Pair(currentTxByteRate, currentRxByteRate)
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun startBleRadioLocked(
        session: OfflineSession,
        ctx: BleRuntimeContext,
        sessionTag: ByteArray,
        memberTag: ByteArray
    ) {
        val adapter = btManager?.adapter
        if (adapter == null || sdkInt < Build.VERSION_CODES.Q) {
            _status.value = BleChainStatus.UNSUPPORTED
            return
        }
        val srv = try {
            adapter.listenUsingInsecureL2capChannel()
        } catch (e: Exception) {
            MeshLog.w(TAG, "listenUsingInsecureL2capChannel failed: ${e.javaClass.simpleName}")
            _lastErrorDetail.value = "BLE_L2CAP_LISTEN_${e.javaClass.simpleName}"
            _status.value = BleChainStatus.FAILED
            return
        }
        val psm = srv.psm
        if (psm <= 0) {
            runCatching { srv.close() }
            _lastErrorDetail.value = "BLE_INVALID_PSM"
            _status.value = BleChainStatus.FAILED
            return
        }
        serverSocket = srv
        serverPsm = psm
        _lastErrorDetail.value = null
        _status.value = if (channelsByTagHex.isEmpty()) BleChainStatus.LISTENING else BleChainStatus.ACTIVE_CHAIN

        acceptJob = scope.launch {
            while (isActive && serverSocket === srv) {
                val clientSock = try {
                    srv.accept()
                } catch (e: IOException) {
                    if (!isActive || serverSocket !== srv) break
                    delay(200L)
                    continue
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    break
                }
                launch { handleIncomingSocket(session, clientSock, psm) }
            }
        }

        refreshAdvertisingLocked(ctx, sessionTag, memberTag)
        startScanningLocked(adapter, sessionTag)
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun refreshAdvertisingLocked(
        ctx: BleRuntimeContext,
        sessionTag: ByteArray,
        memberTag: ByteArray
    ) {
        val adapter = btManager?.adapter ?: return
        val adv = adapter.bluetoothLeAdvertiser ?: run {
            _lastErrorDetail.value = "BLE_ADV_UNSUPPORTED"
            MeshLog.w(TAG, "BLE peripheral advertising unsupported on this device")
            return
        }
        advertiser = adv
        val psm = serverPsm
        if (psm <= 0) return

        advertiseCallback?.let { prev -> runCatching { adv.stopAdvertising(prev) } }
        var flags = 0
        if (ctx.isWifiAwareSupported) flags = flags or BleChainProtocol.FLAG_AWARE_CAPABLE
        if (ctx.isLiveOfflineVoice) flags = flags or BleChainProtocol.FLAG_LIVE_VOICE

        val bytes = BleChainProtocol.AdvertPayload(
            flags = flags,
            psm = psm,
            sessionTag = sessionTag,
            memberTag = memberTag
        ).encode()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val parcelUuid = ParcelUuid(BleChainProtocol.SERVICE_UUID)
        val splitMode = useSplitScanResponseAdvert
        // Mode 0 fits full 16B payload inside primary ADV_IND (3B Flags + 20B MfgData = 23B <= 31B),
        // removing SCAN_RSP coalescing failures. Split Mode 1 fallback uses 4-arg ADV_IND UUID + SCAN_RSP MfgData.
        val data = if (splitMode) {
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceUuid(parcelUuid)
                .build()
        } else {
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(BleChainProtocol.MANUFACTURER_ID, bytes)
                .build()
        }
        val scanResponse = if (splitMode) {
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(BleChainProtocol.MANUFACTURER_ID, bytes)
                .build()
        } else {
            null
        }

        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                MeshLog.w(TAG, "BLE L2CAP advertise failed code=$errorCode split=$splitMode")
                _lastErrorDetail.value = "BLE_ADV_ERR_$errorCode"
                synchronized(stateLock) {
                    if (advertiseCallback === this) {
                        advertiseCallback = null
                    }
                    if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                        useSplitScanResponseAdvert = true
                        nextAdvertiseRetryMs = clock() + 500L
                    } else {
                        advFailureStreak = (advFailureStreak + 1).coerceAtMost(4)
                        val backoff = (ADV_RETRY_MIN_MS shl (advFailureStreak - 1)).coerceAtMost(ADV_RETRY_MAX_MS)
                        nextAdvertiseRetryMs = clock() + backoff
                    }
                }
            }

            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advFailureStreak = 0
                nextAdvertiseRetryMs = 0L
                if (_lastErrorDetail.value?.startsWith("BLE_ADV_") == true) {
                    _lastErrorDetail.value = null
                }
                MeshLog.d(TAG, "BLE L2CAP advertise started psm=$psm split=$splitMode")
            }
        }
        advertiseCallback = cb
        val advStart = runCatching {
            if (scanResponse != null) {
                adv.startAdvertising(settings, data, scanResponse, cb)
            } else {
                adv.startAdvertising(settings, data, cb)
            }
        }
        if (advStart.isFailure) {
            advertiseCallback = null
            advFailureStreak = (advFailureStreak + 1).coerceAtMost(4)
            nextAdvertiseRetryMs = clock() + ADV_RETRY_MIN_MS
            _lastErrorDetail.value = "BLE_ADV_${advStart.exceptionOrNull()?.javaClass?.simpleName ?: "ERR"}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScanningLocked(adapter: BluetoothAdapter, expectedSessionTag: ByteArray) {
        val sc = adapter.bluetoothLeScanner ?: run {
            _lastErrorDetail.value = "BLE_SCAN_UNSUPPORTED"
            return
        }
        scanner = sc
        scanCallback?.let { prev -> runCatching { sc.stopScan(prev) } }

        val parcelUuid = ParcelUuid(BleChainProtocol.SERVICE_UUID)
        val mfgFilter = ScanFilter.Builder()
            .setManufacturerData(
                BleChainProtocol.MANUFACTURER_ID,
                byteArrayOf(BleChainProtocol.VERSION_V1),
                byteArrayOf(0xFF.toByte())
            )
            .build()
        val uuidFilter = ScanFilter.Builder()
            .setServiceUuid(parcelUuid)
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val res = result ?: return
                val rec = res.scanRecord ?: return
                val svcData = rec.getManufacturerSpecificData(BleChainProtocol.MANUFACTURER_ID)
                    ?: rec.getServiceData(parcelUuid)
                    ?: return
                val advert = BleChainProtocol.decodeAdvert(svcData) ?: return
                if (!advert.sessionTag.contentEquals(expectedSessionTag)) return
                val peerTagHex = advert.memberTagHex
                if (peerTagHex == localMemberTagHex) return
                val now = clock()
                val existing = discoveredByTagHex[peerTagHex]
                val addrChanged = existing != null &&
                    (existing.device.address != res.device.address || existing.psm != advert.psm)
                discoveredByTagHex[peerTagHex] = if (existing == null) {
                    DiscoveredBlePeer(
                        device = res.device,
                        psm = advert.psm,
                        memberTagHex = peerTagHex,
                        isAwareCapable = advert.isAwareCapable,
                        firstSeenMs = now,
                        lastSeenMs = now
                    )
                } else {
                    existing.copy(
                        device = res.device,
                        psm = advert.psm,
                        isAwareCapable = advert.isAwareCapable,
                        firstSeenMs = if (addrChanged) now else existing.firstSeenMs,
                        lastSeenMs = now,
                        nextRetryMs = if (addrChanged) 0L else existing.nextRetryMs
                    )
                }
                pruneDiscovered(now)
            }

            override fun onScanFailed(errorCode: Int) {
                MeshLog.w(TAG, "BLE scan failed code=$errorCode")
                _lastErrorDetail.value = "BLE_SCAN_ERR_$errorCode"
                if (errorCode != ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
                    val cooldownMs = if (errorCode == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) {
                        12_000L
                    } else {
                        5_000L
                    }
                    nextScanRetryMs = clock() + cooldownMs
                    synchronized(stateLock) {
                        if (scanCallback === this) scanCallback = null
                    }
                }
            }
        }
        scanCallback = cb
        val scanStart = runCatching { sc.startScan(listOf(mfgFilter, uuidFilter), settings, cb) }
        if (scanStart.isFailure) {
            scanCallback = null
            _lastErrorDetail.value = "BLE_SCAN_${scanStart.exceptionOrNull()?.javaClass?.simpleName ?: "ERR"}"
        } else {
            val scanStartedAt = clock()
            lastScanStartedMs = scanStartedAt
            recentScanStartsMs.addLast(scanStartedAt)
            while (recentScanStartsMs.size > 10 || (recentScanStartsMs.isNotEmpty() && (scanStartedAt - recentScanStartsMs.first()) > 35_000L)) {
                recentScanStartsMs.removeFirst()
            }
        }
    }

    private fun startPlannerLoopLocked() {
        plannerJob?.cancel()
        plannerJob = scope.launch {
            while (isActive) {
                delay(PLANNER_TICK_MS)
                val session = activeSession ?: break
                val ctx = latestContext ?: continue
                if (!isBluetoothAdapterEnabled() || !hasRequiredPermissions()) continue

                // Recover advertiser/scanner if BT adapter briefly returned null right after STATE_ON.
                val sTag = localSessionTag
                val mTag = localMemberTag
                if (sTag != null && mTag != null) {
                    synchronized(stateLock) {
                        if (serverSocket != null && serverPsm > 0) {
                            val nowTick = clock()
                            if (advertiseCallback == null && nowTick >= nextAdvertiseRetryMs) {
                                refreshAdvertisingLocked(ctx, sTag, mTag)
                            }
                            if (scanCallback == null && connectingTags.isEmpty() && nowTick >= nextScanRetryMs) {
                                btManager?.adapter?.let { startScanningLocked(it, sTag) }
                            }
                        }
                    }
                }

                val now = clock()
                pruneDiscovered(now)

                val uuid = ConvoyHash.stableSessionUuid(session.sessionId)
                val plannedChainTags = ctx.plannedChain.map { memberId ->
                    ConvoyHash.computeProposerTag(uuid, memberId).toHex()
                }
                val tagHexById = HashMap<String, String>(ctx.meshParticipants.size + ctx.graphAdjacency.size)
                fun tagFor(id: String): String = tagHexById.getOrPut(id) {
                    ConvoyHash.computeProposerTag(uuid, id).toHex()
                }
                val graphByTagHex = LinkedHashMap<String, Set<String>>(ctx.graphAdjacency.size)
                for ((u, neighbors) in ctx.graphAdjacency) {
                    graphByTagHex[tagFor(u)] = neighbors.mapTo(LinkedHashSet()) { tagFor(it) }
                }

                // Prune redundant non-ideal BLE links + links superseded by high-bandwidth Wi-Fi Aware
                val awareTags = ctx.activeAwarePeerTags
                val (currentActiveTags, admittedAtSnapshot) = synchronized(channelLock) {
                    channelsByTagHex.keys.toSet() to channelsByTagHex.mapValues { it.value.admittedAtMs }
                }
                val toPrune = BleChainProtocol.planPruneTargets(
                    localTagHex = localMemberTagHex,
                    plannedChainTagHexes = plannedChainTags,
                    activeTagHexes = currentActiveTags,
                    activeAwareTagHexes = awareTags,
                    connectedGraphByTagHex = graphByTagHex,
                    admittedAtByTagHex = admittedAtSnapshot,
                    nowMs = now
                )
                for (tagHex in toPrune) {
                    closeChannel(tagHex)
                }

                // Pure chain connect planner: contiguous daisy-hop chain up to BLE_MAX_LINKS
                val activeTags = synchronized(channelLock) { channelsByTagHex.keys.toSet() }
                // Throttle/stop active BLE scanning once BLE_MAX_LINKS are already established to conserve radio & battery
                synchronized(stateLock) {
                    val sc = scanner
                    val cb = scanCallback
                    val sTag = localSessionTag
                    if (activeTags.size >= MeshConfig.BLE_MAX_LINKS) {
                        if (sc != null && cb != null) {
                            runCatching { sc.stopScan(cb) }
                            scanCallback = null
                        }
                    } else if (cb == null && sTag != null && isBluetoothAdapterEnabled()) {
                        btManager?.adapter?.let { startScanningLocked(it, sTag) }
                    }
                }
                val plannerPeers = discoveredByTagHex.values.map {
                    BleChainProtocol.BlePlannerPeer(
                        memberTagHex = it.memberTagHex,
                        isAwareCapable = it.isAwareCapable,
                        firstSeenMs = it.firstSeenMs,
                        nextRetryMs = it.nextRetryMs
                    )
                }
                val targetTags = BleChainProtocol.planConnectTargets(
                    localTagHex = localMemberTagHex,
                    plannedChainTagHexes = plannedChainTags,
                    discoveredPeers = plannerPeers,
                    activeTagHexes = activeTags,
                    activeAwareTagHexes = awareTags,
                    connectingTagHexes = connectingTags.toSet(),
                    localAwareSupported = ctx.isWifiAwareSupported,
                    nowMs = now,
                    maxLinks = MeshConfig.BLE_MAX_LINKS,
                    allowReverseFallback = true
                )
                for (targetHex in targetTags) {
                    val peer = discoveredByTagHex[targetHex] ?: continue
                    launch { connectToPeer(session, peer) }
                }
            }
        }
    }

    @SuppressLint("MissingPermission", "NewApi")
    private suspend fun connectToPeer(session: OfflineSession, peer: DiscoveredBlePeer) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        if (!connectingTags.add(peer.memberTagHex)) return
        var sock: BluetoothSocket? = null
        try {
            connectMutex.withLock {
                // Yield active LOW_LATENCY BLE scan when our Android scan-restart budget permits (>=7s apart)
                // so single-radio BT HALs don't starve LE Create Connection while staying under the 5-per-30s limit.
                var pausedScanForConnect = false
                val nowAttempt = clock()
                synchronized(stateLock) {
                    val sc = scanner
                    val cb = scanCallback
                    while (recentScanStartsMs.isNotEmpty() && (nowAttempt - recentScanStartsMs.first()) > 35_000L) {
                        recentScanStartsMs.removeFirst()
                    }
                    val recentStartsInWindow = recentScanStartsMs.count { (nowAttempt - it) < 28_000L }
                    val yieldIntervalElapsed = lastScanYieldMs == 0L ||
                        (nowAttempt - lastScanYieldMs) >= SCAN_YIELD_MIN_INTERVAL_MS
                    if (sc != null && cb != null && yieldIntervalElapsed && recentStartsInWindow < 3) {
                        runCatching { sc.stopScan(cb) }
                        scanCallback = null
                        pausedScanForConnect = true
                    }
                }
                if (pausedScanForConnect) {
                    delay(SCAN_YIELD_SETTLE_MS)
                }
                val timeoutMs = minOf(MeshConfig.BLE_CONNECT_TIMEOUT_MS, CONNECT_ATTEMPT_TIMEOUT_MS)
                val created = peer.device.createInsecureL2capChannel(peer.psm)
                sock = created
                activeConnectSocket = created
                val connectWatchdog = scope.launch {
                    delay(timeoutMs)
                    runCatching { created.close() }
                }
                try {
                    withTimeout(timeoutMs) {
                        created.connect()
                    }
                    // 2-way 8-byte random challenge-response handshake (prevents replay of sniffed handshakes)
                    val myChallenge = BleChainProtocol.generateChallenge()
                    created.outputStream.write(myChallenge)
                    created.outputStream.flush()

                    val peerChallenge = ByteArray(BleChainProtocol.CHALLENGE_BYTES)
                    withTimeout(timeoutMs) {
                        DataInputStream(created.inputStream).readFully(peerChallenge)
                    }
                    val hsOut = localMemberTag?.let { BleChainProtocol.buildChallengeHandshake(session, it, peerChallenge) }
                        ?: throw IOException("Local session unavailable")
                    created.outputStream.write(hsOut)
                    created.outputStream.flush()

                    val hsInBytes = ByteArray(BleChainProtocol.CHALLENGE_HANDSHAKE_SIZE_BYTES)
                    withTimeout(timeoutMs) {
                        DataInputStream(created.inputStream).readFully(hsInBytes)
                    }
                    val verified = BleChainProtocol.verifyChallengeHandshake(session, hsInBytes, myChallenge)
                        ?: throw IOException("BLE L2CAP challenge-response handshake auth failed")
                    connectWatchdog.cancel()
                    admitSocket(session, created, verified.memberTagHex, peer.psm, isOutgoing = true)
                    delay(POST_CONNECT_HCI_SETTLE_MS)
                } finally {
                    connectWatchdog.cancel()
                    if (activeConnectSocket === created) {
                        activeConnectSocket = null
                    }
                    if (pausedScanForConnect) {
                        lastScanYieldMs = clock()
                        if (isBluetoothAdapterEnabled()) {
                            synchronized(stateLock) {
                                val sTag = localSessionTag
                                if (scanCallback == null && sTag != null && activeSession?.sessionId == session.sessionId) {
                                    btManager?.adapter?.let { startScanningLocked(it, sTag) }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            MeshLog.w(TAG, "BLE L2CAP connect timed out to ${peer.memberTagHex.take(8)}")
            runCatching { sock?.close() }
            discoveredByTagHex[peer.memberTagHex]?.nextRetryMs = clock() + CONNECT_COOLDOWN_MS
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            MeshLog.w(TAG, "BLE L2CAP connect failed to ${peer.memberTagHex.take(8)}: ${e.javaClass.simpleName}")
            runCatching { sock?.close() }
            discoveredByTagHex[peer.memberTagHex]?.nextRetryMs = clock() + CONNECT_COOLDOWN_MS
        } finally {
            connectingTags.remove(peer.memberTagHex)
        }
    }

    private suspend fun handleIncomingSocket(session: OfflineSession, socket: BluetoothSocket, psm: Int) {
        val handshakeWatchdog = scope.launch {
            delay(MeshConfig.BLE_CONNECT_TIMEOUT_MS)
            runCatching { socket.close() }
        }
        try {
            val peerChallenge = ByteArray(BleChainProtocol.CHALLENGE_BYTES)
            withTimeout(MeshConfig.BLE_CONNECT_TIMEOUT_MS) {
                DataInputStream(socket.inputStream).readFully(peerChallenge)
            }
            val myChallenge = BleChainProtocol.generateChallenge()
            socket.outputStream.write(myChallenge)
            socket.outputStream.flush()

            val hsInBytes = ByteArray(BleChainProtocol.CHALLENGE_HANDSHAKE_SIZE_BYTES)
            withTimeout(MeshConfig.BLE_CONNECT_TIMEOUT_MS) {
                DataInputStream(socket.inputStream).readFully(hsInBytes)
            }
            val verified = BleChainProtocol.verifyChallengeHandshake(session, hsInBytes, myChallenge)
            if (verified == null) {
                runCatching { socket.close() }
                return
            }
            val hsOut = localMemberTag?.let { BleChainProtocol.buildChallengeHandshake(session, it, peerChallenge) }
            if (hsOut == null) {
                runCatching { socket.close() }
                return
            }
            socket.outputStream.write(hsOut)
            socket.outputStream.flush()

            val activeCount = synchronized(channelLock) { channelsByTagHex.size }
            if (activeCount >= MeshConfig.BLE_MAX_LINKS_MAKE_BEFORE_BREAK &&
                !synchronized(channelLock) { channelsByTagHex.containsKey(verified.memberTagHex) }
            ) {
                runCatching { socket.close() }
                return
            }
            handshakeWatchdog.cancel()
            admitSocket(session, socket, verified.memberTagHex, psm, isOutgoing = false)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            runCatching { socket.close() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            runCatching { socket.close() }
        } finally {
            handshakeWatchdog.cancel()
        }
    }

    private fun admitSocket(
        session: OfflineSession,
        socket: BluetoothSocket,
        peerTagHex: String,
        psm: Int,
        isOutgoing: Boolean
    ) {
        if (activeSession?.sessionId != session.sessionId) {
            runCatching { socket.close() }
            return
        }
        val now = clock()
        val ep = MeshEndpoint("${BleChainLinkController.ENDPOINT_HOST_PREFIX}$peerTagHex", psm)
        val ch = BleChannel(
            peerTagHex = peerTagHex,
            psm = psm,
            socket = socket,
            endpoint = ep,
            isOutgoing = isOutgoing,
            admittedAtMs = now
        )
        var rejectedGlare = false
        val prev = synchronized(channelLock) {
            val existing = channelsByTagHex[peerTagHex]
            val preferOutgoing = BleChainProtocol.isInitiatorByTagHex(localMemberTagHex, peerTagHex)
            if (existing != null &&
                !existing.closed.get() &&
                (now - existing.admittedAtMs) < SIMULTANEOUS_GLARE_WINDOW_MS &&
                existing.isOutgoing == preferOutgoing &&
                isOutgoing != preferOutgoing
            ) {
                rejectedGlare = true
                null
            } else {
                val old = channelsByTagHex.put(peerTagHex, ch)
                old?.let { channelByEndpoint.remove(it.endpoint) }
                channelByEndpoint[ep] = ch
                old
            }
        }
        if (rejectedGlare) {
            runCatching { socket.close() }
            return
        }
        prev?.let { closeChannelInstance(it) }

        ch.writerJob = scope.launch {
            val out = socket.outputStream
            try {
                while (isActive && !ch.closed.get()) {
                    val frame = ch.outbound.take() ?: break
                    if (!isActive || ch.closed.get()) break
                    BleChainProtocol.writeFrame(out, frame)
                    txCount.incrementAndGet()
                    txBytes.addAndGet(frame.size.toLong())
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                closeChannelIfCurrent(peerTagHex, ch)
            }
        }

        ch.readerJob = scope.launch {
            val input = socket.inputStream
            try {
                while (isActive && !ch.closed.get()) {
                    val payload = BleChainProtocol.readFrame(input) ?: break
                    rxCount.incrementAndGet()
                    rxBytes.addAndGet(payload.size.toLong())
                    _incomingFrames.tryEmit(MeshFrame(ep, payload))
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                closeChannelIfCurrent(peerTagHex, ch)
            }
        }

        publishMetrics()
        onEndpointReady?.invoke()
    }

    private fun closeChannelIfCurrent(peerTagHex: String, ch: BleChannel) {
        val removed = synchronized(channelLock) {
            if (channelsByTagHex[peerTagHex] === ch) {
                channelsByTagHex.remove(peerTagHex)
                channelByEndpoint.remove(ch.endpoint)
                true
            } else {
                false
            }
        }
        closeChannelInstance(ch)
        if (removed) publishMetrics()
    }

    private fun closeChannel(peerTagHex: String) {
        val ch = synchronized(channelLock) {
            val removed = channelsByTagHex.remove(peerTagHex) ?: return
            channelByEndpoint.remove(removed.endpoint)
            removed
        }
        closeChannelInstance(ch)
        publishMetrics()
    }

    private fun closeChannelInstance(ch: BleChannel) {
        if (!ch.closed.compareAndSet(false, true)) return
        closedChannelsDropped.addAndGet(ch.outbound.droppedVoiceCount.get() + ch.outbound.droppedControlCount.get())
        ch.outbound.close()
        ch.readerJob?.cancel()
        ch.writerJob?.cancel()
        runCatching { ch.socket.close() }
    }

    private fun publishMetrics() {
        val eps: List<MeshEndpoint>
        val count: Int
        synchronized(channelLock) {
            eps = channelsByTagHex.values.map { it.endpoint }
            count = channelsByTagHex.size
        }
        _activePeerEndpoints.value = eps
        _activePeerCount.value = count
        val cur = _status.value
        if (cur in setOf(BleChainStatus.LISTENING, BleChainStatus.ACTIVE_CHAIN)) {
            _status.value = if (count > 0) BleChainStatus.ACTIVE_CHAIN else BleChainStatus.LISTENING
        }
    }

    private fun pruneDiscovered(nowMs: Long) {
        discoveredByTagHex.entries.removeIf { (nowMs - it.value.lastSeenMs) > PEER_STALE_MS }
        _discoveredPeerCount.value = discoveredByTagHex.size
    }

    @SuppressLint("MissingPermission")
    private fun teardownBleLocked() {
        acceptJob?.cancel()
        acceptJob = null
        activeConnectSocket?.let { pendingSock ->
            runCatching { pendingSock.close() }
            activeConnectSocket = null
        }
        val advCb = advertiseCallback
        if (advCb != null) {
            runCatching { advertiser?.stopAdvertising(advCb) }
        }
        advertiseCallback = null
        val scanCb = scanCallback
        if (scanCb != null) {
            runCatching { scanner?.stopScan(scanCb) }
        }
        scanCallback = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverPsm = 0

        val allChannels = synchronized(channelLock) {
            val list = channelsByTagHex.values.toList()
            channelsByTagHex.clear()
            channelByEndpoint.clear()
            list
        }
        allChannels.forEach { closeChannelInstance(it) }
        discoveredByTagHex.clear()
        connectingTags.clear()
        nextAdvertiseRetryMs = 0L
        advFailureStreak = 0
        useSplitScanResponseAdvert = false
        lastScanYieldMs = 0L
    }

    private fun hasHardwareSupport(): Boolean {
        if (sdkInt < Build.VERSION_CODES.Q) return false
        val pm = appContext.packageManager ?: return false
        val adapter = btManager?.adapter ?: return false
        if (!pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return false
        return !adapter.isEnabled || adapter.bluetoothLeAdvertiser != null || adapter.isMultipleAdvertisementSupported
    }

    @android.annotation.SuppressLint("InlinedApi")
    private fun hasRequiredPermissions(): Boolean {
        return if (sdkInt >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_ADMIN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun registerReceiverLocked() {
        if (receiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        runCatching { ContextCompat.registerReceiver(appContext, btReceiver, filter, ContextCompat.RECEIVER_EXPORTED) }
        receiverRegistered = true
    }

    private fun unregisterReceiverLocked() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(btReceiver) }
        receiverRegistered = false
    }
}
