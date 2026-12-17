package com.ridervoice.mesh.notification

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings

/**
 * Lightweight no-UI trampoline launched from the Wi-Fi off status notification.
 * Opens the Android 10+ quick Wi-Fi panel when supported and falls back to full Wi-Fi Settings.
 */
class WifiSettingsTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launchedPanel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startActivity(Intent(Settings.Panel.ACTION_WIFI))
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!launchedPanel) {
            runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        finish()
    }
}
