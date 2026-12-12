package com.ridervoice.mesh.link

import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.NoOpBleChainLinkController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Multiplexes local subnet UDP ([primaryLink]), Wi-Fi Aware IPv6 NDPs ([awareController]),
 * and universal BLE L2CAP CoC chain channels ([bleController]) behind a single [MeshLink] contract.
 */
class CompositeMeshLink(
    private val primaryLink: MeshLink,
    private val awareController: WifiAwareLinkController,
    private val bleController: BleChainLinkController = NoOpBleChainLinkController,
    private val monotonicClock: () -> Long = {
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrNull()?.takeIf { it != 0L }
            ?: (System.nanoTime() / 1_000_000L)
    },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) : MeshLink {

    override val linkId: String = "${primaryLink.linkId}+aware+ble"

    private val _state = MutableStateFlow(MeshLinkState.STOPPED)
    override val state: StateFlow<MeshLinkState> = _state.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 256)
    override val incomingFrames: Flow<MeshFrame> = _incomingFrames.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var primaryForwardJob: Job? = null
    private var awareForwardJob: Job? = null
    private var bleForwardJob: Job? = null
    private var stateForwardJob: Job? = null
    @Volatile
    var onNewAwareEndpoint: (() -> Unit)? = null

    fun setExpiryWindowProvider(provider: () -> Long) {
        (primaryLink as? UdpMeshLink)?.setExpiryWindowProvider(provider)
    }

    override suspend fun start() {
        awareController.onEndpointReady = { onNewAwareEndpoint?.invoke() }
        bleController.onEndpointReady = { onNewAwareEndpoint?.invoke() }
        if (primaryForwardJob == null) {
            primaryForwardJob = scope.launch {
                try {
                    primaryLink.incomingFrames.collect { frame ->
                        _incomingFrames.tryEmit(frame)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        if (awareForwardJob == null) {
            awareForwardJob = scope.launch {
                try {
                    awareController.incomingFrames.collect { frame ->
                        _incomingFrames.tryEmit(frame)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        if (bleForwardJob == null) {
            bleForwardJob = scope.launch {
                try {
                    bleController.incomingFrames.collect { frame ->
                        _incomingFrames.tryEmit(frame)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        if (stateForwardJob == null) {
            stateForwardJob = scope.launch {
                try {
                    kotlinx.coroutines.flow.combine(
                        primaryLink.state,
                        awareController.activePeerCount,
                        bleController.activePeerCount
                    ) { pState, awareCount, bleCount -> Triple(pState, awareCount, bleCount) }
                        .collect { refreshAggregateState() }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        try {
            primaryLink.start()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        refreshAggregateState()
    }

    private fun refreshAggregateState() {
        val pState = primaryLink.state.value
        val awareActive = awareController.activePeerCount.value > 0
        val bleActive = bleController.activePeerCount.value > 0
        _state.value = when {
            pState == MeshLinkState.RUNNING || awareActive || bleActive -> MeshLinkState.RUNNING
            else -> pState
        }
    }

    /**
     * Rebinds only [primaryLink] (LAN/hotspot UDP) on Wi-Fi interface changes without
     * tearing down active Wi-Fi Aware or BLE L2CAP peer channels or frame forwarders.
     */
    suspend fun restartPrimaryOnly() {
        try {
            primaryLink.stop()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        try {
            primaryLink.start()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        refreshAggregateState()
    }

    override suspend fun stop() {
        primaryForwardJob?.cancel()
        primaryForwardJob = null
        awareForwardJob?.cancel()
        awareForwardJob = null
        bleForwardJob?.cancel()
        bleForwardJob = null
        stateForwardJob?.cancel()
        stateForwardJob = null
        awareController.onEndpointReady = null
        bleController.onEndpointReady = null
        try {
            primaryLink.stop()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        _state.value = MeshLinkState.STOPPED
    }

    override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
        return when {
            bleController.handlesEndpoint(endpoint) || endpoint.host.startsWith(BleChainLinkController.ENDPOINT_HOST_PREFIX) ->
                bleController.send(endpoint, payload)
            awareController.handlesEndpoint(endpoint) || endpoint.host.contains(':') ->
                awareController.send(endpoint, payload)
            else -> primaryLink.send(endpoint, payload)
        }
    }

    override fun endpoints(): Set<MeshEndpoint> {
        val primaryEps = primaryLink.endpoints()
        val awareEps = awareController.activePeerEndpoints.value
        val bleEps = bleController.activePeerEndpoints.value
        if (awareEps.isEmpty() && bleEps.isEmpty()) return primaryEps
        return LinkedHashSet<MeshEndpoint>(primaryEps.size + awareEps.size + bleEps.size).apply {
            addAll(primaryEps)
            addAll(awareEps)
            addAll(bleEps)
        }
    }

    override fun noteAuthenticatedEndpoint(endpoint: MeshEndpoint) {
        when {
            bleController.handlesEndpoint(endpoint) -> Unit
            awareController.handlesEndpoint(endpoint) -> awareController.noteAuthenticatedUdpFrom(endpoint, monotonicClock())
            else -> primaryLink.noteAuthenticatedEndpoint(endpoint)
        }
    }

    override fun datagramRates(): Pair<Int, Int> {
        val (pTx, pRx) = primaryLink.datagramRates()
        val (aTx, aRx) = awareController.datagramRates()
        val (bTx, bRx) = bleController.datagramRates()
        return Pair(pTx + aTx + bTx, pRx + aRx + bRx)
    }

    override fun byteRates(): Pair<Int, Int> {
        val (pTx, pRx) = primaryLink.byteRates()
        val (aTx, aRx) = awareController.byteRates()
        val (bTx, bRx) = bleController.byteRates()
        return Pair(pTx + aTx + bTx, pRx + aRx + bRx)
    }

    fun droppedBleOutgoingFrames(): Long = bleController.droppedOutgoingFrames()
}
