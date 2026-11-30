package com.ridervoice.mesh.link.ble

import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.session.OfflineSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

enum class BleChainStatus {
    IDLE,
    UNSUPPORTED,
    DISABLED_BT_OFF,
    MISSING_PERMISSION,
    LISTENING,
    ACTIVE_CHAIN,
    FAILED
}

data class BleRuntimeContext(
    val localMemberId: String,
    val meshParticipants: List<String>,
    val plannedChain: List<String> = emptyList(),
    val isWifiAwareSupported: Boolean = false,
    val activeAwarePeerTags: Set<String> = emptySet(),
    val isLiveOfflineVoice: Boolean = false,
    val graphAdjacency: Map<String, Set<String>> = emptyMap()
)

interface BleChainLinkController {
    val status: StateFlow<BleChainStatus>
    val isBleSupported: StateFlow<Boolean>
    val activePeerCount: StateFlow<Int>
    val discoveredPeerCount: StateFlow<Int>
    val activePeerEndpoints: StateFlow<List<MeshEndpoint>>
    val incomingFrames: Flow<MeshFrame>
    val lastErrorDetail: StateFlow<String?> get() = DEFAULT_EMPTY_ERROR
    var onEndpointReady: (() -> Unit)?
        get() = null
        set(_) {}

    fun isBluetoothAdapterEnabled(): Boolean = true
    fun handlesEndpoint(endpoint: MeshEndpoint): Boolean
    fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean
    fun datagramRates(): Pair<Int, Int> = Pair(0, 0)
    fun byteRates(): Pair<Int, Int> = Pair(0, 0)
    fun ensureActive(session: OfflineSession, runtimeContext: BleRuntimeContext)
    fun stop()

    companion object {
        const val ENDPOINT_HOST_PREFIX = "ble-"
        private val DEFAULT_EMPTY_ERROR: StateFlow<String?> = MutableStateFlow(null)
    }
}

object NoOpBleChainLinkController : BleChainLinkController {
    override val status: StateFlow<BleChainStatus> = MutableStateFlow(BleChainStatus.IDLE)
    override val isBleSupported: StateFlow<Boolean> = MutableStateFlow(false)
    override val activePeerCount: StateFlow<Int> = MutableStateFlow(0)
    override val discoveredPeerCount: StateFlow<Int> = MutableStateFlow(0)
    override val activePeerEndpoints: StateFlow<List<MeshEndpoint>> = MutableStateFlow(emptyList())
    override val incomingFrames: Flow<MeshFrame> = emptyFlow()

    override fun isBluetoothAdapterEnabled(): Boolean = false
    override fun handlesEndpoint(endpoint: MeshEndpoint): Boolean = false
    override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean = false
    override fun ensureActive(session: OfflineSession, runtimeContext: BleRuntimeContext) {}
    override fun stop() {}
}
