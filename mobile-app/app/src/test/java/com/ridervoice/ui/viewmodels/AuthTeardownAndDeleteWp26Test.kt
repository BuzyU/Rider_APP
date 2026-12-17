package com.ridervoice.ui.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import com.ridervoice.data.local.RideDatabase
import com.ridervoice.data.repository.SquadRepository
import com.ridervoice.diagnostics.data.DiagnosticsDatabase
import com.ridervoice.mesh.convoy.EncryptedConvoyStateStore
import com.ridervoice.mesh.session.NoOpBackupSessionStore
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.network.ApiService
import com.ridervoice.network.LiveKitManager
import com.ridervoice.security.AuthRepository
import com.ridervoice.security.SecurePreferences
import com.ridervoice.services.LocationService
import com.ridervoice.state.ActiveRideRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class AuthTeardownAndDeleteWp26Test {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun signOut_survivesViewModelScopeCancellation_andWipesAllLocalStoresBeforeCallback() = runTest(testDispatcher) {
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        val mockApi = mockk<ApiService>(relaxed = true)
        val mockPrefs = mockk<SecurePreferences>(relaxed = true)
        val mockLk = mockk<LiveKitManager>(relaxed = true)
        val mockCtx = mockk<Context>(relaxed = true)
        val mockRideDb = mockk<RideDatabase>(relaxed = true)
        val mockDiagDb = mockk<DiagnosticsDatabase>(relaxed = true)
        val mockConvoyStore = mockk<EncryptedConvoyStateStore>(relaxed = true)
        val mockSquadRepo = mockk<SquadRepository>(relaxed = true)
        val mockLocationSvc = mockk<LocationService>(relaxed = true)

        val gate = CompletableDeferred<Unit>()
        coEvery { mockApi.leaveLobby(any()) } coAnswers {
            gate.await()
            Response.success(Unit as Any)
        }

        val activeRideRepo = ActiveRideRepository(prefs = mockPrefs, api = mockApi).apply {
            enterLobby(roomId = "room-wp26", name = "Convoy 26", isHost = false)
        }
        val sessionHolder = OfflineSessionHolder(NoOpBackupSessionStore, kdfIterations = 1, dispatcher = Dispatchers.Unconfined)

        val vm = AuthViewModel(
            authRepository = mockAuthRepo,
            apiService = mockApi,
            securePrefs = mockPrefs,
            activeRideRepository = activeRideRepo,
            liveKitManager = mockLk,
            sessionHolder = sessionHolder,
            context = mockCtx,
            rideDatabase = mockRideDb,
            diagnosticsDatabase = mockDiagDb,
            convoyStateStore = mockConvoyStore,
            squadRepository = mockSquadRepo,
            locationService = mockLocationSvc,
            ioDispatcher = testDispatcher
        )

        var completed = false
        vm.signOut(onSignOutComplete = { completed = true })
        advanceUntilIdle()

        // Simulate NavGraph immediately clearing AuthViewModel (cancelling viewModelScope) mid-sign-out!
        val clearMethod = ViewModel::class.java.declaredMethods.firstOrNull { it.name.startsWith("clear") }
        clearMethod?.apply { isAccessible = true }?.invoke(vm)

        // Release backend leaveLobby after viewModelScope was cancelled
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue("onSignOutComplete must fire even after viewModelScope cancellation", completed)
        verify(exactly = 1) { mockRideDb.clearAllTables() }
        verify(exactly = 1) { mockDiagDb.clearAllTables() }
        verify(exactly = 1) { mockConvoyStore.clear() }
        verify(exactly = 1) { mockSquadRepo.clearCache() }
        verify(exactly = 1) { mockLocationSvc.stopTracking() }
        verify(exactly = 1) { mockAuthRepo.signOut() }
    }

    @Test
    fun deleteAccount_surfacesRequiresRecentLogin_withoutDeletingBackendUserFirst() = runTest(testDispatcher) {
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        val mockApi = mockk<ApiService>(relaxed = true)
        val mockPrefs = mockk<SecurePreferences>(relaxed = true)
        val mockLk = mockk<LiveKitManager>(relaxed = true)
        val mockCtx = mockk<Context>(relaxed = true)

        coEvery { mockAuthRepo.verifyDeleteEligibility(null) } returns AuthRepository.DeleteAccountResult.RequiresRecentLogin

        val activeRideRepo = ActiveRideRepository(prefs = mockPrefs, api = mockApi)
        val sessionHolder = OfflineSessionHolder(NoOpBackupSessionStore, kdfIterations = 1, dispatcher = Dispatchers.Unconfined)

        val vm = AuthViewModel(
            authRepository = mockAuthRepo,
            apiService = mockApi,
            securePrefs = mockPrefs,
            activeRideRepository = activeRideRepo,
            liveKitManager = mockLk,
            sessionHolder = sessionHolder,
            context = mockCtx,
            ioDispatcher = testDispatcher
        )

        var reauthPrompted = false
        var deleted = false
        vm.deleteAccount(
            onReauthRequired = { reauthPrompted = true },
            onDeleteComplete = { deleted = true }
        )
        advanceUntilIdle()

        assertTrue("RequiresRecentLogin must trigger re-auth prompt", reauthPrompted)
        assertTrue(vm.requiresReauthForDelete.value)
        assertTrue(!deleted)
        coVerify(exactly = 0) { mockApi.deleteAccount() }
        coVerify(exactly = 0) { mockAuthRepo.deleteFirebaseAccount() }
    }
}
