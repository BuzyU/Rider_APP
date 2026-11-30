package com.ridervoice.mesh.switching

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.transport.MeshControl
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.network.ConnectionState
import com.ridervoice.utils.Constants
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stage 3 Health Signals Provider.
 *
 * Samples local connectivity signals:
 * - validated Internet capability (via NetworkObserver / ValidatedInternetSource)
 * - LiveKit connection state & reconnect attempts
 * - Active 1.5s HEAD health probe to backend (throttled to at most once per 5s on IO dispatcher)
 * - Mesh routing state (via MeshControl)
 *
 * Drives AutomaticSwitchStateMachine once per second while active.
 */
class LocalHealthSignalsProvider(
    private val liveKitConnectionState: StateFlow<ConnectionState>? = null,
    private val liveKitReconnectAttempts: () -> Int = { 0 },
    private val meshControl: MeshControl? = null,
    private val healthProbe: (suspend () -> Boolean)? = null,
    private val isInternetValidated: (() -> Boolean)? = null,
    private val clock: Clock = SystemClock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val validatedSource: ValidatedInternetSource? = null
) {
    private val probeDispatcher: CoroutineDispatcher = dispatcher
    private val watcherScope = CoroutineScope(SupervisorJob() + dispatcher)
    private var lastInterfaceChangeMs: Long = 0L
    private var watcherJob: kotlinx.coroutines.Job? = null

    fun startWatching() {
        if (watcherJob?.isActive == true) return
        watcherJob = watcherScope.launch {
            validatedSource?.validatedFlow?.collect {
                lastInterfaceChangeMs = clock.nowMs()
                lastProbeTimeMs = 0L
            }
        }
    }

    fun stopWatching() {
        watcherJob?.cancel()
        watcherJob = null
    }

    fun close() {
        stopWatching()
        watcherScope.cancel()
    }

    private val probeClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(MeshConfig.HEALTH_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(MeshConfig.HEALTH_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(MeshConfig.HEALTH_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    @Volatile private var lastProbeTimeMs: Long = 0L
    @Volatile private var lastProbeResult: Boolean = true
    @Volatile private var consecutiveProbeFailures: Int = 0
    @Volatile private var fastProbeMode: Boolean = false
    private val probeInFlight = AtomicBoolean(false)
    private var wasHealthyWhenLastSampled: Boolean = false

    fun setFastProbeMode(enabled: Boolean) {
        fastProbeMode = enabled
    }

    suspend fun sampleSignals(): LocalHealthSignals {
        val validatedInternet = isInternetValidated?.invoke() ?: false

        val lkState = liveKitConnectionState?.value ?: ConnectionState.DISCONNECTED
        val isLkConnected = lkState == ConnectionState.CONNECTED
        val isLkReconnecting = lkState == ConnectionState.RECONNECTING
        val reconnectAttempts = liveKitReconnectAttempts()

        val now = clock.nowMs()

        // Rule 5:
        // - Probe on probeDispatcher (Dispatchers.IO) only.
        // - Synchronously run the first unhealthy transition probe for deterministic detection.
        // - In fastProbeMode (ONLINE_SUSPECT / STARTING_OFFLINE), run follow-up probes asynchronously
        //   on watcherScope guarded by probeInFlight so 200ms ticks never stall behind blackholes.
        // - When OS validatedInternet && isLkConnected are both true, require >= 2 consecutive probe
        //   failures (re-probing in 600ms after the first miss) so a single slow /health ping never
        //   trips STALE_LIVEKIT_OVERRIDE_MS while LiveKit media is healthy.
        val probeOk: Boolean = if (validatedInternet && isLkConnected) {
            if (wasHealthyWhenLastSampled) {
                val intervalMs = if (consecutiveProbeFailures > 0) 600L else MeshConfig.HEALTHY_BACKGROUND_PROBE_INTERVAL_MS
                if (now - lastProbeTimeMs >= intervalMs &&
                    probeInFlight.compareAndSet(false, true)
                ) {
                    lastProbeTimeMs = now
                    watcherScope.launch {
                        try {
                            val ok = healthProbe?.invoke() ?: executeActiveProbe()
                            if (ok) {
                                consecutiveProbeFailures = 0
                                lastProbeResult = true
                            } else {
                                consecutiveProbeFailures += 1
                                lastProbeResult = consecutiveProbeFailures < 2
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            consecutiveProbeFailures += 1
                            lastProbeResult = consecutiveProbeFailures < 2
                        } finally {
                            probeInFlight.set(false)
                        }
                    }
                }
                lastProbeResult
            } else {
                wasHealthyWhenLastSampled = true
                consecutiveProbeFailures = 0
                lastProbeTimeMs = now
                lastProbeResult = true
                true
            }
        } else {
            if (wasHealthyWhenLastSampled) {
                wasHealthyWhenLastSampled = false
                consecutiveProbeFailures = 0
                lastProbeTimeMs = 0L
            }
            if (lastProbeTimeMs == 0L) {
                lastProbeTimeMs = now
                val result = withContext(probeDispatcher) {
                    healthProbe?.invoke() ?: executeActiveProbe()
                }
                lastProbeResult = result
                consecutiveProbeFailures = if (result) 0 else consecutiveProbeFailures + 1
                result
            } else if (fastProbeMode) {
                if (now - lastProbeTimeMs >= MeshConfig.FAST_PROBE_THROTTLE_MS &&
                    probeInFlight.compareAndSet(false, true)
                ) {
                    lastProbeTimeMs = now
                    watcherScope.launch {
                        try {
                            val ok = healthProbe?.invoke() ?: executeActiveProbe()
                            lastProbeResult = ok
                            consecutiveProbeFailures = if (ok) 0 else consecutiveProbeFailures + 1
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            lastProbeResult = false
                            consecutiveProbeFailures += 1
                        } finally {
                            probeInFlight.set(false)
                        }
                    }
                }
                lastProbeResult
            } else if (now - lastProbeTimeMs >= 5_000L) {
                lastProbeTimeMs = now
                val result = withContext(probeDispatcher) {
                    healthProbe?.invoke() ?: executeActiveProbe()
                }
                lastProbeResult = result
                consecutiveProbeFailures = if (result) 0 else consecutiveProbeFailures + 1
                result
            } else {
                lastProbeResult
            }
        }

        val validMeshRoute = meshControl?.hasValidRoute?.value ?: false
        val isMeshAlive = meshControl?.isLinkAlive?.value ?: true

        return LocalHealthSignals(
            isValidatedInternet = validatedInternet,
            isLiveKitConnected = isLkConnected,
            isLiveKitReconnecting = isLkReconnecting,
            liveKitReconnectAttempts = reconnectAttempts,
            isHealthProbeSuccessful = probeOk,
            hasValidMeshRoute = validMeshRoute,
            isMeshTransportAlive = isMeshAlive,
            offlineAvailable = true,
            lastInterfaceChangeMs = lastInterfaceChangeMs
        )
    }

    private fun executeActiveProbe(): Boolean = runCatching {
        val req = Request.Builder()
            .url(buildHealthUrl(Constants.BASE_URL))
            .head()
            .build()
        probeClient.newCall(req).execute().use { response ->
            response.isSuccessful
        }
    }.getOrDefault(false)

    companion object {
        fun buildHealthUrl(baseUrl: String = Constants.BASE_URL): String =
            baseUrl.trimEnd('/') + "/health"

        fun createMachine(
            coordinator: VoiceSessionCoordinator,
            config: AntiFlappingConfig = AntiFlappingConfig(),
            clock: Clock = SystemClock,
            onEmitTransitionDiagnostic: (from: AutoSwitchState, to: AutoSwitchState, reason: String) -> Unit = { _, _, _ -> },
            onProbeMesh: (suspend () -> Unit)? = null
        ): AutomaticSwitchStateMachine = AutomaticSwitchStateMachine(
            config = config,
            clock = clock,
            onHandoffToOffline = {
                coordinator.fallbackToMesh(requireValidRoute = !config.allowOfflineWithoutRoute)
            },
            onHandoffToOnline = { coordinator.recoverToLiveKit() },
            onEmitTransitionDiagnostic = onEmitTransitionDiagnostic,
            onProbeMesh = onProbeMesh
        )
    }
}
