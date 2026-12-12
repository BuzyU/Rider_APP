package com.ridervoice.mesh.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.mesh.link.aware.AwareRuntimeContext
import com.ridervoice.mesh.link.aware.NoOpWifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.BleRuntimeContext
import com.ridervoice.mesh.link.ble.NoOpBleChainLinkController
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.EnableAudioResult
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSession
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Qualifier

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class MeshApplicationScope

@HiltViewModel
class OfflineMeshViewModel private constructor(
    val transport: OfflineMeshVoiceTransport,
    val arbiter: AudioOwnershipArbiter,
    val holder: OfflineSessionHolder,
    @MeshApplicationScope private val appScope: CoroutineScope,
    private val wifiAwareLinkController: WifiAwareLinkController,
    private val bleChainLinkController: BleChainLinkController,
    private val securePrefs: com.ridervoice.security.SecurePreferences?,
    @Suppress("UNUSED_PARAMETER") privateCtorMarker: Boolean
) : ViewModel() {

    @Inject
    constructor(
        transport: OfflineMeshVoiceTransport,
        arbiter: AudioOwnershipArbiter,
        holder: OfflineSessionHolder,
        @MeshApplicationScope appScope: CoroutineScope,
        wifiAwareLinkController: WifiAwareLinkController,
        bleChainLinkController: BleChainLinkController,
        securePrefs: com.ridervoice.security.SecurePreferences
    ) : this(
        transport = transport,
        arbiter = arbiter,
        holder = holder,
        appScope = appScope,
        wifiAwareLinkController = wifiAwareLinkController,
        bleChainLinkController = bleChainLinkController,
        securePrefs = securePrefs,
        privateCtorMarker = false
    )

    constructor(
        transport: OfflineMeshVoiceTransport,
        arbiter: AudioOwnershipArbiter,
        holder: OfflineSessionHolder,
        appScope: CoroutineScope,
        wifiAwareLinkController: WifiAwareLinkController = NoOpWifiAwareLinkController,
        bleChainLinkController: BleChainLinkController = NoOpBleChainLinkController
    ) : this(
        transport = transport,
        arbiter = arbiter,
        holder = holder,
        appScope = appScope,
        wifiAwareLinkController = wifiAwareLinkController,
        bleChainLinkController = bleChainLinkController,
        securePrefs = null,
        privateCtorMarker = false
    )

    private val _liveKitConflictError = MutableStateFlow(false)
    val liveKitConflictError: StateFlow<Boolean> = _liveKitConflictError.asStateFlow()

    private val _isDerivingKey = MutableStateFlow(false)
    val isDerivingKey: StateFlow<Boolean> = _isDerivingKey.asStateFlow()

    private val _sessionError = MutableStateFlow(false)
    val sessionError: StateFlow<Boolean> = _sessionError.asStateFlow()

    val activeSession: StateFlow<OfflineSession?> = holder.current
    val backupSession: StateFlow<OfflineSession?> = holder.backup
    val audioFailure: StateFlow<EnableAudioResult.Failure?> = transport.audioFailure

    init {
        holder.restoreBackupIfAllowed()
    }

    @Volatile private var startedStandaloneSession: Boolean = false

    fun isMicOwnedByLiveKit(): Boolean = arbiter.owner.value == AudioOwner.LIVEKIT

    fun createNewSession(onReady: (String) -> Unit) =
        createNewSession(saveAsBackup = false, onReady = onReady)

    fun createNewSession(saveAsBackup: Boolean, onReady: (String) -> Unit = {}) {
        if (_isDerivingKey.value) return
        viewModelScope.launch {
            _isDerivingKey.value = true
            _sessionError.value = false
            val now = System.currentTimeMillis()
            val (primary, backupCopy) = withContext(Dispatchers.Default) {
                val created = OfflineSession.create(now)
                val backup = if (saveAsBackup) {
                    OfflineSession.fromCode(created.pairingCode, now)
                } else {
                    null
                }
                created to backup
            }
            holder.setCurrent(primary)
            if (backupCopy != null) {
                holder.setBackup(backupCopy)
            }
            _isDerivingKey.value = false
            onReady(primary.pairingCode)
        }
    }

    fun saveCurrentGeneratedAsBackupAndFinish(onSaved: () -> Unit) {
        if (_isDerivingKey.value) return
        val current = holder.current.value ?: return
        val code = current.pairingCode
        if (code.isBlank()) return
        viewModelScope.launch {
            _isDerivingKey.value = true
            val backupCopy = withContext(Dispatchers.Default) {
                OfflineSession.fromCode(code, System.currentTimeMillis())
            }
            if (backupCopy != null) {
                holder.setBackup(backupCopy)
            }
            if (!startedStandaloneSession) {
                holder.clearCurrent()
            }
            _isDerivingKey.value = false
            onSaved()
        }
    }

    fun joinWithCode(rawCode: String, onReady: (String) -> Unit, onInvalid: () -> Unit) =
        joinWithCode(rawCode = rawCode, saveAsBackupOnly = false, onReady = onReady, onInvalid = onInvalid)

    fun joinWithCode(
        rawCode: String,
        saveAsBackupOnly: Boolean,
        onReady: (String) -> Unit,
        onInvalid: () -> Unit
    ) {
        if (_isDerivingKey.value) return
        viewModelScope.launch {
            _isDerivingKey.value = true
            _sessionError.value = false
            val session = withContext(Dispatchers.Default) {
                OfflineSession.fromCode(rawCode, System.currentTimeMillis())
            }
            _isDerivingKey.value = false
            if (session == null) {
                _sessionError.value = true
                onInvalid()
                return@launch
            }
            if (saveAsBackupOnly) {
                holder.setBackup(session)
            } else {
                holder.setCurrent(session)
            }
            onReady(session.pairingCode)
        }
    }

    fun clearSavedBackup() {
        holder.clearBackup()
    }

    fun clearSessionError() {
        _sessionError.value = false
    }


    suspend fun startSession(session: OfflineSession) {
        if (isMicOwnedByLiveKit()) {
            _liveKitConflictError.value = true
            return
        }
        _liveKitConflictError.value = false
        startedStandaloneSession = true
        com.ridervoice.mesh.OfflineMeshGate.setStandaloneSessionActive(true)
        securePrefs?.let { prefs ->
            val sensitivity = when (prefs.getString("settings_vox_sensitivity", "Medium")) {
                "Low" -> 0.2f
                "High" -> 0.8f
                else -> 0.5f
            }
            val openMic = prefs.getBoolean("settings_open_mic", true)
            transport.micController.setSensitivity(sensitivity)
            transport.micController.setVoxEnabled(openMic)
        }
        holder.setCurrent(session)
        transport.start(VoiceSession.Offline(session))
        val localId = transport.currentIdentity.deviceId.takeIf { it.isNotBlank() } ?: session.sessionId.take(8)
        wifiAwareLinkController.ensureActive(
            session = session,
            runtimeContext = AwareRuntimeContext(
                localMemberId = localId,
                meshParticipants = listOf(localId),
                plannedChain = emptyList(),
                isLiveOfflineVoice = true,
                expectUdpTraffic = true
            )
        )
        bleChainLinkController.ensureActive(
            session = session,
            runtimeContext = BleRuntimeContext(
                localMemberId = localId,
                meshParticipants = listOf(localId),
                plannedChain = emptyList(),
                isWifiAwareSupported = wifiAwareLinkController.isAwareAvailable.value,
                activeAwarePeerTags = wifiAwareLinkController.activePeerMemberTags.value,
                isLiveOfflineVoice = true
            )
        )
    }

    fun stopSession() {
        startedStandaloneSession = false
        com.ridervoice.mesh.OfflineMeshGate.setStandaloneSessionActive(false)
        holder.clearCurrent()
        wifiAwareLinkController.stop()
        bleChainLinkController.stop()
        appScope.launch {
            transport.stop()
            transport.setDeafened(false)
            arbiter.release(AudioOwner.OFFLINE_MESH)
        }
    }

    fun leave() {
        startedStandaloneSession = false
        com.ridervoice.mesh.OfflineMeshGate.setStandaloneSessionActive(false)
        holder.clearCurrent()
        wifiAwareLinkController.stop()
        bleChainLinkController.stop()
        appScope.launch {
            transport.stop()
            transport.setDeafened(false)
            arbiter.release(AudioOwner.OFFLINE_MESH)
        }
    }

    fun clearConflictError() {
        _liveKitConflictError.value = false
    }

    override fun onCleared() {
        super.onCleared()
        if (startedStandaloneSession || (holder.current.value != null && !isMicOwnedByLiveKit())) {
            stopSession()
        }
    }
}
