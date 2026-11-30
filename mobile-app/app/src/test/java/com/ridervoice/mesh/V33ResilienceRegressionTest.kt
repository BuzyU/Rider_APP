package com.ridervoice.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import com.ridervoice.audio.AudioDevice
import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.AudioSettingsApplier
import com.ridervoice.audio.HardwarePTTManager
import com.ridervoice.audio.RoutedDeviceInfo
import com.ridervoice.audio.RouterState
import com.ridervoice.audio.VoxEngine
import com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector
import com.ridervoice.mesh.audio.MultiSourceJitterBufferManager
import com.ridervoice.mesh.audio.SourceJitterBuffer
import com.ridervoice.mesh.audio.codec.OpusVoiceEncoder
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.ConvoyMember
import com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot
import com.ridervoice.mesh.convoy.ConvoyModeState
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.convoy.MemberRole
import com.ridervoice.mesh.identity.MeshIdentity
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.MeshLink
import com.ridervoice.mesh.link.MeshLinkState
import com.ridervoice.mesh.link.aware.AndroidWifiAwareLinkController
import com.ridervoice.mesh.link.aware.AwareChainLinkPlanner
import com.ridervoice.mesh.link.aware.AwareRuntimeContext
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.link.ble.AndroidBleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainStatus
import com.ridervoice.mesh.link.ble.BleRuntimeContext
import com.ridervoice.mesh.notification.AndroidMeshAudioCuePlayer
import com.ridervoice.mesh.notification.MeshStatusEvent
import com.ridervoice.mesh.notification.MeshStatusNotifier
import com.ridervoice.mesh.protocol.AudioFormatId
import com.ridervoice.mesh.session.HolderOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.switching.LocalHealthSignals
import com.ridervoice.mesh.switching.LocalHealthSignalsProvider
import com.ridervoice.mesh.switching.MeshAutoSwitchManager
import com.ridervoice.mesh.switching.MeshOfflineRoomEngineAdapter
import com.ridervoice.mesh.topology.MeshPositionBridge
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.LiveKitPort
import com.ridervoice.mesh.transport.LiveKitVoiceTransport
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.network.ApiService
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.network.NetworkHealth
import com.ridervoice.network.NetworkResilienceManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.services.LocationService
import com.ridervoice.services.RideRecorder
import com.ridervoice.services.ServiceWatchdog
import com.ridervoice.services.ThermalManager
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.state.RoomViewModel
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.Inet6Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class V33ResilienceRegressionTest {

    @get:Rule
    val perTestTimeout: Timeout = Timeout(10, TimeUnit.SECONDS)

    private class MemorySettings : MeshRuntimeSettings {
        private val _flow = MutableStateFlow(
            MeshSettingsSnapshot(
                offlineMeshEnabled = true,
                automaticFallbackEnabled = true,
                warmStandbyEnabled = true
            )
        )
        override val settingsFlow: StateFlow<MeshSettingsSnapshot> = _flow.asStateFlow()
        override val offlineMeshEnabled: Boolean = true
        override val automaticFallbackEnabled: Boolean = true
        override val warmStandbyEnabled: Boolean = true
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = HashMap<String, Any?>()
        private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

        private inner class Ed : SharedPreferences.Editor {
            private val updates = HashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor { updates[key] = value; return this }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { updates[key] = values; return this }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor { updates[key] = value; return this }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor { updates[key] = value; return this }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor { updates[key] = value; return this }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { updates[key] = value; return this }
            override fun remove(key: String): SharedPreferences.Editor { updates[key] = null; return this }
            override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in updates) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                for (l in listeners.toList()) {
                    updates.keys.forEach { l.onSharedPreferenceChanged(this@InMemorySharedPreferences, it) }
                }
            }
        }

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = data[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Ed()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.add(listener) }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.remove(listener) }
    }

    @After
    fun tearDown() {
        OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
        Dispatchers.resetMain()
    }

    @Test
    fun bleController_onStartFailureClearsCallbackAndFallsBackToSplitScanResponseOnDataTooLarge() = runTest(timeout = 5.seconds) {
        io.mockk.mockkConstructor(AdvertiseSettings.Builder::class)
        io.mockk.mockkConstructor(AdvertiseData.Builder::class)
        io.mockk.mockkConstructor(android.bluetooth.le.ScanFilter.Builder::class)
        io.mockk.mockkConstructor(android.bluetooth.le.ScanSettings.Builder::class)
        every { anyConstructed<AdvertiseSettings.Builder>().setAdvertiseMode(any()) } answers { self as AdvertiseSettings.Builder }
        every { anyConstructed<AdvertiseSettings.Builder>().setTxPowerLevel(any()) } answers { self as AdvertiseSettings.Builder }
        every { anyConstructed<AdvertiseSettings.Builder>().setConnectable(any()) } answers { self as AdvertiseSettings.Builder }
        every { anyConstructed<AdvertiseSettings.Builder>().build() } returns mockk(relaxed = true)
        every { anyConstructed<AdvertiseData.Builder>().setIncludeDeviceName(any()) } answers { self as AdvertiseData.Builder }
        every { anyConstructed<AdvertiseData.Builder>().setIncludeTxPowerLevel(any()) } answers { self as AdvertiseData.Builder }
        every { anyConstructed<AdvertiseData.Builder>().addServiceUuid(any()) } answers { self as AdvertiseData.Builder }
        every { anyConstructed<AdvertiseData.Builder>().addServiceData(any(), any()) } answers { self as AdvertiseData.Builder }
        every { anyConstructed<AdvertiseData.Builder>().addManufacturerData(any(), any()) } answers { self as AdvertiseData.Builder }
        every { anyConstructed<AdvertiseData.Builder>().build() } returns mockk(relaxed = true)
        every { anyConstructed<android.bluetooth.le.ScanFilter.Builder>().setServiceUuid(any()) } answers { self as android.bluetooth.le.ScanFilter.Builder }
        every { anyConstructed<android.bluetooth.le.ScanFilter.Builder>().setManufacturerData(any(), any(), any()) } answers { self as android.bluetooth.le.ScanFilter.Builder }
        every { anyConstructed<android.bluetooth.le.ScanFilter.Builder>().setManufacturerData(any(), any()) } answers { self as android.bluetooth.le.ScanFilter.Builder }
        every { anyConstructed<android.bluetooth.le.ScanFilter.Builder>().build() } returns mockk(relaxed = true)
        every { anyConstructed<android.bluetooth.le.ScanSettings.Builder>().setScanMode(any()) } answers { self as android.bluetooth.le.ScanSettings.Builder }
        every { anyConstructed<android.bluetooth.le.ScanSettings.Builder>().build() } returns mockk(relaxed = true)

        val advCallbacks = mutableListOf<AdvertiseCallback>()
        val advertiser = mockk<BluetoothLeAdvertiser>(relaxed = true) {
            every { startAdvertising(any(), any(), capture(advCallbacks)) } just Runs
            every { startAdvertising(any(), any(), any(), capture(advCallbacks)) } just Runs
        }
        val scanner = mockk<BluetoothLeScanner>(relaxed = true) {
            every { startScan(any<List<android.bluetooth.le.ScanFilter>>(), any(), any<ScanCallback>()) } just Runs
        }
        val serverSock = mockk<BluetoothServerSocket>(relaxed = true) {
            every { psm } returns 0x0085
            every { accept() } answers { throw java.io.IOException("stop") }
        }
        val adapter = mockk<BluetoothAdapter>(relaxed = true) {
            every { isEnabled } returns true
            every { bluetoothLeAdvertiser } returns advertiser
            every { bluetoothLeScanner } returns scanner
            every { listenUsingInsecureL2capChannel() } returns serverSock
        }
        val btMgr = mockk<BluetoothManager>(relaxed = true) {
            every { this@mockk.adapter } returns adapter
        }
        val pm = mockk<android.content.pm.PackageManager>(relaxed = true) {
            every { hasSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE) } returns true
        }
        val ctx = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { packageManager } returns pm
            every { getSystemService(Context.BLUETOOTH_SERVICE) } returns btMgr
            every { checkPermission(any(), any(), any()) } returns android.content.pm.PackageManager.PERMISSION_GRANTED
        }

        var now = 10_000L
        val controller = AndroidBleChainLinkController(
            context = ctx,
            gateOpen = { true },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            clock = { now },
            sdkInt = 34
        )
        try {
            val session = OfflineSession.create(now)
            val rctx = BleRuntimeContext(
                localMemberId = "rider-a",
                meshParticipants = listOf("rider-a", "rider-b"),
                plannedChain = listOf("rider-a", "rider-b"),
                isWifiAwareSupported = false
            )

            controller.ensureActive(session, rctx)
            assertEquals(1, advCallbacks.size)
            // Mode 0 fits full 16B advert inside primary ADV_IND via ManufacturerData (23B <= 31B)
            verify(exactly = 1) { advertiser.startAdvertising(any<AdvertiseSettings>(), any<AdvertiseData>(), any<AdvertiseCallback>()) }

            // Simulate OEM stack returning ADVERTISE_FAILED_DATA_TOO_LARGE
            advCallbacks.first().onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE)
            now += 600L

            // Second ensureActive MUST retry (callback cleared!) using 4-arg startAdvertising (scanResponse)
            controller.ensureActive(session, rctx)
            assertEquals(2, advCallbacks.size)
            verify(exactly = 1) { advertiser.startAdvertising(any<AdvertiseSettings>(), any<AdvertiseData>(), any<AdvertiseData>(), any<AdvertiseCallback>()) }
            verify(exactly = 2) { anyConstructed<AdvertiseData.Builder>().addManufacturerData(com.ridervoice.mesh.link.ble.BleChainProtocol.MANUFACTURER_ID, any()) }

            // Flipping transient isWifiAwareSupported while active must NOT rotate healthy BLE advertisement
            val countBeforeFlap = advCallbacks.size
            controller.ensureActive(session, rctx.copy(isWifiAwareSupported = true))
            controller.ensureActive(session, rctx.copy(isWifiAwareSupported = false))
            assertEquals("Healthy advertisement must not be restarted on transient Aware flag changes", countBeforeFlap, advCallbacks.size)
        } finally {
            controller.stop()
            io.mockk.unmockkConstructor(AdvertiseSettings.Builder::class)
            io.mockk.unmockkConstructor(AdvertiseData.Builder::class)
            io.mockk.unmockkConstructor(android.bluetooth.le.ScanFilter.Builder::class)
            io.mockk.unmockkConstructor(android.bluetooth.le.ScanSettings.Builder::class)
        }
    }

    @Test
    fun awareController_connectReqRetryWhileConnecting_resendsAckInsteadOfEvictingPendingChannel() = runTest(timeout = 5.seconds) {
        io.mockk.mockkConstructor(android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder::class)
        io.mockk.mockkConstructor(android.net.NetworkRequest.Builder::class)
        every { anyConstructed<android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder>().setPskPassphrase(any()) } answers {
            self as android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder
        }
        every { anyConstructed<android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder>().setPort(any()) } answers {
            self as android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder
        }
        every { anyConstructed<android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder>().setTransportProtocol(any()) } answers {
            self as android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder
        }
        every { anyConstructed<android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder>().build() } returns mockk(relaxed = true)
        every { anyConstructed<android.net.NetworkRequest.Builder>().addTransportType(any()) } answers {
            self as android.net.NetworkRequest.Builder
        }
        every { anyConstructed<android.net.NetworkRequest.Builder>().setNetworkSpecifier(any<android.net.NetworkSpecifier>()) } answers {
            self as android.net.NetworkRequest.Builder
        }
        every { anyConstructed<android.net.NetworkRequest.Builder>().build() } returns mockk(relaxed = true)

        val awareMgr = mockk<WifiAwareManager>(relaxed = true)
        val wifiMgr = mockk<WifiManager>(relaxed = true) {
            every { isWifiEnabled } returns true
        }
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val pm = mockk<android.content.pm.PackageManager>(relaxed = true) {
            every { hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_AWARE) } returns true
        }
        val ctx = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { packageManager } returns pm
            every { getSystemService(Context.WIFI_AWARE_SERVICE) } returns awareMgr
            every { getSystemService(Context.WIFI_SERVICE) } returns wifiMgr
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
            every { checkPermission(any(), any(), any()) } returns android.content.pm.PackageManager.PERMISSION_GRANTED
        }

        var now = 20_000L
        val controller = AndroidWifiAwareLinkController(
            context = ctx,
            gateOpen = { true },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            clock = { now },
            sdkInt = 34
        )
        try {
            val session = OfflineSession.create(now)
            val sessionUuid = ConvoyHash.stableSessionUuid(session.sessionId)
            val peerTag = ConvoyHash.computeProposerTag(sessionUuid, "rider-b")
            val peerHandle = mockk<PeerHandle>(relaxed = true)
            val pubSession = mockk<PublishDiscoverySession>(relaxed = true)

            val pubField = AndroidWifiAwareLinkController::class.java.getDeclaredField("publishSession").apply { isAccessible = true }
            val sessField = AndroidWifiAwareLinkController::class.java.getDeclaredField("activeSession").apply { isAccessible = true }
            val ctxField = AndroidWifiAwareLinkController::class.java.getDeclaredField("latestContext").apply { isAccessible = true }
            val chanMapField = AndroidWifiAwareLinkController::class.java.getDeclaredField("channelsByPeerId").apply { isAccessible = true }
            pubField.set(controller, pubSession)
            sessField.set(controller, session)
            val runtimeCtx = AwareRuntimeContext(
                localMemberId = "rider-a",
                meshParticipants = listOf("rider-a", "rider-b"),
                plannedChain = listOf("rider-a", "rider-b")
            )
            ctxField.set(controller, runtimeCtx)

            val acceptMethod = AndroidWifiAwareLinkController::class.java.getDeclaredMethod(
                "acceptIncomingNdp",
                OfflineSession::class.java,
                AwareRuntimeContext::class.java,
                String::class.java,
                ByteArray::class.java,
                PeerHandle::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }

            acceptMethod.invoke(controller, session, runtimeCtx, "rider-b", peerTag, peerHandle, 45100, 7)
            @Suppress("UNCHECKED_CAST")
            val channels = chanMapField.get(controller) as Map<String, Any>
            val firstChannel = channels["rider-b"]!!

            // Simulate 3.5s CONNECT_REQ retry with identical epoch=7 while still CONNECTING
            now += 3_600L
            acceptMethod.invoke(controller, session, runtimeCtx, "rider-b", peerTag, peerHandle, 45100, 7)
            val afterRetryChannel = channels["rider-b"]!!
            assertTrue("Duplicate ConnectReq in CONNECTING must reuse existing pending NDP channel instead of evicting", firstChannel === afterRetryChannel)
            verify(atLeast = 1) { pubSession.sendMessage(peerHandle, any(), any()) }

            // Verify scopeIpv6Address resolves using cachedScopeId when NetworkInterface lookup returns null
            val scopeMethod = AndroidWifiAwareLinkController::class.java.getDeclaredMethod(
                "scopeIpv6Address",
                Inet6Address::class.java,
                String::class.java,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val rawLinkLocal = InetAddress.getByAddress(
                byteArrayOf(0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
            ) as Inet6Address
            val scoped = scopeMethod.invoke(controller, rawLinkLocal, "nonexistent_aware_iface", 17) as Inet6Address
            assertEquals("Scoped fallback must preserve cached interface scopeId", 17, scoped.scopeId)
        } finally {
            controller.stop()
            io.mockk.unmockkConstructor(android.net.wifi.aware.WifiAwareNetworkSpecifier.Builder::class)
            io.mockk.unmockkConstructor(android.net.NetworkRequest.Builder::class)
        }
    }

    private fun newTestSecurePrefs(backing: InMemorySharedPreferences): SecurePreferences {
        return SecurePreferences(null).apply {
            val prefsField = SecurePreferences::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            prefsField.set(this, backing)
        }
    }

    @Test
    fun activeRideRepository_persistsAndRestoresConvoyMembershipSnapshotAcrossRestart() {
        val rawPrefs = InMemorySharedPreferences()
        val api = mockk<ApiService>(relaxed = true)
        val repo1 = ActiveRideRepository(prefs = newTestSecurePrefs(rawPrefs), api = api)

        val sessionId = ConvoyHash.stableSessionUuid("room-persist-1")
        val snapshot = ConvoyMembershipSnapshot.create(
            sessionId,
            listOf(
                ConvoyMember("uid-1", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("uid-2", MemberRole.MESH_PARTICIPANT)
            )
        )
        repo1.enterLobby(roomId = "room-persist-1", name = "Alpine Run", isHost = true)
        repo1.setConvoyMembershipSnapshot(snapshot)
        repo1.goLive()

        val repo2 = ActiveRideRepository(prefs = newTestSecurePrefs(rawPrefs), api = api)
        val restored = repo2.state.value
        assertNotNull(restored)
        assertEquals(ActiveRideRepository.Phase.LIVE, restored!!.phase)
        assertEquals(snapshot.members, restored.convoyMembershipSnapshot?.members)

        repo2.clear(ActiveRideRepository.ClearReason.LEFT)
        val repo3 = ActiveRideRepository(prefs = newTestSecurePrefs(rawPrefs), api = api)
        assertNull(repo3.state.value)
    }

    @Test
    fun meshAutoSwitchManager_lateMembershipSnapshotAndWifiOffAlertWithActiveBle() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings())
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)

        val api = mockk<ApiService>(relaxed = true)
        val rideRepo = ActiveRideRepository(prefs = null, api = api)
        val holder = OfflineSessionHolder(kdfIterations = 1)
        holder.provisionFromBackupCode("ABCDEFGH23456789")

        val lkPort = object : LiveKitPort {
            override val connectionState = MutableStateFlow(ConnectionState.CONNECTED)
            override val activeSpeaker = MutableStateFlow<String?>(null)
            override val participants = MutableStateFlow<List<com.ridervoice.models.Participant>>(emptyList())
            override val isUserMuted = MutableStateFlow(false)
            override val deafened = MutableStateFlow(false)
            override val isVoxRunning = false
            override suspend fun connect(url: String, roomId: String, tokenProvider: suspend () -> String, expectedLkRoomName: String?) {}
            override fun disconnect() {}
            override fun setUserMuted(muted: Boolean) {}
            override fun setDeafened(deafened: Boolean) {}
        }
        val arbiter = AudioOwnershipArbiter()
        val lkTransport = LiveKitVoiceTransport(
            liveKitPort = lkPort,
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            dispatcher = testDispatcher
        )
        val link = object : MeshLink {
            override val linkId = "mock"
            override val state = MutableStateFlow(MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints() = emptySet<MeshEndpoint>()
            override fun send(endpoint: MeshEndpoint, payload: ByteArray) = true
        }
        val meshTransport = OfflineMeshVoiceTransport(
            identityProvider = { MeshIdentity("11111111-0000-4000-8000-000000000001", "Host") },
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            linkFactory = { link },
            dispatcher = testDispatcher
        )
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = lkTransport,
            meshTransport = meshTransport,
            audioOwnershipArbiter = arbiter,
            secretProvider = HolderOfflineSecretProvider(holder),
            dispatcher = testDispatcher
        )
        val health = mockk<LocalHealthSignalsProvider>(relaxed = true) {
            io.mockk.coEvery { sampleSignals() } returns LocalHealthSignals(
                isValidatedInternet = true,
                isLiveKitConnected = true,
                isLiveKitReconnecting = false,
                liveKitReconnectAttempts = 0,
                isHealthProbeSuccessful = true,
                hasValidMeshRoute = true,
                isMeshTransportAlive = true,
                offlineAvailable = true
            )
        }
        val lkMgr = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.CONNECTED)
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeaker } returns MutableStateFlow(null)
        }
        val awareStatusFlow = MutableStateFlow(WifiAwareStatus.DISCOVERING)
        val awareCtrl = mockk<WifiAwareLinkController>(relaxed = true) {
            every { status } returns awareStatusFlow
            every { activePeerCount } returns MutableStateFlow(0)
            every { discoveredPeerCount } returns MutableStateFlow(0)
            every { activePeerMemberTags } returns MutableStateFlow(emptySet())
            every { activePeerEndpoints } returns MutableStateFlow(emptyList())
        }
        val bleStatusFlow = MutableStateFlow(BleChainStatus.LISTENING)
        val bleCtrl = mockk<BleChainLinkController>(relaxed = true) {
            every { status } returns bleStatusFlow
            every { isBleSupported } returns MutableStateFlow(true)
            every { activePeerCount } returns MutableStateFlow(0)
            every { discoveredPeerCount } returns MutableStateFlow(0)
            every { activePeerEndpoints } returns MutableStateFlow(emptyList())
            every { isBluetoothAdapterEnabled() } returns true
        }
        val notifier = mockk<MeshStatusNotifier>(relaxed = true)

        val mgr = MeshAutoSwitchManager(
            activeRideRepository = rideRepo,
            liveKitManager = lkMgr,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = health,
            secretProvider = HolderOfflineSecretProvider(holder),
            dispatcher = testDispatcher,
            sessionHolder = holder,
            localOnlineIdentity = { "uid-host" },
            statusNotifier = notifier,
            wifiAwareLinkController = awareCtrl,
            bleChainLinkController = bleCtrl
        )
        try {
            mgr.start()
            rideRepo.enterLobby(roomId = "room-late-snap", name = "Late", isHost = true)
            rideRepo.goLive()
            testScheduler.runCurrent()

            // Coordinator initially null because snapshot wasn't ready at goLive() time
            val coordField = MeshAutoSwitchManager::class.java.getDeclaredField("convoyCoordinator").apply { isAccessible = true }
            assertNull(coordField.get(mgr))

            // Late snapshot arrives on Phase.LIVE -> manager initializes ConvoyTransportCoordinator automatically
            val snap = ConvoyMembershipSnapshot.create(
                ConvoyHash.stableSessionUuid("room-late-snap"),
                listOf(
                    ConvoyMember("uid-host", MemberRole.MESH_PARTICIPANT),
                    ConvoyMember("uid-guest", MemberRole.MESH_PARTICIPANT)
                )
            )
            rideRepo.setConvoyMembershipSnapshot(snap)
            testScheduler.runCurrent()
            val coordAfterLate = coordField.get(mgr)
            assertNotNull("Late ConvoyMembershipSnapshot on Phase.LIVE must initialize ConvoyTransportCoordinator", coordAfterLate)
            assertEquals(ConvoyModeState.ONLINE, mgr.convoyModeState.value)

            // Subsequent mid-ride membership update must update in-place WITHOUT wiping coordinator
            val updatedSnap = ConvoyMembershipSnapshot.create(
                ConvoyHash.stableSessionUuid("room-late-snap"),
                listOf(
                    ConvoyMember("uid-host", MemberRole.MESH_PARTICIPANT),
                    ConvoyMember("uid-guest", MemberRole.MESH_PARTICIPANT),
                    ConvoyMember("uid-guest2", MemberRole.MESH_PARTICIPANT)
                )
            )
            rideRepo.setConvoyMembershipSnapshot(updatedSnap)
            testScheduler.runCurrent()
            assertTrue("Mid-ride membership update must not recreate ConvoyTransportCoordinator", coordField.get(mgr) === coordAfterLate)

            // When Wi-Fi turns OFF while BLE is still active, WIFI_OFF notification still fires (audio suppressed),
            // and when Wi-Fi returns, clearWifiOffAlert dismisses it.
            awareStatusFlow.value = WifiAwareStatus.DISABLED_WIFI_OFF
            val emitMethod = MeshAutoSwitchManager::class.java.getDeclaredMethod("emitEdgeStatusNotifications").apply { isAccessible = true }
            emitMethod.invoke(mgr)
            verify(atLeast = 1) { notifier.notifyWifiOffStatus(bleBackupActive = true, isDeafened = true) }
            awareStatusFlow.value = WifiAwareStatus.DISCOVERING
            emitMethod.invoke(mgr)
            verify(atLeast = 1) { notifier.clearWifiOffAlert() }
        } finally {
            mgr.close()
            meshTransport.stop()
        }
    }

    @Test
    fun roomViewModel_deafenMutesMicAndApplyAudioSettingsStillSyncsVoxWithApplier() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings())
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)

        val lkUserMuted = MutableStateFlow(false)
        val lkDeafened = MutableStateFlow(false)
        val lkMicEnabled = MutableStateFlow(false)
        val voxOpen = MutableStateFlow(false)

        val lk = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.CONNECTED)
            every { isUserMuted } returns lkUserMuted
            every { isMicEnabled } returns lkMicEnabled
            every { deafened } returns lkDeafened
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeaker } returns MutableStateFlow(null)
            every { remoteLocations } returns MutableStateFlow(emptyMap())
            every { convoyRoute } returns MutableStateFlow(null)
            every { inRideSosAlert } returns MutableStateFlow(null)
            every { convoyEnded } returns MutableStateFlow(false)
            every { removedFromConvoy } returns MutableStateFlow(false)
            every { roomFault } returns MutableSharedFlow()
            every { setUserMuted(any()) } answers { lkUserMuted.value = firstArg() }
            every { setDeafened(any()) } answers { lkDeafened.value = firstArg() }
        }
        val router = mockk<AudioDeviceRouter>(relaxed = true) {
            every { routerState } returns MutableStateFlow(RouterState.ACTIVE)
            every { activeDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
            every { requestedDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
            every { routedInput } returns MutableStateFlow(RoutedDeviceInfo())
            every { routedOutput } returns MutableStateFlow(RoutedDeviceInfo())
        }
        val vox = mockk<VoxEngine>(relaxed = true) {
            every { isMicOpen } returns voxOpen
            every { noiseFloor } returns MutableStateFlow(220f)
            every { currentAmplitude } returns MutableStateFlow(0f)
        }
        val offlineActive = MutableStateFlow(false)
        val autoSwitch = mockk<MeshAutoSwitchManager>(relaxed = true) {
            every { isOfflineEngineActive } returns offlineActive
        }
        val offDeaf = MutableStateFlow(false)
        val realMic = com.ridervoice.mesh.audio.MicControllerImpl(
            audioEnabled = { true },
            applyCapture = {},
            scope = backgroundScope,
            initialVoxEnabled = true
        )
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { micController } returns realMic
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeakers } returns MutableStateFlow(emptySet())
            every { deafened } returns offDeaf.asStateFlow()
            every { audioRoute } returns MutableStateFlow(com.ridervoice.mesh.transport.AudioRoute.SPEAKER)
            every { currentAmplitude } returns MutableStateFlow(0f)
        }
        var fakePreDeafenMuted = false
        io.mockk.coEvery { meshTransport.setDeafened(any()) } answers {
            val d: Boolean = firstArg()
            val prev = offDeaf.value
            offDeaf.value = d
            if (d && !prev) {
                fakePreDeafenMuted = realMic.userMuted.value
                realMic.setUserMuted(true)
            } else if (!d && prev && !fakePreDeafenMuted) {
                realMic.setUserMuted(false)
            }
        }
        val adapter = MeshOfflineRoomEngineAdapter(autoSwitch, meshTransport, MeshPositionBridge(), testDispatcher)
        val rawRoomPrefs = InMemorySharedPreferences().apply {
            edit().putBoolean("settings_open_mic", true).putString("settings_vox_sensitivity", "Medium").apply()
        }
        val prefs = newTestSecurePrefs(rawRoomPrefs)
        val applier = AudioSettingsApplier(prefs, vox, lk)
        val api = mockk<ApiService>(relaxed = true)

        val vm = RoomViewModel(
            apiService = api,
            liveKitManager = lk,
            locationService = mockk<LocationService>(relaxed = true) { every { currentLocation } returns MutableStateFlow(null) },
            audioDeviceRouter = router,
            voxEngine = vox,
            networkResilienceManager = mockk<NetworkResilienceManager>(relaxed = true) { every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED) },
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = prefs,
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = mockk<NetworkDiagnosticsCollector>(relaxed = true) {
                every { isCollecting } returns MutableStateFlow(false)
                every { latestSelfMetric } returns MutableStateFlow(null)
                every { sampleCount } returns MutableStateFlow(0)
            },
            activeRideRepository = ActiveRideRepository(prefs = null, api = api),
            audioSettingsApplier = applier,
            offlineEnginePort = adapter
        )

        verify(atLeast = 1) { lk.disableAutoGainForVox = true }
        assertTrue(vm.isMicEnabled.value)

        // Online: deafening must mute mic & show MUTED, toggling mic un-deafens & unmutes
        voxOpen.value = true
        vm.setDeafened(true)
        assertTrue(vm.deafened.value)
        assertFalse("Deafened must force isMicEnabled false", vm.isMicEnabled.value)
        assertFalse("Deafened must close VOX indicator", vm.isVoxOpen.value)
        vm.toggleMute()
        assertFalse("Tapping Mic while deafened must un-deafen", vm.deafened.value)
        assertTrue("Tapping Mic while deafened must restore unmuted mic", vm.isMicEnabled.value)

        // Offline: deafening mutes mic & restores on un-deafen
        offlineActive.value = true
        testScheduler.runCurrent()
        assertTrue(vm.isMicEnabled.value)
        vm.setDeafened(true)
        testScheduler.runCurrent()
        assertTrue(offDeaf.value)
        assertTrue(realMic.userMuted.value)
        assertFalse(vm.isMicEnabled.value)
        vm.setDeafened(false)
        testScheduler.runCurrent()
        assertFalse(offDeaf.value)
        assertFalse(realMic.userMuted.value)
        assertTrue(vm.isMicEnabled.value)

        // Mute offline -> deafen -> recover online -> un-deafen must preserve muted state across handoff
        realMic.setUserMuted(true)
        testScheduler.runCurrent()
        vm.setDeafened(true)
        testScheduler.runCurrent()
        assertFalse("Offline transport pre-deafen mute state must not be poisoned by premature setUserMuted", fakePreDeafenMuted.not())
        offlineActive.value = false
        testScheduler.runCurrent()
        vm.setDeafened(false)
        testScheduler.runCurrent()
        assertTrue("Un-deafening online after muted offline deafen must keep user muted", lkUserMuted.value)

        // Changing settings_open_mic via SharedPreferences propagates to offlinePort even with AudioSettingsApplier
        rawRoomPrefs.edit().putBoolean("settings_open_mic", false).apply()
        testScheduler.runCurrent()
        assertFalse("applyAudioSettings must sync settings_open_mic to offlinePort", realMic.voxEnabled.value)
    }

    @Test
    fun offlineMeshVoiceTransport_setDeafenedMutesUserAndRestoresOnUnDeafen() = kotlinx.coroutines.runBlocking {
        OfflineMeshGate.install(MemorySettings())
        val arbiter = AudioOwnershipArbiter()
        val link = object : MeshLink {
            override val linkId = "mock"
            override val state = MutableStateFlow(MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints() = emptySet<MeshEndpoint>()
            override fun send(endpoint: MeshEndpoint, payload: ByteArray) = true
        }
        val transport = OfflineMeshVoiceTransport(
            identityProvider = { MeshIdentity(UUID.randomUUID().toString(), "Rider") },
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            linkFactory = { link },
            dispatcher = Dispatchers.Default
        )
        transport.setDeafened(true)
        assertTrue(transport.deafened.value)
        assertTrue(transport.micController.userMuted.value)
        transport.setDeafened(false)
        assertFalse(transport.deafened.value)
        assertFalse(transport.micController.userMuted.value)

        // Deafen survives stop() for in-ride recreate, and clears when ride ends via VoiceSessionCoordinator.onOnlineRideEnded
        val lkPort = mockk<LiveKitPort>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
            every { activeSpeaker } returns MutableStateFlow(null)
            every { participants } returns MutableStateFlow(emptyList())
            every { isUserMuted } returns MutableStateFlow(false)
            every { deafened } returns MutableStateFlow(false)
            every { isVoxRunning } returns false
        }
        val lkTransport = LiveKitVoiceTransport(lkPort, arbiter, gateAllowed = { true }, dispatcher = Dispatchers.Default)
        val holder = OfflineSessionHolder(kdfIterations = 1).apply {
            provisionFromBackupCode("ABCDEFGH23456789")
        }
        val coord = VoiceSessionCoordinator(lkTransport, transport, arbiter, HolderOfflineSecretProvider(holder), dispatcher = Dispatchers.Default)
        transport.setDeafened(true)
        assertTrue(transport.deafened.value)
        transport.stop()
        assertTrue("Deafen preference survives transport.stop() during recreate", transport.deafened.value)
        coord.onOnlineRideEnded(keepStandaloneMesh = false)
        assertFalse("VoiceSessionCoordinator.onOnlineRideEnded must clear offline deafened state between rides", transport.deafened.value)
    }

    @Test
    fun jitterBuffer_dtxMarkerWithQueuedAudioDoesNotResetPrimed_andUsesInbandFecOnGap() {
        var now = 1_000L
        val jb = SourceJitterBuffer("peer-1", targetDelayFrames = 2, maxQueueFrames = 8, clock = { now })
        val audio = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x2A }
        jb.enqueue(1, audio)
        jb.enqueue(2, audio)
        assertTrue(jb.isPrimed())
        assertTrue(jb.pollFrame() is com.ridervoice.mesh.audio.PlayoutFrame.Audio)

        // Deliver a 1-byte DTX marker followed by audio while seq 2 is still queued
        jb.enqueue(3, byteArrayOf(0))
        jb.enqueue(4, audio)
        assertTrue("Non-empty queue must remain primed on DTX transition", jb.isPrimed())

        // MultiSourceJitterBufferManager uses in-band FEC when next packet is queued after a gap
        val mgr = MultiSourceJitterBufferManager(targetDelayFrames = 2, maxQueueFrames = 8, clock = { now })
        val enc = OpusVoiceEncoder()
        val tonePcm = ByteArray(MeshConfig.BYTES_PER_FRAME) { i -> ((i * 13) and 0x7F).toByte() }
        val p1 = enc.encode(tonePcm)
        val p3 = enc.encode(tonePcm)
        mgr.onVoicePacket("s1", 1, p1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
        mgr.onVoicePacket("s1", 3, p3, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)

        assertNotNull(mgr.pollMixedFrame().first)
        val fecMixed = mgr.pollMixedFrame().first
        assertNotNull("Gap followed by queued packet must decode FEC/concealed frame cleanly", fecMixed)
        assertEquals(MeshConfig.BYTES_PER_FRAME, fecMixed!!.size)
        enc.release()
    }

    @Test
    fun androidMeshAudioCuePlayer_completionCueSupersedesUnstartedStartingCue() {
        val ctx = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
        }
        val player = AndroidMeshAudioCuePlayer(ctx)
        val lockField = AndroidMeshAudioCuePlayer::class.java.getDeclaredField("queueLock").apply { isAccessible = true }
        val dequeField = AndroidMeshAudioCuePlayer::class.java.getDeclaredField("cueDeque").apply { isAccessible = true }
        val relField = AndroidMeshAudioCuePlayer::class.java.getDeclaredField("released").apply { isAccessible = true }

        // Pause background drain via synchronized inspection right after enqueuing back-to-back cues
        try {
            synchronized(lockField.get(player)!!) {
                player.playCue(MeshStatusEvent.STARTING_OFFLINE, "Switching...", isDeafened = false)
                player.playCue(MeshStatusEvent.OFFLINE_ACTIVE, "Switched", isDeafened = false)
                @Suppress("UNCHECKED_CAST")
                val deque = dequeField.get(player) as ArrayDeque<*>
                assertEquals("OFFLINE_ACTIVE must supersede unstarted STARTING_OFFLINE", 1, deque.size)
            }
            assertFalse((relField.get(player) as java.util.concurrent.atomic.AtomicBoolean).get())
        } finally {
            player.release()
        }
    }
}
