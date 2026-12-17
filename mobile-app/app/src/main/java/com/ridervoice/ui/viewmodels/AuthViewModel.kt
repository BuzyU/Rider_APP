package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.network.ApiService
import com.ridervoice.models.ProfileRequest
import com.ridervoice.security.AuthRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class AuthViewModel internal constructor(
    private val authRepository: AuthRepository,
    private val apiService: ApiService,
    private val securePrefs: com.ridervoice.security.SecurePreferences,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository,
    private val liveKitManager: com.ridervoice.network.LiveKitManager,
    private val sessionHolder: com.ridervoice.mesh.session.OfflineSessionHolder,
    private val context: android.content.Context,
    private val rideDatabase: com.ridervoice.data.local.RideDatabase? = null,
    private val diagnosticsDatabase: com.ridervoice.diagnostics.data.DiagnosticsDatabase? = null,
    private val convoyStateStore: com.ridervoice.mesh.convoy.EncryptedConvoyStateStore? = null,
    private val squadRepository: com.ridervoice.data.repository.SquadRepository? = null,
    private val locationService: com.ridervoice.services.LocationService? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    @Inject
    constructor(
        authRepository: AuthRepository,
        apiService: ApiService,
        securePrefs: com.ridervoice.security.SecurePreferences,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository,
        liveKitManager: com.ridervoice.network.LiveKitManager,
        sessionHolder: com.ridervoice.mesh.session.OfflineSessionHolder,
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
        rideDatabase: com.ridervoice.data.local.RideDatabase,
        diagnosticsDatabase: com.ridervoice.diagnostics.data.DiagnosticsDatabase,
        convoyStateStore: com.ridervoice.mesh.convoy.EncryptedConvoyStateStore,
        squadRepository: com.ridervoice.data.repository.SquadRepository,
        locationService: com.ridervoice.services.LocationService
    ) : this(
        authRepository = authRepository,
        apiService = apiService,
        securePrefs = securePrefs,
        activeRideRepository = activeRideRepository,
        liveKitManager = liveKitManager,
        sessionHolder = sessionHolder,
        context = context,
        rideDatabase = rideDatabase,
        diagnosticsDatabase = diagnosticsDatabase,
        convoyStateStore = convoyStateStore,
        squadRepository = squadRepository,
        locationService = locationService,
        ioDispatcher = Dispatchers.IO
    )

    companion object {
        // Application-lifetime teardown scope so navigating away / clearing AuthViewModel
        // mid-sign-out never aborts backend leaveLobby, DB wipes, or Firebase signOut.
        private val appTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    private val _requiresReauthForDelete = MutableStateFlow(false)
    val requiresReauthForDelete: StateFlow<Boolean> = _requiresReauthForDelete.asStateFlow()

    fun dismissReauthPrompt() {
        _requiresReauthForDelete.value = false
    }

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _loginSuccess = MutableStateFlow(false)
    val loginSuccess: StateFlow<Boolean> = _loginSuccess.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _otpSent = MutableStateFlow(false)
    val otpSent: StateFlow<Boolean> = _otpSent.asStateFlow()

    private val _wrongPasswordCount = MutableStateFlow(0)
    val wrongPasswordCount: StateFlow<Int> = _wrongPasswordCount.asStateFlow()

    private val _resetEmailSent = MutableStateFlow(false)
    val resetEmailSent: StateFlow<Boolean> = _resetEmailSent.asStateFlow()

    private var _verificationId: String? = null

    internal suspend fun ensureProfile(customHandle: String? = null): String? {
        val user = runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser }.getOrNull()
        val uid = user?.uid ?: "local"
        val cleanHandle = customHandle?.trim()?.takeIf { it.isNotBlank() }
        if (user == null && cleanHandle == null) return null
        return try {
            if (user != null) {
                com.ridervoice.services.FcmTokenManager.registerCurrentToken(apiService)
            }
            val existing = apiService.getMyProfile()
            if (existing.isSuccessful && existing.body()?.handle != null && cleanHandle == null) return null

            val baseHandle = cleanHandle ?: ("rider" + uid.takeLast(6).lowercase())
            val resolvedName = user?.displayName?.takeIf { it.isNotBlank() }
                ?: if (user?.isAnonymous == true || user?.email?.endsWith("@guest.ridervoice.local") == true) "Guest Rider"
                else (user?.email?.substringBefore("@") ?: cleanHandle ?: "Rider")

            val res = apiService.upsertProfile(
                ProfileRequest(
                    handle = baseHandle,
                    displayName = resolvedName
                )
            )
            if (!res.isSuccessful) {
                if (res.code() == 409) {
                    if (cleanHandle != null) {
                        return "Handle '@$cleanHandle' is already taken. Please choose another callsign."
                    }
                    val fallbackHandle = "rider" + (100000..999999).random()
                    apiService.upsertProfile(
                        ProfileRequest(
                            handle = fallbackHandle,
                            displayName = resolvedName
                        )
                    )
                } else if (cleanHandle != null) {
                    return "Unable to save handle '@$cleanHandle' (HTTP ${res.code()}). Please try again."
                }
            }
            null
        } catch (e: Exception) {
            if (cleanHandle != null) {
                "Failed to save rider handle: ${e.localizedMessage ?: "network error"}"
            } else {
                null
            }
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun signInAnonymously() {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            val error = authRepository.signInAnonymously()
            if (error == null) {
                ensureProfile()
                _loginSuccess.value = true
            } else {
                _errorMessage.value = error
            }

            _isLoading.value = false
        }
    }

    private fun clearAdditionalLocalStores(wipeIdentity: Boolean) {
        val storeNames = mutableListOf(
            "mesh_runtime_prefs",
            "user_profile",
            "sos_outbox",
            "app_update_prefs"
        )
        if (wipeIdentity) {
            storeNames.add("mesh_identity_prefs")
        }
        storeNames.forEach { name ->
            runCatching {
                context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
            }
        }
    }

    private suspend fun tearDownActiveSessionAndLocalData(
        forceHostEnd: Boolean,
        onHostConfirmationRequired: (() -> Unit)?,
        wipeIdentity: Boolean,
        callDeleteAccountEndpoint: Boolean
    ): Boolean {
        val activeRide = activeRideRepository.state.value

        // 1. Host confirmation (D13)
        if (activeRide != null && activeRide.isHost && !forceHostEnd && onHostConfirmationRequired != null) {
            onHostConfirmationRequired.invoke()
            return false
        }

        // 2. Unregister FCM push token and leave / end active room via backend API before credential invalidation
        com.ridervoice.mesh.util.runCatchingCancellable {
            com.ridervoice.services.FcmTokenManager.unregisterCurrentToken(apiService)
        }.onFailure { e ->
            android.util.Log.w("AuthViewModel", "FCM token unregister skipped during teardown: ${e.message}")
        }
        if (activeRide != null) {
            com.ridervoice.mesh.util.runCatchingCancellable {
                if (activeRide.isHost) {
                    apiService.endRideForEveryone(activeRide.roomId)
                } else {
                    apiService.leaveLobby(activeRide.roomId)
                }
            }.onFailure { e ->
                android.util.Log.w("AuthViewModel", "Room leave/end skipped during teardown: ${e.message}")
            }
        }
        if (callDeleteAccountEndpoint) {
            com.ridervoice.mesh.util.runCatchingCancellable { apiService.deleteAccount() }
                .onFailure { e ->
                    android.util.Log.w("AuthViewModel", "Delete account API error: ${e.message}")
                }
        }

        // 3. Stop foreground services and location tracking
        runCatching {
            com.ridervoice.services.VoiceForegroundService.stop(context)
        }
        runCatching {
            com.ridervoice.services.MeshForegroundService.stop(context)
        }
        runCatching {
            locationService?.stopTracking()
        }

        // 4. Disconnect LiveKit
        com.ridervoice.mesh.util.runCatchingCancellable {
            liveKitManager.disconnect()
        }.onFailure { e ->
            android.util.Log.w("AuthViewModel", "LiveKit disconnect warning during teardown: ${e.message}")
        }

        // 5. Clear ActiveRideRepository (SIGNED_OUT)
        activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.SIGNED_OUT)

        // 6. Destroy per-room offline session, backup, and encrypted convoy state
        sessionHolder.clearAll()
        runCatching { convoyStateStore?.clear() }
        runCatching { squadRepository?.clearCache() }

        // 7. Wipe local Room databases & encrypted/mesh/profile/outbox/update prefs
        if (rideDatabase != null || diagnosticsDatabase != null) {
            withContext(NonCancellable + ioDispatcher) {
                runCatching { rideDatabase?.clearAllTables() }
                runCatching { diagnosticsDatabase?.clearAllTables() }
            }
        }
        com.ridervoice.models.RideSession.clear()
        com.ridervoice.di.AppModule.AuthTokenCache.clear()
        securePrefs.clearActiveRide()
        securePrefs.clear()
        clearAdditionalLocalStores(wipeIdentity = wipeIdentity)
        return true
    }

    fun signOut(
        forceHostEnd: Boolean = false,
        onHostConfirmationRequired: (() -> Unit)? = null,
        onSignOutComplete: (() -> Unit)? = null
    ) {
        appTeardownScope.launch {
            withContext(NonCancellable) {
                _isLoading.value = true
                val proceeded = tearDownActiveSessionAndLocalData(
                    forceHostEnd = forceHostEnd,
                    onHostConfirmationRequired = onHostConfirmationRequired,
                    wipeIdentity = false,
                    callDeleteAccountEndpoint = false
                )
                if (!proceeded) {
                    _isLoading.value = false
                    return@withContext
                }

                // 8. authRepository.signOut() LAST
                authRepository.signOut()

                // UI state reset
                _loginSuccess.value = false
                _otpSent.value = false
                _verificationId = null
                _wrongPasswordCount.value = 0
                _resetEmailSent.value = false
                _isLoading.value = false
                onSignOutComplete?.invoke()
            }
        }
    }

    fun deleteAccount(
        forceHostEnd: Boolean = false,
        reauthPassword: String? = null,
        onHostConfirmationRequired: (() -> Unit)? = null,
        onReauthRequired: (() -> Unit)? = null,
        onDeleteComplete: (() -> Unit)? = null
    ) {
        appTeardownScope.launch {
            withContext(NonCancellable) {
                _isLoading.value = true
                _errorMessage.value = null

                // WP-26: Verify Firebase recent login / re-auth BEFORE deleting backend user records
                when (val eligibility = authRepository.verifyDeleteEligibility(reauthPassword)) {
                    is AuthRepository.DeleteAccountResult.RequiresRecentLogin -> {
                        _isLoading.value = false
                        _requiresReauthForDelete.value = true
                        _errorMessage.value = "Please enter your password to confirm account deletion."
                        onReauthRequired?.invoke()
                        return@withContext
                    }
                    is AuthRepository.DeleteAccountResult.Failure -> {
                        _isLoading.value = false
                        _errorMessage.value = eligibility.message
                        return@withContext
                    }
                    is AuthRepository.DeleteAccountResult.Success -> {
                        _requiresReauthForDelete.value = false
                    }
                }

                val proceeded = tearDownActiveSessionAndLocalData(
                    forceHostEnd = forceHostEnd,
                    onHostConfirmationRequired = onHostConfirmationRequired,
                    wipeIdentity = true,
                    callDeleteAccountEndpoint = true
                )
                if (!proceeded) {
                    _isLoading.value = false
                    return@withContext
                }

                when (val deleteRes = authRepository.deleteFirebaseAccount()) {
                    is AuthRepository.DeleteAccountResult.Success -> {
                        _loginSuccess.value = false
                        _otpSent.value = false
                        _verificationId = null
                        _wrongPasswordCount.value = 0
                        _resetEmailSent.value = false
                        _isLoading.value = false
                        onDeleteComplete?.invoke()
                    }
                    is AuthRepository.DeleteAccountResult.RequiresRecentLogin -> {
                        _isLoading.value = false
                        _requiresReauthForDelete.value = true
                        _errorMessage.value = "Recent sign-in required. Please sign in again to finish deleting your account."
                        onReauthRequired?.invoke()
                    }
                    is AuthRepository.DeleteAccountResult.Failure -> {
                        _isLoading.value = false
                        _errorMessage.value = deleteRes.message
                    }
                }
            }
        }
    }

    fun handleGoogleIdToken(idToken: String) {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            val success = authRepository.signInWithGoogle(idToken)
            if (success) {
                ensureProfile()
                _loginSuccess.value = true
            } else {
                _errorMessage.value = "Google sign-in failed."
            }
            _isLoading.value = false
        }
    }

    fun signInWithEmail(email: String, password: String) {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            val error = authRepository.signInWithEmail(email, password)
            if (error == null) {
                _wrongPasswordCount.value = 0
                ensureProfile()
                _loginSuccess.value = true
            } else {

                if (error.contains("Wrong password", ignoreCase = true) ||
                    error.contains("password", ignoreCase = true)
                ) {
                    _wrongPasswordCount.value += 1
                }
                _errorMessage.value = error
            }
            _isLoading.value = false
        }
    }

    fun createAccountWithEmail(email: String, password: String, handle: String? = null) {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            val currentEmail = runCatching {
                com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.email
            }.getOrNull()
            val error = if (!currentEmail.isNullOrBlank() && currentEmail.equals(email.trim(), ignoreCase = true)) {
                null
            } else {
                authRepository.createAccountWithEmail(email, password)
            }
            if (error == null) {
                val profileError = ensureProfile(handle)
                if (profileError != null) {
                    _errorMessage.value = profileError
                } else {
                    _loginSuccess.value = true
                }
            } else {
                _errorMessage.value = error
            }
            _isLoading.value = false
        }
    }

    fun sendPasswordReset(email: String) {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            val error = authRepository.sendPasswordResetEmail(email)
            if (error == null) {
                _resetEmailSent.value = true
            } else {
                _errorMessage.value = error
            }
            _isLoading.value = false
        }
    }

    fun clearResetEmailSent() {
        _resetEmailSent.value = false
    }

    fun onOtpSent(verificationId: String) {
        _verificationId = verificationId
        _otpSent.value = true
        _isLoading.value = false
    }

    fun handlePhoneCredential(credential: com.google.firebase.auth.PhoneAuthCredential) {
        viewModelScope.launch {
            _isLoading.value = true
            val success = authRepository.signInWithPhoneAuthCredential(credential)
            if (success) {
                ensureProfile()
                _loginSuccess.value = true
            } else {
                _errorMessage.value = "Invalid OTP or sign-in failed."
                _isLoading.value = false
            }
        }
    }

    fun setLoading(loading: Boolean) {
        _isLoading.value = loading
    }

    fun getVerificationId(): String? = _verificationId
}
