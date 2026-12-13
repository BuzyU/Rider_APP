package com.ridervoice.mesh

import android.media.AudioRecord
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridervoice.mesh.audio.AudioRecordSource
import com.ridervoice.mesh.audio.CaptureStart
import com.ridervoice.mesh.audio.OfflineAudioCapture
import com.ridervoice.mesh.identity.MeshIdentity
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.EnableAudioResult
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Instrumented test exercising active audio capture followed by genuine mid-stream
 * RECORD_AUDIO revocation (`SecurityException` on read + permission check flipping false).
 */
@RunWith(AndroidJUnit4::class)
class PermissionDeniedGracefulPathTest {

    @Test
    fun enableAudio_whenPermissionDenied_failsCleanlyWithoutAcquiringOwnership() = runBlocking {
        val arbiter = AudioOwnershipArbiter()
        val identity = MeshIdentity(deviceId = "dev-1", displayName = "Rider1")

        val transport = OfflineMeshVoiceTransport(
            identityProvider = { identity },
            audioOwnershipArbiter = arbiter,
            hasMicPermission = { false }
        )

        val result = transport.enableAudio()
        assertTrue("Result must be Failure when mic permission is denied", result is EnableAudioResult.Failure)
        assertFalse(
            "Denied audio must not leave mesh holding audio ownership",
            arbiter.owner.value == AudioOwner.OFFLINE_MESH
        )
    }

    @Test
    fun midStreamPermissionRevocation_stopsCaptureReleasesHardwareAndBlocksReenable() = runBlocking {
        val permissionGranted = AtomicBoolean(true)
        val released = AtomicBoolean(false)
        val hardwareBusyCalled = AtomicBoolean(false)
        val reads = AtomicInteger(0)

        val fakeSource = object : AudioRecordSource {
            override val state: Int = AudioRecord.STATE_INITIALIZED
            override val audioSessionId: Int = 42
            override fun startRecording() {}
            override fun read(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
                val n = reads.incrementAndGet()
                if (n >= 2 || !permissionGranted.get()) {
                    // Simulate OS revoking RECORD_AUDIO mid-stream
                    permissionGranted.set(false)
                    throw SecurityException("RECORD_AUDIO revoked mid-stream")
                }
                return sizeInBytes
            }
            override fun stop() {}
            override fun release() {
                released.set(true)
            }
        }

        val capture = OfflineAudioCapture(
            gateAllowed = { true },
            canClaimAudio = { true },
            hasMicPermission = { permissionGranted.get() },
            onHardwareBusy = { hardwareBusyCalled.set(true) },
            audioRecordFactory = { fakeSource },
            onPcmFrame = {}
        )

        try {
            val started = capture.start()
            assertEquals(CaptureStart.Started, started)

            // Wait for capture loop to hit mid-stream SecurityException revocation
            val deadline = System.currentTimeMillis() + 2_000L
            while (!released.get() && System.currentTimeMillis() < deadline) {
                delay(20L)
            }

            assertTrue("Hardware AudioRecordSource must be released after mid-stream revocation", released.get())
            assertTrue("onHardwareBusy callback must notify caller of revocation", hardwareBusyCalled.get())
            assertFalse("Capture must stop after mid-stream revocation", capture.isCapturing.value)

            // Attempting to restart after revocation must return NoPermission without crashing
            val retry = capture.start()
            assertEquals(CaptureStart.NoPermission, retry)
        } finally {
            capture.stop()
        }
    }
}
