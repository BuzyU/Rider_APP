package com.ridervoice.mesh.link

import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.offline.RiderLinkLevel

enum class ActiveOfflineTransportMode(val wireName: String) {
    HYBRID_AWARE_BLE_CHAIN("HYBRID_AWARE_BLE_CHAIN"),
    WIFI_AWARE_CHAIN("WIFI_AWARE_CHAIN"),
    BLE_L2CAP_CHAIN("BLE_L2CAP_CHAIN"),
    DISABLED_RADIOS_OFF("DISABLED_RADIOS_OFF"),
    MANUAL_OR_NONE("MANUAL_OR_NONE")
}

/**
 * Pure Kotlin transport selector shared by LobbyViewModel and MeshAutoSwitchManager.
 *
 * Pure Chain / Daisy-Hop / Bus topology with zero legacy Star or Hotspot fallbacks:
 * - Both Wi-Fi Aware NAN Chain + BLE L2CAP Chain active -> [ActiveOfflineTransportMode.HYBRID_AWARE_BLE_CHAIN]
 * - Only Wi-Fi Aware NAN Chain active -> [ActiveOfflineTransportMode.WIFI_AWARE_CHAIN]
 * - Only BLE L2CAP Chain active (including mixed-fleet non-Aware devices or Wi-Fi off) -> [ActiveOfflineTransportMode.BLE_L2CAP_CHAIN]
 */
object OfflineLinkOrchestrator {

    data class Input(
        val linkLevel: RiderLinkLevel,
        val awareStatus: WifiAwareStatus,
        val bleSupported: Boolean = true,
        val bleAdapterEnabled: Boolean = true,
        val awareActivePeers: Int = 0,
        val awareDiscoveredPeers: Int = 0
    )

    fun decide(input: Input): ActiveOfflineTransportMode {
        if (!input.linkLevel.supportsAutoLink) {
            return ActiveOfflineTransportMode.MANUAL_OR_NONE
        }

        val awareHardUnavailable = input.awareStatus in setOf(
            WifiAwareStatus.UNSUPPORTED,
            WifiAwareStatus.UNAVAILABLE,
            WifiAwareStatus.FAILED,
            WifiAwareStatus.MISSING_PERMISSION
        )
        val awareDisabledOff = input.awareStatus == WifiAwareStatus.DISABLED_WIFI_OFF

        val awareCapable = input.linkLevel == RiderLinkLevel.AUTO_AWARE_BLE_CHAIN ||
            input.linkLevel == RiderLinkLevel.AUTO_AWARE_CHAIN
        val bleCapable = (input.linkLevel == RiderLinkLevel.AUTO_AWARE_BLE_CHAIN ||
            input.linkLevel == RiderLinkLevel.AUTO_BLE_CHAIN) && input.bleSupported

        val awareUsable = awareCapable && !awareDisabledOff && !awareHardUnavailable
        val bleUsable = bleCapable && input.bleAdapterEnabled

        return when {
            awareUsable && bleUsable -> ActiveOfflineTransportMode.HYBRID_AWARE_BLE_CHAIN
            awareUsable -> ActiveOfflineTransportMode.WIFI_AWARE_CHAIN
            bleUsable -> ActiveOfflineTransportMode.BLE_L2CAP_CHAIN
            (awareDisabledOff && awareCapable) || (!input.bleAdapterEnabled && bleCapable) ->
                ActiveOfflineTransportMode.DISABLED_RADIOS_OFF
            else -> ActiveOfflineTransportMode.MANUAL_OR_NONE
        }
    }
}
