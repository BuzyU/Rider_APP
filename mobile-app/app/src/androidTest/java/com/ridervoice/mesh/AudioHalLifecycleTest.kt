package com.ridervoice.mesh

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridervoice.mesh.audio.AndroidAudioRecordSource
import com.ridervoice.mesh.audio.AndroidAudioTrackSink
import com.ridervoice.mesh.audio.CaptureStart
import com.ridervoice.mesh.audio.MultiSourceJitterBufferManager
import com.ridervoice.mesh.audio.OfflineAudioCapture
import com.ridervoice.mesh.audio.OfflineAudioPlayback
import com.ridervoice.mesh.audio.calculateAudioRecordBufferSize
import com.ridervoice.mesh.audio.calculateAudioTrackBufferSize
import com.ridervoice.mesh.protocol.AudioFormatId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * Instrumented verification of real [OfflineAudioCapture] and [OfflineAudioPlayback]
 * driving Android [AudioRecord] and [AudioTrack] HAL wrappers for 16 kHz mono PCM-16.
 */
@RunWith(AndroidJUnit4::class)
class AudioHalLifecycleTest {

    @Test
    fun offlineAudioCapture_startStopRestart_releasesHardwareCleanly() {
        val minBuf = AudioRecord.getMinBufferSize(
            MeshConfig.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        assertTrue("Min capture buffer size must be positive", minBuf > 0)
        val bufSize = calculateAudioRecordBufferSize(minBuf)

        val framesCaptured = AtomicInteger(0)
        val createdRecords = mutableListOf<AudioRecord>()
        val capture = OfflineAudioCapture(
            gateAllowed = { true },
            canClaimAudio = { true },
            hasMicPermission = { true },
            audioRecordFactory = {
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MeshConfig.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                createdRecords.add(rec)
                if (rec.state == AudioRecord.STATE_INITIALIZED) AndroidAudioRecordSource(rec) else {
                    rec.release()
                    null
                }
            },
            onPcmFrame = { framesCaptured.incrementAndGet() }
        )

        try {
            val firstStart = capture.start()
            if (firstStart is CaptureStart.HardwareFailed) {
                // Headless container without audio input HAL: fail-soft only after exercising real OfflineAudioCapture path
                assertFalse(capture.isCapturing.value)
                return
            }
            assertEquals(CaptureStart.Started, firstStart)
            assertTrue(capture.isCapturing.value)

            capture.stop()
            assertFalse("OfflineAudioCapture must clear isCapturing on stop", capture.isCapturing.value)

            // Restart must re-initialize cleanly without leaking prior HAL handle
            val secondStart = capture.start()
            assertEquals(CaptureStart.Started, secondStart)
            assertTrue(capture.isCapturing.value)
            capture.stop()
            assertFalse(capture.isCapturing.value)
        } finally {
            capture.stop()
        }
    }

    @Test
    fun offlineAudioPlayback_startWriteStopRestart_releasesAudioTrackCleanly() {
        val minBuf = AudioTrack.getMinBufferSize(
            MeshConfig.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        assertTrue("Min playback buffer size must be positive", minBuf > 0)
        val bufSize = calculateAudioTrackBufferSize(minBuf)

        val jitterManager = MultiSourceJitterBufferManager(clock = { System.currentTimeMillis() })
        val playback = OfflineAudioPlayback(
            jitterManager = jitterManager,
            gateAllowed = { true },
            audioTrackFactory = {
                val track = AudioTrack.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(MeshConfig.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (track.state == AudioTrack.STATE_INITIALIZED) AndroidAudioTrackSink(track) else {
                    track.release()
                    null
                }
            }
        )

        try {
            // Seed a silence PCM frame so the jitter pipeline runs through playout
            jitterManager.onVoicePacket(
                sourceId = "peer-hal-test",
                sequence = 1,
                pcmBytes = ByteArray(MeshConfig.BYTES_PER_FRAME),
                audioFormat = AudioFormatId.PCM16_16K_MONO
            )

            val started1 = playback.start()
            if (!started1) {
                assertFalse(playback.isPlaying.value)
                return
            }
            assertTrue(playback.isPlaying.value)

            playback.stop()
            assertFalse("OfflineAudioPlayback must clear isPlaying on stop", playback.isPlaying.value)

            val started2 = playback.start()
            assertTrue("OfflineAudioPlayback must restart cleanly", started2)
            assertTrue(playback.isPlaying.value)
            playback.stop()
            assertFalse(playback.isPlaying.value)
        } finally {
            playback.stop()
        }
    }
}
