package com.ridervoice.mesh.forwarding

import androidx.annotation.VisibleForTesting
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.audio.codec.OpusVoiceEncoder
import com.ridervoice.mesh.audio.codec.PcmVoiceEncoder
import com.ridervoice.mesh.audio.codec.VoiceEncoder
import com.ridervoice.mesh.discovery.HelloCodec
import com.ridervoice.mesh.discovery.HelloPayload
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.MeshLink
import com.ridervoice.mesh.protocol.AudioFormatId
import com.ridervoice.mesh.protocol.MeshPacket
import com.ridervoice.mesh.protocol.MeshPacketCodec
import com.ridervoice.mesh.protocol.MeshPacketType
import com.ridervoice.mesh.protocol.MeshPacketV4
import com.ridervoice.mesh.protocol.PayloadCrypto
import com.ridervoice.mesh.protocol.ReplayResult
import com.ridervoice.mesh.protocol.ReplayWindow
import com.ridervoice.mesh.protocol.ShortIdDirectory
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.SessionManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Outcome of processing an incoming frame through the validation and forwarding pipeline.
 */
sealed class ReceiveOutcome {
    data class Accepted(
        val packet: MeshPacket,
        val forwardedTo: List<String>
    ) : ReceiveOutcome()

    data class Dropped(val reason: DropReason) : ReceiveOutcome()

    enum class DropReason {
        DECODE_FAILED,
        BAD_VERSION,
        SESSION_MISMATCH,
        SESSION_EXPIRED,
        SELF_ORIGINATED,
        PREVIOUS_HOP_INVALID,
        SESSION_FULL,
        STALE_TIMESTAMP,
        TTL_EXHAUSTED,
        DUPLICATE,
        MALFORMED_HELLO,
        BAD_PAYLOAD,
        BAD_FORMAT,
        UNKNOWN_SOURCE,
        OVERSIZE,
        STALE_EPOCH,
        ID_COLLISION
    }
}

/**
 * Protocol v4 Daisy-hop reception, validation, local delivery, and multi-hop forwarding engine.
 *
 * Guarantees:
 * - Original [MeshPacket.sourceId] is NEVER modified when relaying.
 * - Single AES-GCM AEAD tag authenticates payload and immutable header bytes.
 * - Relays forward in-place by rewriting only mutable hop bytes (ttlHop, prevShort) with ZERO AES operations.
 * - Duplicate suppression via bounded 128-bit [ReplayWindow] per (srcShort, epoch, type).
 * - Short IDs mapped to full UUIDs via [ShortIdDirectory].
 * - No wall clock dependence on wire.
 */
class ForwardingEngine(
    private val selfId: String,
    private val selfName: String,
    private val sessionManager: SessionManager,
    private val graphRepository: MeshGraphRepository,
    private val routingTable: RoutingTable,
    private val replayWindow: ReplayWindow = ReplayWindow(),
    private val shortIdDirectory: ShortIdDirectory = ShortIdDirectory(),
    private val ttlPolicy: TtlPolicy,
    private val link: MeshLink,
    private val clock: () -> Long,
    private val onLocalVoicePacket: (MeshPacket) -> Unit = {},
    private val localEpoch: Int = SecureRandom().nextInt(),
    private val suppressRedundantRelays: Boolean = MeshConfig.SUPPRESS_REDUNDANT_RELAYS,
    private val peerFilterPort: PeerFilterPort? = null,
    private val onlineIdentitySupplier: () -> String? = { null },
    private val monotonicClock: () -> Long = clock,
    private val onLocalControlPacket: (MeshPacket) -> Unit = {},
    private val neighborTimeoutMsProvider: () -> Long = { MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS }
) {
    constructor(
        selfId: String,
        selfName: String,
        sessionManager: SessionManager,
        graphRepository: MeshGraphRepository,
        routingTable: RoutingTable,
        ttlPolicy: TtlPolicy,
        link: MeshLink,
        clock: () -> Long,
        onLocalVoicePacket: (MeshPacket) -> Unit = {},
        localEpoch: Int = SecureRandom().nextInt(),
        suppressRedundantRelays: Boolean = MeshConfig.SUPPRESS_REDUNDANT_RELAYS,
        peerFilterPort: PeerFilterPort? = null,
        onlineIdentitySupplier: () -> String? = { null },
        monotonicClock: () -> Long = clock,
        onLocalControlPacket: (MeshPacket) -> Unit = {},
        neighborTimeoutMsProvider: () -> Long = { MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS }
    ) : this(
        selfId = selfId,
        selfName = selfName,
        sessionManager = sessionManager,
        graphRepository = graphRepository,
        routingTable = routingTable,
        replayWindow = ReplayWindow(),
        shortIdDirectory = ShortIdDirectory(),
        ttlPolicy = ttlPolicy,
        link = link,
        clock = clock,
        onLocalVoicePacket = onLocalVoicePacket,
        localEpoch = localEpoch,
        suppressRedundantRelays = suppressRedundantRelays,
        peerFilterPort = peerFilterPort,
        onlineIdentitySupplier = onlineIdentitySupplier,
        monotonicClock = monotonicClock,
        onLocalControlPacket = onLocalControlPacket,
        neighborTimeoutMsProvider = neighborTimeoutMsProvider
    )

    private val voiceSeqGen = AtomicInteger(0)
    private val controlSeqGen = AtomicInteger(0)
    private val payloadKey: ByteArray = sessionManager.session.payloadKey()
    private val sessionId: String = sessionManager.session.sessionId
    private val selfShort: Int = shortIdDirectory.registerSelf(selfId)

    private val pinnedEpochs = ConcurrentHashMap<Int, Int>()
    private val retiredEpochs = ConcurrentHashMap<Int, LinkedHashSet<Int>>()
    // Bounded map tracking recently seen relayed HELLO (srcShort, epoch, seq) -> relay endpoint
    // so a legitimate direct HELLO arriving slightly after a relayed copy from a DIFFERENT endpoint
    // can still register the direct neighbor, while an attacker flipping hop 1->0 from the same
    // endpoint or with mismatched prevShort is rejected.
    private val relayedHelloLock = Any()
    private val relayedHelloOrigins = object : LinkedHashMap<String, MeshEndpoint>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MeshEndpoint>?): Boolean = size > 128
    }

    private fun dedupKind(typeCode: Int, @Suppress("UNUSED_PARAMETER") hop: Int): Int = typeCode

    private val receivedVoice = AtomicLong(0L)
    private val forwardedVoice = AtomicLong(0L)
    private val droppedDup = AtomicLong(0L)
    private val droppedInvalid = AtomicLong(0L)
    private val droppedBadVersion = AtomicLong(0L)
    private val droppedTtl = AtomicLong(0L)
    val lastVoiceDatagramBytes = AtomicLong(0L)
    val avgVoiceDatagramBytes = AtomicLong(0L)
    val droppedUnknownSource = AtomicLong(0L)
    val droppedOversize = AtomicLong(0L)
    val droppedStaleEpoch = AtomicLong(0L)
    val idCollision = AtomicLong(0L)
    val nullFormatBlackoutMs = AtomicLong(0L)
    val txSequenceGaps = AtomicLong(0L)
    @Volatile private var nullFormatStartMs: Long = 0L
    @Volatile private var lastCpuLogMs: Long = 0L
    @Volatile private var lastTransmittedVoiceSeq: Int = -1
    @Volatile var onIncomingFrameUsEma: Double = 0.0
    @Volatile var originateVoiceUsEma: Double = 0.0
    @Volatile var captureToSendMs: Double = 0.0
    val epoch: Int get() = localEpoch

    var selfSupportedFormatsProvider: () -> Int = { AudioFormatId.BITMASK_ALL }
    var onFormatChangedListener: ((Int) -> Unit)? = null

    private var voiceEncoder: VoiceEncoder? = null
    private var inTalkspurt: Boolean = false
    private var lastNegotiatedFormat: Int? = null
    private var lastMembershipChangeTimeMs: Long = 0L
    private var previousKnownMemberIds: Set<String> = emptySet()

    private fun getOrCreateVoiceEncoder(fmt: Int): VoiceEncoder {
        val existing = voiceEncoder
        if (existing != null && existing.formatId == fmt) {
            return existing
        }
        val created: VoiceEncoder = if (fmt == AudioFormatId.OPUS_16K_MONO_20MS) {
            OpusVoiceEncoder()
        } else {
            PcmVoiceEncoder()
        }
        voiceEncoder = created
        return created
    }

    fun currentNegotiatedFormat(): Int? {
        val snapshot = graphRepository.snapshots.value
        val otherMembers = snapshot.nodes.filter { it.key != selfId && !it.value.isAdjacencyStub }
        val now = monotonicClock()

        val currentMemberIds = otherMembers.keys.toSet()
        if (currentMemberIds != previousKnownMemberIds) {
            lastMembershipChangeTimeMs = now
            previousKnownMemberIds = currentMemberIds
        }

        val ownMask = selfSupportedFormatsProvider()
        if (otherMembers.isEmpty()) {
            val soloFmt = if ((ownMask and AudioFormatId.BITMASK_OPUS) != 0) {
                AudioFormatId.OPUS_16K_MONO_20MS
            } else if ((ownMask and AudioFormatId.BITMASK_PCM) != 0) {
                AudioFormatId.PCM16_16K_MONO
            } else null
            return soloFmt
        }

        val unknownMembers = otherMembers.values.filter { it.supportedFormats == null }
        val candidateFormat = if (unknownMembers.isNotEmpty()) {
            val anyRecent = unknownMembers.any { (now - it.firstSeenAt) < 3 * MeshConfig.HELLO_INTERVAL_MS }
            if (anyRecent) {
                null
            } else {
                AudioFormatId.PCM16_16K_MONO
            }
        } else {
            var intersection = ownMask
            for (m in otherMembers.values) {
                intersection = intersection and (m.supportedFormats ?: 0)
            }
            if ((intersection and AudioFormatId.BITMASK_OPUS) != 0) {
                AudioFormatId.OPUS_16K_MONO_20MS
            } else if ((intersection and AudioFormatId.BITMASK_PCM) != 0) {
                AudioFormatId.PCM16_16K_MONO
            } else {
                null
            }
        }

        if (candidateFormat == null) {
            if (nullFormatStartMs == 0L) {
                nullFormatStartMs = now
            } else {
                val delta = (now - nullFormatStartMs).coerceAtLeast(0L)
                if (delta > 0L) {
                    nullFormatBlackoutMs.addAndGet(delta)
                    nullFormatStartMs = now
                }
            }
            return null
        }
        if (nullFormatStartMs != 0L) {
            val delta = (now - nullFormatStartMs).coerceAtLeast(0L)
            if (delta > 0L) {
                nullFormatBlackoutMs.addAndGet(delta)
            }
            nullFormatStartMs = 0L
        }

        val effectiveFormat = if (candidateFormat == AudioFormatId.OPUS_16K_MONO_20MS) {
            if (lastNegotiatedFormat == AudioFormatId.PCM16_16K_MONO && (now - lastMembershipChangeTimeMs) < 2000L) {
                AudioFormatId.PCM16_16K_MONO
            } else {
                AudioFormatId.OPUS_16K_MONO_20MS
            }
        } else {
            candidateFormat
        }

        if (lastNegotiatedFormat != null && lastNegotiatedFormat != effectiveFormat) {
            lastNegotiatedFormat = effectiveFormat
            voiceEncoder = null
            onFormatChangedListener?.invoke(effectiveFormat)
        } else {
            lastNegotiatedFormat = effectiveFormat
        }

        return effectiveFormat
    }

    data class Counters(
        val received: Long,
        val forwarded: Long,
        val dup: Long,
        val invalid: Long,
        val ttl: Long,
        val staleTimestamp: Long = 0L,
        val suspectedClockSkewMs: Long = 0L,
        val suspectedClockSkewPeerId: String? = null,
        val droppedBadVersion: Long = 0L,
        val lastVoiceDatagramBytes: Long = 0L,
        val avgVoiceDatagramBytes: Long = 0L,
        val droppedUnknownSource: Long = 0L,
        val droppedOversize: Long = 0L,
        val droppedStaleEpoch: Long = 0L,
        val idCollision: Long = 0L,
        val captureToSendMs: Double = 0.0,
        val onIncomingFrameUsEma: Double = 0.0,
        val originateVoiceUsEma: Double = 0.0,
        val nullFormatBlackoutMs: Long = 0L,
        val txSequenceGaps: Long = 0L
    )

    fun counters() = Counters(
        received = receivedVoice.get(),
        forwarded = forwardedVoice.get(),
        dup = droppedDup.get(),
        invalid = droppedInvalid.get(),
        ttl = droppedTtl.get(),
        droppedBadVersion = droppedBadVersion.get(),
        lastVoiceDatagramBytes = lastVoiceDatagramBytes.get(),
        avgVoiceDatagramBytes = avgVoiceDatagramBytes.get(),
        droppedUnknownSource = droppedUnknownSource.get(),
        droppedOversize = droppedOversize.get(),
        droppedStaleEpoch = droppedStaleEpoch.get(),
        idCollision = idCollision.get(),
        captureToSendMs = captureToSendMs,
        onIncomingFrameUsEma = onIncomingFrameUsEma,
        originateVoiceUsEma = originateVoiceUsEma,
        nullFormatBlackoutMs = nullFormatBlackoutMs.get(),
        txSequenceGaps = txSequenceGaps.get()
    )

    /**
     * Originates a new local voice frame from this device and sends it to all direct neighbors.
     */
    fun originateVoice(pcmPayload: ByteArray, captureElapsedRealtimeNanos: Long = 0L, isGated: Boolean = false): MeshPacket? {
        val t0 = System.nanoTime()
        val now = clock()
        if (sessionManager.session.isExpired(now)) return null
        val fmt = currentNegotiatedFormat() ?: return null
        val seq = voiceSeqGen.incrementAndGet() and 0xFFFFFF

        if (isGated) {
            if (inTalkspurt) {
                inTalkspurt = false
                val marker = ByteArray(1)
                return transmitVoicePacket(marker, fmt, seq, captureElapsedRealtimeNanos, t0)
            } else {
                return null
            }
        }

        val enc = getOrCreateVoiceEncoder(fmt)
        val encoded = enc.encode(pcmPayload)

        // Empty array signals an encode failure: drop this frame silently without unpriming talkspurt
        if (encoded.isEmpty()) {
            return null
        }

        val isSilence = encoded.size <= 2
        if (isSilence) {
            if (inTalkspurt) {
                inTalkspurt = false
                val marker = ByteArray(1)
                return transmitVoicePacket(marker, fmt, seq, captureElapsedRealtimeNanos, t0)
            } else {
                val elapsedUs = (System.nanoTime() - t0) / 1000.0
                originateVoiceUsEma = if (originateVoiceUsEma == 0.0) elapsedUs else (0.9 * originateVoiceUsEma + 0.1 * elapsedUs)
                return null
            }
        } else {
            inTalkspurt = true
            return transmitVoicePacket(encoded, fmt, seq, captureElapsedRealtimeNanos, t0)
        }
    }

    private fun transmitVoicePacket(
        payload: ByteArray,
        fmt: Int,
        seq: Int,
        captureElapsedRealtimeNanos: Long,
        t0: Long
    ): MeshPacket {
        val packet = MeshPacket(
            type = MeshPacketType.VOICE,
            sessionId = sessionId,
            sourceId = selfId,
            sourceShortId = selfShort,
            sequence = seq,
            ttl = ttlPolicy.defaultTtl,
            hopCount = 0,
            previousHopId = selfId,
            previousHopShortId = selfShort,
            audioFormat = fmt,
            epoch = localEpoch,
            payload = payload
        )
        replayWindow.accept(selfShort, localEpoch, MeshPacketType.VOICE.codeV4, seq)
        val wire = MeshPacketCodec.encode(packet, payloadKey)
        val wireLen = wire.size.toLong()
        lastVoiceDatagramBytes.set(wireLen)
        val curAvg = avgVoiceDatagramBytes.get()
        avgVoiceDatagramBytes.set(if (curAvg == 0L) wireLen else (0.9 * curAvg + 0.1 * wireLen).toLong())

        if (lastTransmittedVoiceSeq >= 0) {
            val expectedNext = (lastTransmittedVoiceSeq + 1) and 0xFFFFFF
            if (seq != expectedNext && payload.size > 2) {
                txSequenceGaps.incrementAndGet()
            }
        }
        lastTransmittedVoiceSeq = seq

        val monoNow = monotonicClock()
        val timeoutMs = neighborTimeoutMsProvider()
        val targets = graphRepository.forwardingView().neighbors.filter { (monoNow - it.lastSeen) <= timeoutMs }
        val allowFailover = com.ridervoice.mesh.FeatureFlags.OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED
        var sentFirst = false
        for (neighbor in targets) {
            var sent = link.send(neighbor.endpoint, wire)
            if (!sent && allowFailover && neighbor.endpoints.size > 1) {
                for (fallbackEp in neighbor.endpoints) {
                    if (fallbackEp == neighbor.endpoint) continue
                    if (link.send(fallbackEp, wire)) {
                        sent = true
                        break
                    }
                }
            }
            if (sent && !sentFirst) {
                sentFirst = true
                if (captureElapsedRealtimeNanos > 0L) {
                    val sendNanos = runCatching { android.os.SystemClock.elapsedRealtimeNanos() }.getOrNull()?.takeIf { it != 0L } ?: System.nanoTime()
                    val diffMs = (sendNanos - captureElapsedRealtimeNanos) / 1_000_000.0
                    if (diffMs >= 0.0) {
                        captureToSendMs = if (captureToSendMs == 0.0) diffMs else (0.9 * captureToSendMs + 0.1 * diffMs)
                    }
                }
            }
        }
        val elapsedUs = (System.nanoTime() - t0) / 1000.0
        originateVoiceUsEma = if (originateVoiceUsEma == 0.0) elapsedUs else (0.9 * originateVoiceUsEma + 0.1 * elapsedUs)
        if (com.ridervoice.mesh.FeatureFlags.OFFLINE_DIAGNOSTICS_COUNTERS_ENABLED && (monoNow - lastCpuLogMs) >= 10_000L) {
            lastCpuLogMs = monoNow
            com.ridervoice.mesh.MeshLog.d(
                "MeshCpu",
                "originateVoiceUsEma=${originateVoiceUsEma.toLong()} onIncomingFrameUsEma=${onIncomingFrameUsEma.toLong()} avgWireB=${avgVoiceDatagramBytes.get()}"
            )
        }
        return packet
    }

    /**
     * Originates a HELLO discovery heartbeat and broadcasts it to all known endpoints and broadcast addresses.
     */
    fun originateHello(broadcastEndpoints: Collection<MeshEndpoint> = emptyList()): MeshPacket? {
        val now = clock()
        if (sessionManager.session.isExpired(now)) return null
        val monoNow = monotonicClock()
        graphRepository.expire()
        val snapshot = graphRepository.currentSnapshot()
        routingTable.recompute(snapshot, monoNow)

        val seq = controlSeqGen.incrementAndGet() and 0xFFFFFF
        val onlineId = onlineIdentitySupplier()
        val onlineTag = if (onlineId != null) {
            PayloadCrypto.computeOnlineIdTag(payloadKey, onlineId)
        } else null
        val hello = HelloPayload(
            deviceId = selfId,
            name = selfName,
            graphVersion = snapshot.version.toInt(),
            neighborIds = graphRepository.directNeighborIds(),
            onlineIdTag = onlineTag,
            supportedFormats = selfSupportedFormatsProvider()
        )
        val plainHello = HelloCodec.encode(hello)
        val packet = MeshPacket(
            type = MeshPacketType.HELLO,
            sessionId = sessionId,
            sourceId = selfId,
            sourceShortId = selfShort,
            sequence = seq,
            ttl = MeshConfig.HELLO_TTL,
            hopCount = 0,
            previousHopId = selfId,
            previousHopShortId = selfShort,
            audioFormat = AudioFormatId.NONE,
            epoch = localEpoch,
            payload = plainHello
        )
        replayWindow.accept(selfShort, localEpoch, DIRECT_HELLO_KIND, seq)
        val wire = MeshPacketCodec.encode(packet, payloadKey)
        val endpoints = LinkedHashSet<MeshEndpoint>()
        graphRepository.directNeighbors().forEach { endpoints.add(it.endpoint) }
        endpoints.addAll(link.endpoints())
        endpoints.addAll(broadcastEndpoints)
        for (ep in endpoints) {
            link.send(ep, wire)
        }
        return packet
    }

    /**
     * Originates a BYE packet when leaving the session.
     */
    fun originateBye(): MeshPacket {
        val seq = controlSeqGen.incrementAndGet() and 0xFFFFFF
        val packet = MeshPacket(
            type = MeshPacketType.BYE,
            sessionId = sessionId,
            sourceId = selfId,
            sourceShortId = selfShort,
            sequence = seq,
            ttl = MeshConfig.HELLO_TTL,
            hopCount = 0,
            previousHopId = selfId,
            previousHopShortId = selfShort,
            audioFormat = AudioFormatId.NONE,
            epoch = localEpoch,
            payload = ByteArray(0)
        )
        replayWindow.accept(selfShort, localEpoch, MeshPacketType.BYE.codeV4, seq)
        val wire = MeshPacketCodec.encode(packet, payloadKey)
        val targets = graphRepository.directNeighbors()
        for (neighbor in targets) {
            link.send(neighbor.endpoint, wire)
        }
        return packet
    }

    /**
     * Originates a convoy switching CONTROL packet (v7 Section 11.4).
     * Authenticated/encrypted via V4 AEAD and forwarded up to DEFAULT_TTL hops.
     */
    fun originateControl(payload: ByteArray, broadcastEndpoints: List<MeshEndpoint> = emptyList()): MeshPacket {
        require(payload.size <= MeshConfig.MAX_CONTROL_PAYLOAD_BYTES) {
            "Control payload ${payload.size} exceeds MAX_CONTROL_PAYLOAD_BYTES (${MeshConfig.MAX_CONTROL_PAYLOAD_BYTES})"
        }
        val seq = controlSeqGen.incrementAndGet() and 0xFFFFFF
        val packet = MeshPacket(
            type = MeshPacketType.CONTROL,
            sessionId = sessionId,
            sourceId = selfId,
            sourceShortId = selfShort,
            sequence = seq,
            ttl = MeshConfig.DEFAULT_TTL,
            hopCount = 0,
            previousHopId = selfId,
            previousHopShortId = selfShort,
            audioFormat = AudioFormatId.NONE,
            epoch = localEpoch,
            payload = payload
        )
        replayWindow.accept(selfShort, localEpoch, MeshPacketType.CONTROL.codeV4, seq)
        val wire = MeshPacketCodec.encode(packet, payloadKey)
        val endpoints = LinkedHashSet<MeshEndpoint>()
        graphRepository.directNeighbors().forEach { endpoints.add(it.endpoint) }
        endpoints.addAll(link.endpoints())
        endpoints.addAll(broadcastEndpoints)
        for (ep in endpoints) {
            link.send(ep, wire)
        }
        return packet
    }

    /**
     * Processes an incoming raw [MeshFrame] through the validation and forwarding pipeline.
     */
    fun onIncomingFrame(frame: MeshFrame): ReceiveOutcome {
        val t0 = System.nanoTime()
        try {
            return processIncomingFrame(frame)
        } finally {
            val elapsedUs = (System.nanoTime() - t0) / 1000.0
            onIncomingFrameUsEma = if (onIncomingFrameUsEma == 0.0) elapsedUs else (0.9 * onIncomingFrameUsEma + 0.1 * elapsedUs)
        }
    }

    private fun processIncomingFrame(frame: MeshFrame): ReceiveOutcome {
        if (frame.data.size < MeshPacketV4.MIN_PACKET_LEN) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.DECODE_FAILED)
        }

        val vtf = frame.data[0].toInt() and 0xFF
        val version = (vtf ushr 5) and 0x07
        if (version != MeshPacketV4.VERSION) {
            droppedBadVersion.incrementAndGet()
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.BAD_VERSION)
        }

        val typeCode = (vtf ushr 3) and 0x03
        val type = MeshPacketType.fromCodeV4(typeCode)
        if (type == null) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.DECODE_FAILED)
        }

        val fmt = vtf and 0x07
        val ttlHop = frame.data[1].toInt() and 0xFF
        val ttl = (ttlHop ushr 4) and 0x0F
        val hop = ttlHop and 0x0F

        val srcShort = ByteBuffer.wrap(frame.data, 2, 4).order(ByteOrder.BIG_ENDIAN).int
        val prevShort = ByteBuffer.wrap(frame.data, 6, 4).order(ByteOrder.BIG_ENDIAN).int
        val epoch = ByteBuffer.wrap(frame.data, 10, 4).order(ByteOrder.BIG_ENDIAN).int
        val seq = ((frame.data[14].toInt() and 0xFF) shl 16) or ((frame.data[15].toInt() and 0xFF) shl 8) or (frame.data[16].toInt() and 0xFF)

        val now = clock()
        if (sessionManager.session.isExpired(now)) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.SESSION_EXPIRED)
        }

        // Validate source ID & previous hop ID
        if (srcShort == selfShort) {
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.SELF_ORIGINATED)
        }
        if (prevShort == selfShort) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.PREVIOUS_HOP_INVALID)
        }
        if (hop == 0 && prevShort != srcShort) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.PREVIOUS_HOP_INVALID)
        }

        // Enforce debug peer filter when configured
        if (peerFilterPort != null) {
            val prevId = shortIdDirectory.resolve(prevShort)
            if (prevId != null && !peerFilterPort.shouldAccept(prevId)) {
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.PREVIOUS_HOP_INVALID)
            }
        }

        // Check TTL and hop count bounds
        if (!ttlPolicy.isTtlValidOnReceive(ttl, hop)) {
            droppedTtl.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.TTL_EXHAUSTED)
        }

        // Check VOICE payload limits and format support
        if (type == MeshPacketType.VOICE) {
            if (fmt == AudioFormatId.OPUS_16K_MONO_20MS && frame.data.size > MeshConfig.MAX_VOICE_DATAGRAM_BYTES) {
                droppedOversize.incrementAndGet()
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.OVERSIZE)
            }
            if (fmt == AudioFormatId.PCM16_16K_MONO && frame.data.size > (MeshPacketV4.HEADER_LEN + MeshConfig.BYTES_PER_FRAME + MeshPacketV4.TAG_LEN)) {
                droppedOversize.incrementAndGet()
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.OVERSIZE)
            }

            val selfMask = selfSupportedFormatsProvider()
            val bit = when (fmt) {
                AudioFormatId.PCM16_16K_MONO -> AudioFormatId.BITMASK_PCM
                AudioFormatId.OPUS_16K_MONO_20MS -> AudioFormatId.BITMASK_OPUS
                else -> 0
            }
            if ((selfMask and bit) == 0) {
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.BAD_FORMAT)
            }
        }

        // Direct hop-0 packets MUST have prevShort == srcShort; reject spoofed hop-flip attacks immediately
        if (hop == 0 && prevShort != srcShort) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.DECODE_FAILED)
        }

        val dedupKind = dedupKind(typeCode, hop)
        val helloDedupKey = if (type == MeshPacketType.HELLO) "$srcShort:$epoch:$seq" else null
        if (replayWindow.isDuplicateOrOld(srcShort, epoch, dedupKind, seq)) {
            if (hop == 0 && type == MeshPacketType.HELLO && helloDedupKey != null) {
                val relayedOrigin = synchronized(relayedHelloLock) { relayedHelloOrigins[helloDedupKey] }
                val isSecondaryRadioEndpoint = frame.from.host.contains(':') || frame.from.host.startsWith("ble:")
                if ((relayedOrigin != null && relayedOrigin != frame.from) || isSecondaryRadioEndpoint) {
                    val dupCipher = frame.data.copyOfRange(MeshPacketV4.HEADER_LEN, frame.data.size)
                    val dupKey = PayloadCrypto.sourceKeySpecV4(payloadKey, srcShort, epoch)
                    val dupNonce = PayloadCrypto.nonceV4(typeCode, seq, epoch)
                    val dupAad = PayloadCrypto.aadV4(vtf.toByte(), srcShort, epoch, seq)
                    val dupPlain = PayloadCrypto.openV4(dupKey, dupNonce, dupAad, dupCipher)
                    if (dupPlain != null) {
                        if (isSecondaryRadioEndpoint) {
                            link.noteAuthenticatedEndpoint(frame.from)
                        }
                        if (relayedOrigin != null && relayedOrigin != frame.from) {
                            val removed = synchronized(relayedHelloLock) { relayedHelloOrigins.remove(helloDedupKey) != null }
                            if (removed) {
                                val helloPayload = HelloCodec.decode(dupPlain)
                                if (helloPayload != null &&
                                    helloPayload.deviceId.isNotBlank() &&
                                    helloPayload.deviceId != selfId &&
                                    (peerFilterPort?.shouldAccept(helloPayload.deviceId) != false) &&
                                    runCatching { shortIdDirectory.registerHello(helloPayload.deviceId, srcShort) }.getOrDefault(false)
                                ) {
                                    link.noteAuthenticatedEndpoint(frame.from)
                                    val monoNow = monotonicClock()
                                    val changed = graphRepository.onHello(
                                        sourceId = helloPayload.deviceId,
                                        name = helloPayload.name,
                                        hopCount = 0,
                                        endpoint = frame.from,
                                        neighborIds = helloPayload.neighborIds,
                                        sequence = seq,
                                        epoch = epoch,
                                        onlineIdTag = helloPayload.onlineIdTag,
                                        supportedFormats = helloPayload.supportedFormats
                                    )
                                    if (changed) {
                                        routingTable.recompute(graphRepository.currentSnapshot(), monoNow)
                                    }
                                    val promotedPacket = MeshPacket(
                                        type = MeshPacketType.HELLO,
                                        sessionId = sessionId,
                                        sourceId = helloPayload.deviceId,
                                        sourceShortId = srcShort,
                                        sequence = seq,
                                        ttl = ttl,
                                        hopCount = 0,
                                        previousHopId = helloPayload.deviceId,
                                        previousHopShortId = srcShort,
                                        audioFormat = fmt,
                                        epoch = epoch,
                                        payload = dupPlain
                                    )
                                    return ReceiveOutcome.Accepted(promotedPacket, emptyList())
                                }
                            }
                        }
                    }
                }
            }
            droppedDup.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.DUPLICATE)
        }

        // Authenticate AEAD tag and decrypt payload
        val ciphertextAndTag = frame.data.copyOfRange(MeshPacketV4.HEADER_LEN, frame.data.size)
        val sourceKey = PayloadCrypto.sourceKeySpecV4(payloadKey, srcShort, epoch)
        val nonce = PayloadCrypto.nonceV4(typeCode, seq, epoch)
        val aad = PayloadCrypto.aadV4(vtf.toByte(), srcShort, epoch, seq)

        val plain = PayloadCrypto.openV4(sourceKey, nonce, aad, ciphertextAndTag)
        if (plain == null) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.DECODE_FAILED)
        }

        if (type == MeshPacketType.VOICE && !plainSizeValid(fmt, plain.size)) {
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.BAD_PAYLOAD)
        }
        if (type == MeshPacketType.CONTROL && plain.size > MeshConfig.MAX_CONTROL_PAYLOAD_BYTES) {
            droppedOversize.incrementAndGet()
            droppedInvalid.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.OVERSIZE)
        }

        // Pre-validate plain formats
        var sourceFullId: String? = null
        var prevHopFullId: String = ""
        var decodedHello: HelloPayload? = null

        when (type) {
            MeshPacketType.HELLO -> {
                val h = HelloCodec.decode(plain)
                if (h == null) {
                    droppedInvalid.incrementAndGet()
                    return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.MALFORMED_HELLO)
                }
                if (MeshPacketV4.shortId(h.deviceId) != srcShort) {
                    droppedInvalid.incrementAndGet()
                    return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.BAD_PAYLOAD)
                }
                val registered = shortIdDirectory.registerHello(h.deviceId, srcShort)
                if (!registered) {
                    idCollision.incrementAndGet()
                    return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.ID_COLLISION)
                }
                sourceFullId = h.deviceId
                prevHopFullId = if (hop == 0) sourceFullId else (shortIdDirectory.resolve(prevShort) ?: "")
                decodedHello = h
            }
            MeshPacketType.VOICE,
            MeshPacketType.BYE,
            MeshPacketType.CONTROL -> {
                val resolvedSrc = shortIdDirectory.resolve(srcShort)
                if (resolvedSrc == null) {
                    droppedUnknownSource.incrementAndGet()
                    droppedInvalid.incrementAndGet()
                    return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.UNKNOWN_SOURCE)
                }
                sourceFullId = resolvedSrc
                prevHopFullId = if (hop == 0) resolvedSrc else (shortIdDirectory.resolve(prevShort) ?: resolvedSrc)

                if (type == MeshPacketType.BYE && plain.isNotEmpty()) {
                    droppedInvalid.incrementAndGet()
                    return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.BAD_PAYLOAD)
                }
            }
        }

        // Epoch pinning validation with retired-epoch guard
        val pinned = pinnedEpochs[srcShort]
        if (type == MeshPacketType.HELLO) {
            val retired = retiredEpochs[srcShort]
            val isRetired = retired != null && synchronized(retired) { epoch in retired }
            if (isRetired && pinned != epoch) {
                droppedStaleEpoch.incrementAndGet()
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.STALE_EPOCH)
            }
            if (pinned != null && pinned != epoch) {
                val set = retiredEpochs.getOrPut(srcShort) { LinkedHashSet() }
                synchronized(set) {
                    set.add(pinned)
                    while (set.size > 16) {
                        val first = set.firstOrNull() ?: break
                        set.remove(first)
                    }
                }
            }
            pinnedEpochs[srcShort] = epoch
        } else {
            if (pinned == null) {
                pinnedEpochs[srcShort] = epoch
            } else if (pinned != epoch) {
                droppedStaleEpoch.incrementAndGet()
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.STALE_EPOCH)
            }
        }

        // Session admission check
        val candidateIds = if (prevHopFullId.isNotBlank() && prevHopFullId != sourceFullId) {
            listOf(sourceFullId, prevHopFullId)
        } else {
            listOf(sourceFullId)
        }
        when (sessionManager.canAdmitAll(candidateIds)) {
            SessionManager.Admission.ADMITTED,
            SessionManager.Admission.ALREADY_MEMBER -> Unit
            SessionManager.Admission.REJECTED_FULL -> {
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.SESSION_FULL)
            }
            SessionManager.Admission.REJECTED_EXPIRED -> {
                droppedInvalid.incrementAndGet()
                return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.SESSION_EXPIRED)
            }
        }

        // Accept into replay window
        val replayRes = replayWindow.accept(srcShort, epoch, dedupKind, seq)
        if (replayRes != ReplayResult.NEW) {
            droppedDup.incrementAndGet()
            return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.DUPLICATE)
        }

        // Update session manager state
        if (prevHopFullId.isNotBlank() && prevHopFullId != sourceFullId) {
            sessionManager.admitAndTouch(sourceFullId, prevHopFullId)
        } else {
            sessionManager.admitAndTouch(sourceFullId)
        }

        if (hop == 0) {
            link.noteAuthenticatedEndpoint(frame.from)
        } else if (type == MeshPacketType.HELLO && helloDedupKey != null) {
            synchronized(relayedHelloLock) {
                relayedHelloOrigins[helloDedupKey] = frame.from
            }
        }

        val monoNow = monotonicClock()
        if (graphRepository.expire()) {
            routingTable.recompute(graphRepository.currentSnapshot(), monoNow)
        }

        val forwardedTo = ArrayList<String>()

        // Earlier forwarding for VOICE: forward immediately before local delivery to minimize relay hop latency
        if (type == MeshPacketType.VOICE) {
            if (ttlPolicy.canForwardAfterReceive(ttl) &&
                ttlPolicy.tryConsumeForwardBudget(sourceFullId)
            ) {
                val forwardedWire = MeshPacketV4.rewriteMutableFieldsForForward(
                    datagram = frame.data,
                    newTtl = ttl - 1,
                    newHop = hop + 1,
                    selfShort = selfShort
                )
                val candidateNeighbors = selectForwardNeighbors(
                    sourceId = sourceFullId,
                    previousHopId = prevHopFullId,
                    now = monoNow
                )
                for (neighbor in candidateNeighbors) {
                    if (sendToNeighbor(neighbor, forwardedWire, excludeEndpoint = frame.from)) {
                        forwardedTo.add(neighbor.deviceId)
                    }
                }
                if (forwardedTo.isNotEmpty()) {
                    forwardedVoice.incrementAndGet()
                }
            }
        }

        val decodedPacket = MeshPacket(
            type = type,
            sessionId = sessionId,
            sourceId = sourceFullId,
            sourceShortId = srcShort,
            sequence = seq,
            ttl = ttl,
            hopCount = hop,
            previousHopId = prevHopFullId,
            previousHopShortId = prevShort,
            audioFormat = fmt,
            epoch = epoch,
            payload = plain
        )

        when (type) {
            MeshPacketType.HELLO -> {
                val hello = decodedHello ?: return ReceiveOutcome.Dropped(ReceiveOutcome.DropReason.MALFORMED_HELLO)
                val changed = graphRepository.onHello(
                    sourceId = sourceFullId,
                    name = hello.name,
                    hopCount = hop,
                    endpoint = frame.from,
                    neighborIds = hello.neighborIds,
                    sequence = seq,
                    epoch = epoch,
                    onlineIdTag = hello.onlineIdTag,
                    supportedFormats = hello.supportedFormats
                )
                if (changed) {
                    routingTable.recompute(graphRepository.currentSnapshot(), monoNow)
                }
            }
            MeshPacketType.BYE -> {
                val directNeighbor = graphRepository.neighbor(sourceFullId)
                val heardDirectlyRecently = directNeighbor != null && (monoNow - directNeighbor.lastSeen) <= neighborTimeoutMsProvider()
                if (heardDirectlyRecently && hop > 0) {
                    // Ignored: cannot tear down an active direct neighbor with a relayed BYE
                } else {
                    sessionManager.remove(sourceFullId)
                    if (graphRepository.onBye(sourceFullId)) {
                        routingTable.recompute(graphRepository.currentSnapshot(), monoNow)
                    }
                }
            }
            MeshPacketType.VOICE -> {
                receivedVoice.incrementAndGet()
                sessionManager.touch(sourceFullId)
                onLocalVoicePacket(decodedPacket)
            }
            MeshPacketType.CONTROL -> {
                sessionManager.touch(sourceFullId)
                onLocalControlPacket(decodedPacket)
            }
        }

        // Relay forwarding for non-VOICE
        if (type != MeshPacketType.VOICE &&
            ttlPolicy.canForwardAfterReceive(ttl) &&
            ttlPolicy.tryConsumeForwardBudget(sourceFullId)
        ) {
            val forwardedWire = MeshPacketV4.rewriteMutableFieldsForForward(
                datagram = frame.data,
                newTtl = ttl - 1,
                newHop = hop + 1,
                selfShort = selfShort
            )
            val candidateNeighbors = selectForwardNeighbors(
                sourceId = sourceFullId,
                previousHopId = prevHopFullId,
                now = monoNow
            )
            for (neighbor in candidateNeighbors) {
                if (sendToNeighbor(neighbor, forwardedWire, excludeEndpoint = frame.from)) {
                    forwardedTo.add(neighbor.deviceId)
                }
            }
        }

        return ReceiveOutcome.Accepted(decodedPacket, forwardedTo)
    }

    private fun sendToNeighbor(
        neighbor: com.ridervoice.mesh.graph.DirectNeighbor,
        wire: ByteArray,
        excludeEndpoint: MeshEndpoint? = null
    ): Boolean {
        val targets = neighbor.endpoints.filter { it != excludeEndpoint }
        if (targets.isEmpty()) return false
        // Prefer primary healthy endpoint; only fail over to secondary endpoints if primary send returns false.
        val ordered = if (neighbor.endpoint != excludeEndpoint && neighbor.endpoint in targets) {
            listOf(neighbor.endpoint) + targets.filter { it != neighbor.endpoint }
        } else {
            targets
        }
        for (ep in ordered) {
            if (link.send(ep, wire)) {
                return true
            }
        }
        return false
    }

    private fun selectForwardNeighbors(
        sourceId: String,
        previousHopId: String,
        now: Long = monotonicClock()
    ): List<com.ridervoice.mesh.graph.DirectNeighbor> {
        val monoNow = now
        val view = graphRepository.forwardingView()
        val alreadyCovered: Set<String> =
            if (suppressRedundantRelays) view.coveredBy(sourceId, previousHopId, monoNow) else emptySet()
        val timeoutMs = neighborTimeoutMsProvider()
        return view.neighbors.filter { neighbor ->
            neighbor.deviceId != previousHopId &&
                neighbor.deviceId != sourceId &&
                neighbor.deviceId !in alreadyCovered &&
                (monoNow - neighbor.lastSeen) <= timeoutMs
        }
    }

    fun close() {
        payloadKey.fill(0)
        PayloadCrypto.clearKeyCache()
        shortIdDirectory.clear()
        replayWindow.clear()
        pinnedEpochs.clear()
        synchronized(relayedHelloLock) { relayedHelloOrigins.clear() }
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    fun isZeroized(): Boolean {
        return payloadKey.isNotEmpty() && payloadKey.all { it == 0.toByte() }
    }

    companion object {
        const val DIRECT_HELLO_KIND = 100

        fun plainSizeValid(audioFormat: Int, plainSize: Int): Boolean {
            return when (audioFormat) {
                AudioFormatId.PCM16_16K_MONO -> plainSize == MeshConfig.BYTES_PER_FRAME || plainSize == 1
                AudioFormatId.OPUS_16K_MONO_20MS -> plainSize in 1..MeshConfig.MAX_OPUS_PAYLOAD_BYTES
                else -> false
            }
        }
    }
}
