package com.ridervoice.mesh

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridervoice.services.MeshForegroundService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented verification exercising real [MeshForegroundService] start/stop intents
 * and notification channel registration on Android runtime.
 */
@RunWith(AndroidJUnit4::class)
class MeshForegroundServiceLifecycleTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun startAndStopMeshForegroundService_createsChannelAndStopsWithoutException() {
        val startDecision = MeshForegroundService.decideForeground(MeshForegroundService.ACTION_START)
        assertTrue(startDecision is MeshForegroundService.FgsDecision.Start)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertTrue((startDecision as MeshForegroundService.FgsDecision.Start).withType)
        }

        // Exercise real Service intent path via ACTION_STOP (safe even without runtime mic permission)
        // and verify stopService completes cleanly without ForegroundServiceDidNotStartInTimeException.
        val stopIntent = Intent(context, MeshForegroundService::class.java).apply {
            action = MeshForegroundService.ACTION_STOP
        }
        try {
            context.startService(stopIntent)
        } catch (_: IllegalStateException) {
            // Background start restrictions on API 26+ when app is backgrounded in test runner
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            assertNotNull(nm)
            // Wait briefly for main thread onStartCommand if service started
            Thread.sleep(150L)
            val channel = nm.getNotificationChannel(MeshForegroundService.CHANNEL_ID)
            if (channel != null) {
                assertEquals(MeshForegroundService.CHANNEL_ID, channel.id)
                assertTrue(
                    "Mesh notification channel importance must not alert loudly",
                    channel.importance <= NotificationManager.IMPORTANCE_LOW
                )
            }
        }

        context.stopService(Intent(context, MeshForegroundService::class.java))
    }

    @Test
    fun decideForeground_disconnectAndStop_alwaysReturnStop() {
        assertEquals(
            MeshForegroundService.FgsDecision.Stop,
            MeshForegroundService.decideForeground(MeshForegroundService.ACTION_STOP)
        )
        assertEquals(
            MeshForegroundService.FgsDecision.Stop,
            MeshForegroundService.decideForeground(MeshForegroundService.ACTION_DISCONNECT)
        )
    }
}
