package com.ridervoice.mesh.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.DatagramSocket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Manages Wi-Fi and Multicast locks required for low-latency mesh communication.
 * Low-latency locks on Android 10+ only take full effect when the app is in the foreground.
 */
interface NetworkLocks {
    fun acquire()
    fun release()
    fun acquireMulticast() {}
    fun releaseMulticast() {}
    fun bindSocketToWifi(socket: DatagramSocket): Boolean = false
}

object NoNetworkLocks : NetworkLocks {
    override fun acquire() {}
    override fun release() {}
    override fun acquireMulticast() {}
    override fun releaseMulticast() {}
    override fun bindSocketToWifi(socket: DatagramSocket): Boolean = false
}

class AndroidNetworkLocks(private val context: Context) : NetworkLocks {
    companion object {
        const val WIFI_LOCK_MAX_HOLD_MS = 4 * 60 * 60 * 1000L // 4 hours safety timeout (WP-29)
    }

    private val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicast: WifiManager.MulticastLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var loggedNoWifiClient = false
    private val wifiLockTimeoutExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "rv-wifi-lock-timeout").apply { isDaemon = true }
    }
    private var wifiLockTimeoutFuture: ScheduledFuture<*>? = null

    override fun bindSocketToWifi(socket: DatagramSocket): Boolean {
        if (UdpMeshLink.hasActiveP2pInterface()) {
            // Wi-Fi Direct interfaces (p2p-wlan0) are not registered as managed TRANSPORT_WIFI networks;
            // keep socket unbound (0.0.0.0) so it reaches both p2p-wlan0 and wlan0.
            return false
        }
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val wifiNetwork = cm?.allNetworks?.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        return if (wifiNetwork != null) {
            runCatching {
                wifiNetwork.bindSocket(socket)
                true
            }.onFailure {
                Log.w("NetworkLocks", "Failed to bind socket to Wi-Fi network: ${it.message}", it)
            }.getOrDefault(false)
        } else {
            if (!loggedNoWifiClient) {
                loggedNoWifiClient = true
                Log.d("NetworkLocks", "No Wi-Fi client network available to bind socket; continuing unbound (e.g. hotspot host)")
            }
            false
        }
    }

    @Synchronized
    override fun acquireMulticast() {
        if (multicast == null && wm != null) {
            multicast = wm.createMulticastLock("rider-mesh-mc").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    @Synchronized
    override fun releaseMulticast() {
        runCatching { multicast?.release() }
        multicast = null
    }

    @Synchronized
    override fun acquire() {
        if (wifi == null && wm != null) {
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifi = wm.createWifiLock(mode, "rider-mesh-wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            wifiLockTimeoutFuture?.cancel(false)
            wifiLockTimeoutFuture = wifiLockTimeoutExec.schedule(
                {
                    Log.w("NetworkLocks", "WifiLock reached 4h safety cap; auto-releasing")
                    release()
                },
                WIFI_LOCK_MAX_HOLD_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    @Synchronized
    override fun release() {
        wifiLockTimeoutFuture?.cancel(false)
        wifiLockTimeoutFuture = null
        runCatching { wifi?.release() }
        wifi = null
    }
}
