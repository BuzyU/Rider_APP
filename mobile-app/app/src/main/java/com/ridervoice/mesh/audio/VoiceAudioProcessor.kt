package com.ridervoice.mesh.audio

import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Lightweight, allocation-free PCM16 (16 kHz mono, 20 ms = 640 B) speech conditioner.
 *
 * Designed for motorcycle intercom clarity on both weak phone microphones (TX)
 * and helmet/speaker output (RX):
 * - First-order DC-blocking / sub-80 Hz high-pass filter removes wind rumble and handling thumps.
 * - Noise-floor-gated adaptive AGC boosts quiet speech toward intelligible RMS without amplifying silence.
 * - Soft-knee tanh limiter prevents harsh digital clipping on loud peaks.
 * - Short edge fade ramps (64 samples = 4 ms) prevent clicks when transitioning to/from silence.
 */
class VoiceAudioProcessor(
    private val enableHighPass: Boolean = true,
    private val targetRms: Double = 5_200.0,
    private val minSpeechRms: Double = 180.0,
    private val minGain: Double = 1.0,
    private val maxGain: Double = 3.2
) {
    private var prevIn = 0.0
    private var prevOut = 0.0
    private var gain = 1.0
    private var wasSilent = true

    fun reset() {
        prevIn = 0.0
        prevOut = 0.0
        gain = 1.0
        wasSilent = true
    }

    /** Marks a playout gap so the next active frame fades in cleanly and latched AGC relaxes. */
    fun onSilence() {
        wasSilent = true
        gain += (1.0 - gain) * 0.20
    }

    /**
     * Processes a 640-byte little-endian PCM16 frame in place or returns a fresh copy if [inPlace] is false.
     */
    fun processFrame(pcm640: ByteArray, inPlace: Boolean = true): ByteArray {
        val out = if (inPlace) pcm640 else pcm640.copyOf()
        val samples = out.size / 2
        if (samples <= 0) return out

        var sumSq = 0.0
        // 1) Optional 80 Hz DC/wind-rumble filter + RMS measurement
        for (i in 0 until samples) {
            val lo = out[i * 2].toInt() and 0xFF
            val hi = out[i * 2 + 1].toInt()
            val raw = ((hi shl 8) or lo).toShort().toDouble()
            val filtered = if (enableHighPass) {
                val y = raw - prevIn + 0.968 * prevOut
                prevIn = raw
                prevOut = y
                y
            } else {
                raw
            }
            sumSq += filtered * filtered
            if (enableHighPass) {
                val clamped = filtered.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[i * 2] = (clamped and 0xFF).toByte()
                out[i * 2 + 1] = ((clamped shr 8) and 0xFF).toByte()
            }
        }

        val rms = sqrt(sumSq / samples)
        if (rms >= minSpeechRms) {
            val desiredGain = (targetRms / rms).coerceIn(minGain, maxGain)
            val rate = if (desiredGain < gain) 0.30 else 0.08
            gain += (desiredGain - gain) * rate
        } else {
            // Gently relax toward unity during pauses so noise isn't pumped
            gain += (1.0 - gain) * 0.04
        }

        val fadeSamples = minOf(64, samples)
        val applyFadeIn = wasSilent && rms >= minSpeechRms
        wasSilent = rms < (minSpeechRms * 0.5)

        // 2) Apply smoothed gain + soft-knee tanh limiter
        val knee = 23_500.0
        val headroom = 32_767.0 - knee
        for (i in 0 until samples) {
            val lo = out[i * 2].toInt() and 0xFF
            val hi = out[i * 2 + 1].toInt()
            var s = ((hi shl 8) or lo).toShort().toDouble() * gain
            if (applyFadeIn && i < fadeSamples) {
                s *= (i + 1).toDouble() / fadeSamples.toDouble()
            }
            val limited = when {
                s > knee -> knee + headroom * tanh((s - knee) / headroom)
                s < -knee -> -knee + headroom * tanh((s + knee) / headroom)
                else -> s
            }
            val quantized = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (quantized and 0xFF).toByte()
            out[i * 2 + 1] = ((quantized shr 8) and 0xFF).toByte()
        }
        return out
    }
}
