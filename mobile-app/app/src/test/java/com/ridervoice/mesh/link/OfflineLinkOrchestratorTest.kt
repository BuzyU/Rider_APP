package com.ridervoice.mesh.link

import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.offline.RiderLinkLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineLinkOrchestratorTest {

    @Test
    fun hybridAwareAndBlePhone_selectsHybridAwareBleChain() {
        val mode = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                awareStatus = WifiAwareStatus.DISCOVERING,
                bleSupported = true,
                bleAdapterEnabled = true,
                awareActivePeers = 1,
                awareDiscoveredPeers = 2
            )
        )
        assertEquals(ActiveOfflineTransportMode.HYBRID_AWARE_BLE_CHAIN, mode)
    }

    @Test
    fun awareOnlyOrBluetoothOff_selectsWifiAwareChain() {
        val mode = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                awareStatus = WifiAwareStatus.ACTIVE_CHAIN,
                bleSupported = true,
                bleAdapterEnabled = false
            )
        )
        assertEquals(ActiveOfflineTransportMode.WIFI_AWARE_CHAIN, mode)

        val awareOnlyLevel = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_CHAIN,
                awareStatus = WifiAwareStatus.DISCOVERING,
                bleSupported = false
            )
        )
        assertEquals(ActiveOfflineTransportMode.WIFI_AWARE_CHAIN, awareOnlyLevel)
    }

    @Test
    fun awareUnavailableOrWifiOffWithBleReady_selectsBleL2capChain() {
        val onAwareUnavailable = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                awareStatus = WifiAwareStatus.UNAVAILABLE,
                bleSupported = true,
                bleAdapterEnabled = true
            )
        )
        assertEquals(ActiveOfflineTransportMode.BLE_L2CAP_CHAIN, onAwareUnavailable)

        val onWifiOff = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                awareStatus = WifiAwareStatus.DISABLED_WIFI_OFF,
                bleSupported = true,
                bleAdapterEnabled = true
            )
        )
        assertEquals(ActiveOfflineTransportMode.BLE_L2CAP_CHAIN, onWifiOff)
    }

    @Test
    fun bothRadiosOffAndIneligibleHandledCleanly() {
        assertEquals(
            ActiveOfflineTransportMode.DISABLED_RADIOS_OFF,
            OfflineLinkOrchestrator.decide(
                OfflineLinkOrchestrator.Input(
                    linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                    awareStatus = WifiAwareStatus.DISABLED_WIFI_OFF,
                    bleSupported = true,
                    bleAdapterEnabled = false
                )
            )
        )
        assertEquals(
            ActiveOfflineTransportMode.MANUAL_OR_NONE,
            OfflineLinkOrchestrator.decide(
                OfflineLinkOrchestrator.Input(
                    linkLevel = RiderLinkLevel.INELIGIBLE,
                    awareStatus = WifiAwareStatus.IDLE,
                    bleSupported = true,
                    bleAdapterEnabled = true
                )
            )
        )
    }

    @Test
    fun awareFailedOrMissingPermissionWithBleReady_usesBleL2capChainWithoutStarFallback() {
        assertEquals(
            ActiveOfflineTransportMode.BLE_L2CAP_CHAIN,
            OfflineLinkOrchestrator.decide(
                OfflineLinkOrchestrator.Input(
                    linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                    awareStatus = WifiAwareStatus.FAILED,
                    bleSupported = true,
                    bleAdapterEnabled = true
                )
            )
        )
        assertEquals(
            ActiveOfflineTransportMode.BLE_L2CAP_CHAIN,
            OfflineLinkOrchestrator.decide(
                OfflineLinkOrchestrator.Input(
                    linkLevel = RiderLinkLevel.AUTO_AWARE_BLE_CHAIN,
                    awareStatus = WifiAwareStatus.MISSING_PERMISSION,
                    bleSupported = true,
                    bleAdapterEnabled = true
                )
            )
        )
    }

    @Test
    fun bleOnlyLinkLevelWithAdapterOff_reportsDisabledRadiosOff() {
        assertEquals(
            ActiveOfflineTransportMode.DISABLED_RADIOS_OFF,
            OfflineLinkOrchestrator.decide(
                OfflineLinkOrchestrator.Input(
                    linkLevel = RiderLinkLevel.AUTO_BLE_CHAIN,
                    awareStatus = WifiAwareStatus.UNSUPPORTED,
                    bleSupported = true,
                    bleAdapterEnabled = false
                )
            )
        )
    }
}
