package com.ridervoice.navigation

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.ridervoice.mesh.session.NoOpBackupSessionStore
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.models.ProfileRequest
import com.ridervoice.network.ApiService
import com.ridervoice.network.LiveKitManager
import com.ridervoice.permissions.LocationGateStatus
import com.ridervoice.permissions.MandatoryLocationGate
import com.ridervoice.security.AuthRepository
import com.ridervoice.security.SecurePreferences
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.ui.viewmodels.AuthViewModel
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class NavDeepLinkAndLocationWp31Test {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        DeepLinkHolder.consume()
        DeepLinkHolder.consumeNavRoute()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        DeepLinkHolder.consume()
        DeepLinkHolder.consumeNavRoute()
    }

    @Test
    fun androidManifest_narrowsHttpsDeepLinkHosts_noWildcardHost() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("mobile-app/app/src/main/AndroidManifest.xml")
        )
        val manifest = candidates.firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml must exist", manifest)
        val xml = manifest!!.readText()
        assertFalse("AndroidManifest must not use wildcard android:host=\"*\"", xml.contains("""android:host="*""""))
        assertTrue("AndroidManifest must declare RiderVoice HTTPS host", xml.contains("rider-app-sjxm.onrender.com"))
    }

    @Test
    fun coldStartDeepLink_onlyConsumedOnceAfterSplashOnHome() {
        DeepLinkHolder.set("tok_cold_start_42")

        // While on Splash, Login, or Register -> do NOT consume or navigate yet
        assertFalse(shouldConsumePendingDeepLink(DeepLinkHolder.pendingToken.value, Routes.SPLASH, hasUser = true))
        assertFalse(shouldConsumePendingDeepLink(DeepLinkHolder.pendingToken.value, Routes.LOGIN, hasUser = true))
        assertFalse(shouldConsumePendingDeepLink(DeepLinkHolder.pendingToken.value, Routes.REGISTER, hasUser = true))
        assertFalse(shouldConsumePendingDeepLink(DeepLinkHolder.pendingToken.value, Routes.HOME, hasUser = false))

        // Once Splash navigates to HOME with an authenticated user -> consume ONCE
        val navigated = mutableListOf(Routes.HOME)
        if (shouldConsumePendingDeepLink(DeepLinkHolder.pendingToken.value, navigated.last(), hasUser = true)) {
            val consumed = DeepLinkHolder.consume()
            if (!consumed.isNullOrBlank()) {
                navigated.add(Routes.joinViaTokenPath(consumed))
            }
        }

        // Second evaluation on JOIN_VIA_TOKEN must NOT push a duplicate entry
        if (shouldConsumePendingDeepLink(DeepLinkHolder.pendingToken.value, navigated.last(), hasUser = true)) {
            val consumed = DeepLinkHolder.consume()
            if (!consumed.isNullOrBlank()) {
                navigated.add(Routes.joinViaTokenPath(consumed))
            }
        }

        assertEquals(listOf(Routes.HOME, Routes.joinViaTokenPath("tok_cold_start_42")), navigated)
        assertEquals(null, DeepLinkHolder.pendingToken.value)
    }

    @Test
    fun deviceSetupPath_preservesJoinCallsignArgument() {
        val path = Routes.deviceSetupPath("Alpine%20Run", isHost = false, callsign = "GhostRider")
        assertTrue(path.contains("callsign=GhostRider"))
    }

    @Test
    fun register409HandleConflict_surfacesErrorAndBlocksLoginSuccess() = runTest(testDispatcher) {
        val mockAuthRepo = mockk<AuthRepository>(relaxed = true)
        val mockApi = mockk<ApiService>(relaxed = true)
        val mockPrefs = SecurePreferences(context = null)
        val mockLk = mockk<LiveKitManager>(relaxed = true)
        val context = ApplicationProvider.getApplicationContext<Context>()

        coEvery { mockAuthRepo.createAccountWithEmail("rider@example.com", "secret123") } returns null
        coEvery { mockApi.getMyProfile() } returns Response.error(
            404,
            """{"error":"Not found"}""".toResponseBody("application/json".toMediaType())
        )
        coEvery { mockApi.upsertProfile(match<ProfileRequest> { it.handle == "taken_handle" }) } returns Response.error(
            409,
            """{"error":"Handle already taken"}""".toResponseBody("application/json".toMediaType())
        )

        val vm = AuthViewModel(
            authRepository = mockAuthRepo,
            apiService = mockApi,
            securePrefs = mockPrefs,
            activeRideRepository = ActiveRideRepository(mockPrefs, mockApi),
            liveKitManager = mockLk,
            sessionHolder = OfflineSessionHolder(NoOpBackupSessionStore, kdfIterations = 1, dispatcher = Dispatchers.Unconfined),
            context = context,
            ioDispatcher = testDispatcher
        )

        vm.createAccountWithEmail("rider@example.com", "secret123", handle = "taken_handle")
        advanceUntilIdle()

        assertFalse("409 handle conflict must NOT mark loginSuccess", vm.loginSuccess.value)
        assertNotNull("409 handle conflict must surface error message", vm.errorMessage.value)
        assertTrue(vm.errorMessage.value!!.contains("taken_handle"))
    }

    @Test
    fun mandatoryLocationGate_rejectsCoarseOnlyPermission_requiresFineLocation() {
        assertEquals(
            LocationGateStatus.MISSING_PERMISSION,
            MandatoryLocationGate.evaluatePermissions(
                hasFineLocation = false,
                hasCoarseLocation = true,
                locationEnabled = true
            )
        )
        assertEquals(
            LocationGateStatus.READY,
            MandatoryLocationGate.evaluatePermissions(
                hasFineLocation = true,
                hasCoarseLocation = true,
                locationEnabled = true
            )
        )
    }

    @Test
    fun googlePlacesRouteService_doesNotCallNominatimOnIncrementalKeystrokes_andDebouncesExplicitSubmit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nominatimHits = AtomicInteger(0)
        var fakeClock = 10_000L

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                if (url.contains("nominatim.openstreetmap.org")) {
                    nominatimHits.incrementAndGet()
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""[{"place_id":1,"name":"Pune","display_name":"Pune, MH, India","lat":"18.52","lon":"73.85"}]""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val svc = GooglePlacesRouteService(
            context = context,
            injectedHttpClient = client,
            injectedApiKey = "",
            nowMs = { fakeClock },
            allowDeviceGeocoder = false
        )

        // Incremental keystroke autocomplete must NEVER hit public OSM Nominatim
        svc.autocompletePlaces("Pu")
        svc.autocompletePlaces("Pun")
        svc.autocompletePlaces("Pune")
        assertEquals("Incremental keystrokes must make zero Nominatim requests", 0, nominatimHits.get())

        // Explicit submit hits Nominatim once, and rapid repeat within 1.1s is debounced
        val firstSubmit = svc.searchPlacesOnSubmit("Pune")
        assertEquals(1, firstSubmit.size)
        assertEquals(1, nominatimHits.get())

        fakeClock += 300L
        val debouncedSubmit = svc.searchPlacesOnSubmit("Pune Station")
        assertTrue(debouncedSubmit.isEmpty())
        assertEquals("Nominatim submit within debounce window must be throttled", 1, nominatimHits.get())

        fakeClock += 1_200L
        val allowedSubmit = svc.searchPlacesOnSubmit("Lonavala")
        assertEquals(1, allowedSubmit.size)
        assertEquals(2, nominatimHits.get())
    }
}
