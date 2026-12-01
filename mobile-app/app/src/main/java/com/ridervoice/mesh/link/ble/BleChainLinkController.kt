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
    fun droppedOutgoingFrames(): Long = 0L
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

/**
 * Bounded BLE L2CAP outbound queue with optional priority separation so HELLO/CONTROL/BYE frames
 * never starve behind voice frames under radio congestion.
 */
class BlePriorityOutboundQueue(
    private val priorityEnabled: () -> Boolean = { com.ridervoice.mesh.FeatureFlags.OFFLINE_BLE_PRIORITY_QUEUE_ENABLED },
    private val voiceCapacity: Int = 16,
    private val controlCapacity: Int = 32,
    private val legacyCapacity: Int = 64
) {
    private val lock = Any()
    private val controlQueue = ArrayDeque<ByteArray>()
    private val voiceQueue = ArrayDeque<ByteArray>()
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    @Volatile private var closed = false

    val droppedVoiceCount = java.util.concurrent.atomic.AtomicLong(0L)
    val droppedControlCount = java.util.concurrent.atomic.AtomicLong(0L)

    companion object {
        fun isVoiceFrame(payload: ByteArray): Boolean {
            if (payload.isEmpty()) return false
            val vtf = payload[0].toInt() and 0xFF
            val typeCode = (vtf ushr 3) and 0x03
            return typeCode == com.ridervoice.mesh.protocol.MeshPacketType.VOICE.codeV4
        }
    }

    fun offer(payload: ByteArray): Boolean {
        if (closed) return false
        synchronized(lock) {
            if (closed) return false
            if (!priorityEnabled()) {
                while (voiceQueue.size >= legacyCapacity) {
                    voiceQueue.removeFirst()
                    droppedVoiceCount.incrementAndGet()
                }
                voiceQueue.addLast(payload)
            } else if (isVoiceFrame(payload)) {
                while (voiceQueue.size >= voiceCapacity) {
                    voiceQueue.removeFirst()
                    droppedVoiceCount.incrementAndGet()
                }
                voiceQueue.addLast(payload)
            } else {
                while (controlQueue.size >= controlCapacity) {
                    controlQueue.removeFirst()
                    droppedControlCount.incrementAndGet()
                }
                controlQueue.addLast(payload)
            }
        }
        wake.trySend(Unit)
        return true
    }

    fun pollImmediate(): ByteArray? = synchronized(lock) {
        when {
            controlQueue.isNotEmpty() -> controlQueue.removeFirst()
            voiceQueue.isNotEmpty() -> voiceQueue.removeFirst()
            else -> null
        }
    }

    suspend fun take(): ByteArray? {
        while (true) {
            pollImmediate()?.let { return it }
            if (closed) return null
            if (wake.receiveCatching().isClosed) {
                return pollImmediate()
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
        }
        wake.close()
    }
}
