package com.ridervoice.mesh.offline

import com.ridervoice.mesh.session.OfflineSessionHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.NetworkInterface

interface DeviceCapabilityChecker {
    fun hasMeshNetworkingCapability(): Boolean
    fun hasWifiAwareCapability(): Boolean = false
    fun hasBleChainCapability(): Boolean = hasMeshNetworkingCapability()
}

interface PermissionChecker {
    fun hasRecordAudioPermission(): Boolean
    fun hasWifiAwarePermissions(): Boolean = true
    fun hasBleChainPermissions(): Boolean = true
}

interface BatteryOptimizationChecker {
    fun isIgnoringBatteryOptimizations(): Boolean
}

interface TransportReadinessChecker {
    fun canBindMeshTransport(): Boolean
}

class DefaultDeviceCapabilityChecker(
    private val sdkInt: Int = android.os.Build.VERSION.SDK_INT,
    private val hasWifiAwareFeature: () -> Boolean = { false },
    private val hasBleChainFeature: () -> Boolean = { true }
) : DeviceCapabilityChecker {
    override fun hasMeshNetworkingCapability(): Boolean {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            interfaces != null && interfaces.hasMoreElements()
        } catch (_: Exception) {
            false
        }
    }

    override fun hasWifiAwareCapability(): Boolean =
        hasMeshNetworkingCapability() &&
            (sdkInt == 0 || sdkInt >= android.os.Build.VERSION_CODES.Q) &&
            hasWifiAwareFeature()

    override fun hasBleChainCapability(): Boolean =
        (sdkInt == 0 || sdkInt >= android.os.Build.VERSION_CODES.Q) &&
            hasBleChainFeature()
}

class DefaultPermissionChecker(
    private val checkAudio: () -> Boolean = { true },
    private val checkWifiAware: () -> Boolean = { true },
    private val checkBleChain: () -> Boolean = { true }
) : PermissionChecker {
    override fun hasRecordAudioPermission(): Boolean = checkAudio()
    override fun hasWifiAwarePermissions(): Boolean = checkWifiAware()
    override fun hasBleChainPermissions(): Boolean = checkBleChain()
}

class DefaultBatteryOptimizationChecker(private val isIgnoring: () -> Boolean = { true }) : BatteryOptimizationChecker {
    override fun isIgnoringBatteryOptimizations(): Boolean = isIgnoring()
}

class DefaultTransportReadinessChecker : TransportReadinessChecker {
    override fun canBindMeshTransport(): Boolean {
        return try {
            val socket = DatagramSocket(0)
            val bound = socket.isBound
            socket.close()
            bound
        } catch (_: Exception) {
            false
        }
    }
}

class OfflineConfigCoordinator(
    private val sessionHolder: OfflineSessionHolder = OfflineSessionHolder(),
    private val deviceCapabilityChecker: DeviceCapabilityChecker = DefaultDeviceCapabilityChecker(),
    private val permissionChecker: PermissionChecker = DefaultPermissionChecker(),
    private val batteryOptimizationChecker: BatteryOptimizationChecker = DefaultBatteryOptimizationChecker(),
    private val transportReadinessChecker: TransportReadinessChecker = DefaultTransportReadinessChecker(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val STEP_TIMEOUT_MS = 20_000L
        const val OVERALL_TIMEOUT_MS = 90_000L
    }

    private val _state = MutableStateFlow(OfflineConfigState())
    val state: StateFlow<OfflineConfigState> = _state.asStateFlow()

    private var executionJob: Job? = null
    private var configStartTimeMs: Long = 0L

    fun startConfig(
        scope: CoroutineScope,
        backupCode: String?,
        isHostMeshEnabled: Boolean = true,
        isOptedOut: Boolean = false
    ) {
        if (!isHostMeshEnabled) {
            executionJob?.cancel()
            _state.value = OfflineConfigState(
                status = OfflineConfigStatus.OPTED_OUT,
                optOut = true,
                linkLevel = RiderLinkLevel.INELIGIBLE
            )
            return
        }

        if (isOptedOut) {
            optOut()
            return
        }

        executionJob?.cancel()
        executionJob = scope.launch(dispatcher) {
            runConfigurationSequence(backupCode)
        }
    }

    private suspend fun runConfigurationSequence(backupCode: String?) {
        configStartTimeMs = clock()
        val currentSteps = _state.value.stepResults.toMutableMap()

        _state.value = _state.value.copy(
            status = OfflineConfigStatus.CHECKING,
            optOut = false,
            failureReason = null
        )

        // Step 1: DEVICE_CAPABILITY
        val hasAwareCap = deviceCapabilityChecker.hasWifiAwareCapability()
        val hasBleCap = deviceCapabilityChecker.hasBleChainCapability()
        var step1LinkLevel = linkLevelFor(hasAwareCap, hasBleCap)
        val capResult = executeWithStepTimeout(OfflineConfigStep.DEVICE_CAPABILITY) {
            if (!deviceCapabilityChecker.hasMeshNetworkingCapability()) {
                step1LinkLevel = RiderLinkLevel.INELIGIBLE
                StepResult(OfflineConfigStep.DEVICE_CAPABILITY, StepState.FAILED, "OFFLINE BACKUP UNAVAILABLE ON THIS DEVICE")
            } else if (!hasAwareCap && !hasBleCap) {
                step1LinkLevel = RiderLinkLevel.INELIGIBLE
                StepResult(
                    OfflineConfigStep.DEVICE_CAPABILITY,
                    StepState.FAILED,
                    "AUTOMATIC CHAIN LINK REQUIRES ANDROID 10+ WITH WI-FI AWARE OR BLE L2CAP"
                )
            } else {
                StepResult(OfflineConfigStep.DEVICE_CAPABILITY, StepState.PASSED)
            }
        }
        currentSteps[OfflineConfigStep.DEVICE_CAPABILITY] = capResult
        if (capResult.state == StepState.FAILED) {
            _state.value = _state.value.copy(
                status = OfflineConfigStatus.UNAVAILABLE_DEVICE,
                stepResults = currentSteps,
                failureReason = capResult.detail,
                linkLevel = step1LinkLevel,
                wifiAwareSupported = hasAwareCap,
                bleChainSupported = hasBleCap
            )
            return
        }
        _state.value = _state.value.copy(
            linkLevel = step1LinkLevel,
            wifiAwareSupported = hasAwareCap,
            bleChainSupported = hasBleCap
        )

        // Step 2: PERMISSIONS
        val hasAudio = permissionChecker.hasRecordAudioPermission()
        val hasAwarePerm = permissionChecker.hasWifiAwarePermissions()
        val hasBlePerm = permissionChecker.hasBleChainPermissions()
        val effectiveAware = hasAwareCap && hasAwarePerm
        val effectiveBle = hasBleCap && hasBlePerm
        val effectiveLinkLevel = linkLevelFor(effectiveAware, effectiveBle)
        val permResult = executeWithStepTimeout(OfflineConfigStep.PERMISSIONS) {
            when {
                !hasAudio -> StepResult(OfflineConfigStep.PERMISSIONS, StepState.FAILED, "RECORD_AUDIO permission required")
                !effectiveAware && !effectiveBle -> StepResult(
                    OfflineConfigStep.PERMISSIONS,
                    StepState.FAILED,
                    "NEARBY_WIFI_DEVICES and BLUETOOTH_SCAN / BLUETOOTH_CONNECT permissions required"
                )
                else -> StepResult(OfflineConfigStep.PERMISSIONS, StepState.PASSED)
            }
        }
        currentSteps[OfflineConfigStep.PERMISSIONS] = permResult
        if (permResult.state == StepState.FAILED) {
            _state.value = _state.value.copy(
                status = OfflineConfigStatus.NEEDS_PERMISSION,
                stepResults = currentSteps,
                failureReason = permResult.detail,
                linkLevel = RiderLinkLevel.INELIGIBLE
            )
            return
        }
        step1LinkLevel = effectiveLinkLevel

        // Step 3: BATTERY_OPTIMIZATION (non-fatal)
        val battResult = executeWithStepTimeout(OfflineConfigStep.BATTERY_OPTIMIZATION) {
            if (batteryOptimizationChecker.isIgnoringBatteryOptimizations()) {
                StepResult(OfflineConfigStep.BATTERY_OPTIMIZATION, StepState.PASSED)
            } else {
                StepResult(
                    OfflineConfigStep.BATTERY_OPTIMIZATION,
                    StepState.WARNING,
                    "Battery optimizations active (non-fatal)"
                )
            }
        }
        currentSteps[OfflineConfigStep.BATTERY_OPTIMIZATION] = battResult

        // Step 4: CREDENTIALS (backup code check and session provision)
        val normalizedBackupCode = backupCode?.let { com.ridervoice.mesh.session.OfflineSession.normalize(it) }
        if (normalizedBackupCode == null) {
            currentSteps[OfflineConfigStep.CREDENTIALS] = StepResult(
                OfflineConfigStep.CREDENTIALS,
                StepState.CHECKING,
                "Waiting for offline backup code from server"
            )
            _state.value = _state.value.copy(
                status = OfflineConfigStatus.PROVISIONING,
                stepResults = currentSteps
            )
            return
        }

        val credResult = executeWithStepTimeout(OfflineConfigStep.CREDENTIALS) {
            val provisioned = sessionHolder.provisionFromBackupCode(normalizedBackupCode)
            val session = sessionHolder.getBackup()
            if (provisioned && session != null && !session.isExpired(clock())) {
                StepResult(OfflineConfigStep.CREDENTIALS, StepState.PASSED)
            } else {
                StepResult(OfflineConfigStep.CREDENTIALS, StepState.FAILED, "Failed to provision valid offline session from code")
            }
        }
        currentSteps[OfflineConfigStep.CREDENTIALS] = credResult
        if (credResult.state == StepState.FAILED) {
            _state.value = _state.value.copy(
                status = OfflineConfigStatus.FAILED,
                stepResults = currentSteps,
                failureReason = credResult.detail
            )
            return
        }

        // Step 5: TRANSPORT_READY
        val transResult = executeWithStepTimeout(OfflineConfigStep.TRANSPORT_READY) {
            if (transportReadinessChecker.canBindMeshTransport()) {
                StepResult(
                    OfflineConfigStep.TRANSPORT_READY,
                    StepState.PASSED
                )
            } else {
                StepResult(
                    OfflineConfigStep.TRANSPORT_READY,
                    StepState.FAILED,
                    "Unable to bind local chain mesh transport"
                )
            }
        }
        currentSteps[OfflineConfigStep.TRANSPORT_READY] = transResult
        if (transResult.state == StepState.FAILED) {
            _state.value = _state.value.copy(
                status = OfflineConfigStatus.FAILED,
                stepResults = currentSteps,
                failureReason = transResult.detail
            )
            return
        }

        // Check overall timeout
        if ((clock() - configStartTimeMs) > OVERALL_TIMEOUT_MS) {
            _state.value = _state.value.copy(
                status = OfflineConfigStatus.TIMED_OUT,
                stepResults = currentSteps,
                failureReason = "Configuration exceeded 90s timeout"
            )
            return
        }

        // All steps verified!
        _state.value = _state.value.copy(
            status = OfflineConfigStatus.READY,
            stepResults = currentSteps,
            failureReason = null,
            linkLevel = step1LinkLevel,
            wifiAwareSupported = hasAwareCap,
            bleChainSupported = hasBleCap
        )
    }

    private fun linkLevelFor(aware: Boolean, ble: Boolean): RiderLinkLevel = when {
        aware && ble -> RiderLinkLevel.AUTO_AWARE_BLE_CHAIN
        aware -> RiderLinkLevel.AUTO_AWARE_CHAIN
        ble -> RiderLinkLevel.AUTO_BLE_CHAIN
        else -> RiderLinkLevel.INELIGIBLE
    }

    private suspend fun executeWithStepTimeout(
        step: OfflineConfigStep,
        block: suspend () -> StepResult
    ): StepResult {
        val result = withTimeoutOrNull(STEP_TIMEOUT_MS) {
            block()
        }
        return result ?: StepResult(step, StepState.FAILED, "Step timed out after 20s")
    }

    fun optOut() {
        executionJob?.cancel()
        _state.value = _state.value.copy(
            status = OfflineConfigStatus.OPTED_OUT,
            optOut = true,
            failureReason = null,
            linkLevel = RiderLinkLevel.INELIGIBLE
        )
    }

    fun optIn(scope: CoroutineScope, backupCode: String?) {
        _state.value = _state.value.copy(
            status = OfflineConfigStatus.CHECKING,
            optOut = false,
            failureReason = null
        )
        startConfig(scope, backupCode, isHostMeshEnabled = true, isOptedOut = false)
    }

    fun retryStep(scope: CoroutineScope, step: OfflineConfigStep, backupCode: String?) {
        startConfig(scope, backupCode, isHostMeshEnabled = true, isOptedOut = false)
    }

    fun cancel() {
        executionJob?.cancel()
    }

    fun reset() {
        executionJob?.cancel()
        executionJob = null
        _state.value = OfflineConfigState()
    }

    fun restoreState(savedState: OfflineConfigState) {
        _state.value = savedState
    }
}
