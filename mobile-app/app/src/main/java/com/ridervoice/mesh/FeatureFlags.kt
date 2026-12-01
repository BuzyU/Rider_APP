package com.ridervoice.mesh

import androidx.annotation.VisibleForTesting
import com.ridervoice.BuildConfig

/**
 * Feature switch for the offline mesh intercom.
 *
 * Driven by [BuildConfig.OFFLINE_MESH_BUILD_ENABLED] (defaults to true in debug and release builds
 * unless overridden with -PenableOfflineMeshInRelease=false), combined with an in-app emergency
 * kill switch [localKillSwitch] and an internal debug/test override [localOverride].
 *
 * In release builds, [localOverride] is ignored and the gate follows [BuildConfig.OFFLINE_MESH_BUILD_ENABLED] && ![localKillSwitch].
 *
 * While this evaluates to `false`, the offline subsystem must not open sockets, start discovery,
 * build a graph, create AudioRecord/AudioTrack, request offline permissions, or start foreground services.
 */
object FeatureFlags {
    /** Emergency in-app kill switch (not remote yet; in-app/diagnostic control). Defaults to false (offline mesh allowed when build permits). When true, kills offline mesh unconditionally. */
    @Volatile
    var localKillSwitch: Boolean = false

    /**
     * Local override for testing and debug diagnostics.
     * Internal and only respected in debug builds; release builds unconditionally ignore it.
     */
    @Volatile
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var localOverride: Boolean? = null

    val OFFLINE_MESH_ENABLED: Boolean
        get() {
            if (!BuildConfig.DEBUG) {
                return BuildConfig.OFFLINE_MESH_BUILD_ENABLED && !localKillSwitch
            }
            if (localKillSwitch) return false
            return localOverride ?: BuildConfig.OFFLINE_MESH_BUILD_ENABLED
        }

    // --- Iteration 1: Offline Voice Quality & Resilience Feature Flags ---

    /** Opus target bitrate (bps). 20_000 = Option A (default); 16_000 = Option B fallback if BLE saturates. */
    @Volatile
    var OFFLINE_OPUS_BITRATE_BPS: Int = MeshConfig.OPUS_BITRATE_BPS

    /** Pure-Java Concentus Opus complexity (0..10). Default 4 (~2.57x lower encode CPU than c=6+DTX). */
    @Volatile
    var OFFLINE_OPUS_COMPLEXITY: Int = MeshConfig.OPUS_COMPLEXITY

    /** Concentus internal DTX. Disabled by default so VOX gate owns silence suppression without mid-word un-priming. */
    @Volatile
    var OFFLINE_OPUS_DTX_ENABLED: Boolean = false

    /** Pure-logic jitter buffer pre-roll burst resilience & gap onset preservation (ships ON). */
    @Volatile
    var OFFLINE_JITTER_PREROLL_RESILIENCE_ENABLED: Boolean = true

    /** Pure-logic 24-bit sequence wrap-around handling in MultiSourceJitterBufferManager (ships ON). */
    @Volatile
    var OFFLINE_JITTER_24BIT_WRAP_ENABLED: Boolean = true

    /** Preserve other speakers' jitter buffers on format change instead of resetting all sources (ships ON). */
    @Volatile
    var OFFLINE_FORMAT_SWITCH_PRESERVE_OTHER_SOURCES: Boolean = true

    /** Dedicated single-thread URGENT_AUDIO executors for capture/playback to avoid Dispatchers.IO thread hopping (ships ON). */
    @Volatile
    var OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED: Boolean = true

    /** Hardware-dependent: use blocking AudioTrack.write() as playout clock on real hardware (ships OFF; flip after device test). */
    @Volatile
    var OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED: Boolean = false

    /** Hardware-dependent: fail over originated voice to secondary neighbor endpoint when primary send returns false (ships OFF; flip after device test). */
    @Volatile
    var OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED: Boolean = false

    /** Hardware-dependent: separate BLE control/HELLO priority queue from bounded voice queue (ships OFF; flip after device test). */
    @Volatile
    var OFFLINE_BLE_PRIORITY_QUEUE_ENABLED: Boolean = false

    /** Hardware-dependent: dynamically attach API 34 CONNECTED_DEVICE FGS type based on runtime permissions (ships OFF; flip after device test). */
    @Volatile
    var OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED: Boolean = false

    /** Debug-gated extended diagnostic counters and periodic encode/decode CPU telemetry logging. */
    @Volatile
    var OFFLINE_DIAGNOSTICS_COUNTERS_ENABLED: Boolean = BuildConfig.DEBUG

    // --- Iteration 2A: VOX & Feedback Prevention Feature Flags ---

    /**
     * Hardware-dependent: enables spectral speech-band ratio (300-3400 Hz vs <250 Hz rumble / >4 kHz wind)
     * and pitch-periodicity VAD gating in VoxDetector. Ships OFF until tuned against real helmet/wind recordings.
     */
    @Volatile
    var VOX_SPECTRAL_VAD_ENABLED: Boolean = false

    /** Pure-logic playback echo guard: raises VOX open threshold while remote audio is playing + 150 ms echo tail (ships ON). */
    @Volatile
    var VOX_PLAYBACK_FEEDBACK_GUARD_ENABLED: Boolean = true

    /**
     * Hardware-dependent: narrowband howling detector that auto-closes mic with cooldown if sustained
     * tonal feedback >= 600 ms is detected. Ships OFF until validated on real helmets/loudspeakers so
     * horns, chimes, or sustained vowels cannot silently mute a rider on the road.
     */
    @Volatile
    var VOX_HOWLING_AUTO_MUTE_ENABLED: Boolean = false

    /** Hardware-dependent: enables 200 ms offline PTT release hangover tail (ships OFF to preserve instant PTT cutoff contract; flip after device test). */
    @Volatile
    var OFFLINE_PTT_HANGOVER_ENABLED: Boolean = false

    /** Offline PTT release hangover duration (ms) when OFFLINE_PTT_HANGOVER_ENABLED is true. */
    @Volatile
    var OFFLINE_PTT_HANGOVER_MS: Long = 200L
}
