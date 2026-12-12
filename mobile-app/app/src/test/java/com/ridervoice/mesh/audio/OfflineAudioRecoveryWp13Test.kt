package com.ridervoice.mesh.audio

import android.media.AudioTrack
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.audio.codec.OpusVoiceDecoder
import com.ridervoice.mesh.audio.codec.OpusVoiceEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

class OfflineAudioRecoveryWp13Test {

    @Test
    fun offlineAudioPlayback_recreatesAudioTrackOnDeadObject_andResumesWrites() = runBlocking {
        val createdCount = AtomicInteger(0)
        val goodWritesOnSecondTrack = AtomicInteger(0)

        val playback = OfflineAudioPlayback(
            jitterManager = MultiSourceJitterBufferManager(clock = { System.nanoTime() / 1_000_000L }),
            gateAllowed = { true },
            dispatcher = Dispatchers.Default,
            audioTrackFactory = {
                val instance = createdCount.incrementAndGet()
                object : AudioTrackSink {
                    private var calls = 0
                    override val state: Int = AudioTrack.STATE_INITIALIZED
                    override fun play() {}
                    override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
                        calls++
                        if (instance == 1 && calls >= 2) {
                            return AudioTrack.ERROR_DEAD_OBJECT
                        }
                        if (instance >= 2 && calls >= 2) {
                            goodWritesOnSecondTrack.incrementAndGet()
                        }
                        return sizeInBytes
                    }
                    override fun stop() {}
                    override fun release() {}
                }
            }
        )

        assertTrue(playback.start())
        // Wait up to 600ms for dead-object detection, recreate, and resumed writes on track #2
        val deadline = System.currentTimeMillis() + 600L
        while (System.currentTimeMillis() < deadline && goodWritesOnSecondTrack.get() < 2) {
            delay(15L)
        }
        playback.stop()

        assertTrue("Expected AudioTrack to be recreated (>=2 instances), got ${createdCount.get()}", createdCount.get() >= 2)
        assertTrue("Expected trackRecreateCount >= 1, got ${playback.trackRecreateCount}", playback.trackRecreateCount >= 1L)
        assertTrue("Expected resumed writes on recreated track, got ${goodWritesOnSecondTrack.get()}", goodWritesOnSecondTrack.get() >= 2)
    }

    @Test
    fun opusVoiceEncoder_invalidFrame_returnsEmptyArray_neverOneByteMarker() {
        val enc = OpusVoiceEncoder()
        val encoded = enc.encode(ByteArray(10)) // too short (< 640 B)
        assertEquals("Failed/short Opus encode must return empty ByteArray(0), never 1-byte talkspurt-end marker", 0, encoded.size)
    }

    @Test
    fun opusVoiceDecoder_appliesSmoothFadeOutOnPlcExhaustion_thenSilence() {
        val enc = OpusVoiceEncoder()
        val dec = OpusVoiceDecoder()
        val tone = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val bb = ByteBuffer.wrap(tone).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until MeshConfig.SAMPLES_PER_FRAME) {
            bb.putShort((kotlin.math.sin(2.0 * kotlin.math.PI * 440.0 * i / MeshConfig.SAMPLE_RATE) * 16000.0).toInt().toShort())
        }
        // Prime decoder with 3 valid frames
        repeat(3) {
            val pkt = enc.encode(tone)
            assertTrue(pkt.size > 2)
            dec.decode(pkt)
        }
        // 1st concealed frame: normal Opus PLC
        val plc1 = dec.decode(null)
        assertEquals(MeshConfig.BYTES_PER_FRAME, plc1.size)
        // 2nd concealed frame: applies 5ms fade-out ramp at tail so last sample reaches 0
        val fadeOut = dec.decode(null)
        assertEquals(MeshConfig.BYTES_PER_FRAME, fadeOut.size)
        val tailSample = ByteBuffer.wrap(fadeOut, MeshConfig.BYTES_PER_FRAME - 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertEquals("Trailing sample after 5ms fade-out ramp must be 0", 0, tailSample)
        // 3rd concealed frame is pure comfort silence
        val silence = dec.decode(null)
        assertTrue("3rd concealed frame must be pure silence", silence.all { it == 0.toByte() })
    }
}
