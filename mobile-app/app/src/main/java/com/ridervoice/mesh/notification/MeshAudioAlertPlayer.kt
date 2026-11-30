package com.ridervoice.mesh.notification

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

interface MeshAudioCuePlayer {
    fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean)
    fun release() {}
}

object NoOpMeshAudioCuePlayer : MeshAudioCuePlayer {
    override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) {}
}

class AndroidMeshAudioCuePlayer(
    private val context: Context
) : MeshAudioCuePlayer {
    private data class PcmCue(
        val sampleRate: Int,
        val samples: ShortArray
    )

    private data class CueRequest(
        val event: MeshStatusEvent,
        val spokenText: String,
        val enqueuedAtMs: Long
    )

    private val appContext = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager: AudioManager? =
        runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()

    private val navAudioAttributes: AudioAttributes? by lazy {
        runCatching {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }.getOrNull()
    }

    private val commAudioAttributes: AudioAttributes? by lazy {
        runCatching {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }.getOrNull()
    }

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var offlineTtsReady: Boolean = false
    private val ttsInitDeferred = CompletableDeferred<Boolean>()
    private val trackLock = Any()
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var focusRequest: AudioFocusRequest? = null
    private val released = AtomicBoolean(false)

    private val cueCache = ConcurrentHashMap<String, PcmCue>()
    private val synthWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val queueLock = Any()
    private val cueDeque = ArrayDeque<CueRequest>()
    private val cueWake = Channel<Unit>(capacity = Channel.CONFLATED)
    private var workerJob: Job? = null

    init {
        initTts()
        workerJob = scope.launch {
            while (!released.get()) {
                val req = synchronized(queueLock) {
                    if (cueDeque.isEmpty()) null else cueDeque.removeFirst()
                }
                if (req == null) {
                    if (cueWake.receiveCatching().isClosed) break
                    continue
                }
                try {
                    processCue(req)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status != TextToSpeech.SUCCESS || released.get()) {
                    ttsInitDeferred.complete(false)
                    return@TextToSpeech
                }
                val engine = tts ?: run {
                    ttsInitDeferred.complete(false)
                    return@TextToSpeech
                }
                runCatching { engine.setSpeechRate(1.0f) }
                val locale = Locale.getDefault()
                var langRes = runCatching { engine.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
                var selectedVoice = runCatching { engine.voice }.getOrNull()
                if (selectedVoice == null || selectedVoice.isNetworkConnectionRequired || langRes < TextToSpeech.LANG_AVAILABLE) {
                    val offlineVoice = runCatching {
                        engine.voices?.firstOrNull { v ->
                            !v.isNetworkConnectionRequired &&
                                v.locale?.language == locale.language
                        } ?: engine.voices?.firstOrNull { !it.isNetworkConnectionRequired }
                    }.getOrNull()
                    if (offlineVoice != null) {
                        runCatching { engine.voice = offlineVoice }
                        offlineVoice.locale?.let { l ->
                            langRes = runCatching { engine.setLanguage(l) }.getOrDefault(TextToSpeech.LANG_AVAILABLE)
                        }
                        selectedVoice = offlineVoice
                    }
                }
                runCatching {
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            utteranceId?.let { synthWaiters.remove(it)?.complete(true) }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            utteranceId?.let { synthWaiters.remove(it)?.complete(false) }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            utteranceId?.let { synthWaiters.remove(it)?.complete(false) }
                        }
                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            utteranceId?.let { synthWaiters.remove(it)?.complete(false) }
                        }
                    })
                }
                val supportsOffline = langRes >= TextToSpeech.LANG_AVAILABLE ||
                    (selectedVoice != null && !selectedVoice.isNetworkConnectionRequired)
                offlineTtsReady = supportsOffline
                ttsInitDeferred.complete(supportsOffline)
            }
        }.onFailure {
            ttsInitDeferred.complete(false)
        }
    }

    override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) {
        if (isDeafened || released.get()) return
        synchronized(queueLock) {
            if (event == MeshStatusEvent.OFFLINE_ACTIVE) {
                cueDeque.removeAll { it.event == MeshStatusEvent.STARTING_OFFLINE }
            } else if (event == MeshStatusEvent.ONLINE_RECOVERED) {
                cueDeque.removeAll { it.event == MeshStatusEvent.STARTING_ONLINE }
            }
            while (cueDeque.size >= 8) {
                cueDeque.removeFirst()
            }
            cueDeque.addLast(
                CueRequest(
                    event = event,
                    spokenText = spokenText,
                    enqueuedAtMs = System.currentTimeMillis()
                )
            )
        }
        cueWake.trySend(Unit)
    }

    private suspend fun processCue(req: CueRequest) {
        // Allow AudioManager / BT HFP SCO time to finish settling across LiveKit <-> Mesh handoff.
        val settleMs = when {
            req.event in setOf(
                MeshStatusEvent.STARTING_OFFLINE,
                MeshStatusEvent.OFFLINE_ACTIVE,
                MeshStatusEvent.STARTING_ONLINE,
                MeshStatusEvent.ONLINE_RECOVERED
            ) && shouldUseVoiceCommunicationAttributes() -> 480L
            req.event in setOf(MeshStatusEvent.OFFLINE_ACTIVE, MeshStatusEvent.ONLINE_RECOVERED) -> 320L
            req.event in setOf(MeshStatusEvent.STARTING_OFFLINE, MeshStatusEvent.STARTING_ONLINE) -> 180L
            else -> 80L
        }
        if (settleMs > 0L) delay(settleMs)
        if (released.get()) return

        val speech = if (req.spokenText.isNotBlank()) {
            getOrSynthesizeSpeech(req.spokenText)
        } else {
            null
        }
        val sampleRate = speech?.sampleRate ?: 16_000
        val chime = synthesizeChimePcm(req.event, sampleRate)
        val useComm = shouldUseVoiceCommunicationAttributes()
        // Generous lead/tail silence keeps Bluetooth HFP codec wake-up and kernel DMA drain from clipping syllables.
        val leadPad = ShortArray((sampleRate * if (useComm) 180 else 70) / 1000)
        val gapPad = ShortArray((sampleRate * 90) / 1000)
        val trailPad = ShortArray((sampleRate * if (useComm) 240 else 120) / 1000)

        val speechSamples = speech?.samples ?: ShortArray(0)
        val totalLen = leadPad.size + chime.size + gapPad.size + speechSamples.size + trailPad.size
        val combined = ShortArray(totalLen)
        var offset = leadPad.size
        System.arraycopy(chime, 0, combined, offset, chime.size)
        offset += chime.size + gapPad.size
        if (speechSamples.isNotEmpty()) {
            System.arraycopy(speechSamples, 0, combined, offset, speechSamples.size)
        }
        playPcmSamples(combined, sampleRate)
    }

    private suspend fun getOrSynthesizeSpeech(text: String): PcmCue? {
        cueCache[text]?.let { return it }
        if (!offlineTtsReady && !ttsInitDeferred.isCompleted) {
            withTimeoutOrNull(1_800L) { ttsInitDeferred.await() }
        }
        val engine = tts
        if (!offlineTtsReady || engine == null) return null

        val outFile = runCatching {
            File(appContext.cacheDir, "rv_cue_${abs(text.hashCode())}.wav")
        }.getOrNull() ?: return null

        val uttId = "rv_synth_${System.nanoTime()}"
        val deferred = CompletableDeferred<Boolean>()
        synthWaiters[uttId] = deferred

        val queued = runCatching {
            val params = Bundle()
            engine.synthesizeToFile(text, params, outFile, uttId) == TextToSpeech.SUCCESS
        }.getOrDefault(false)

        if (!queued) {
            synthWaiters.remove(uttId)
            return null
        }

        val done = withTimeoutOrNull(2_200L) { deferred.await() } == true
        synthWaiters.remove(uttId)
        if (!done || !outFile.exists()) {
            runCatching { outFile.delete() }
            return null
        }
        val decoded = decodeNormalizedPcmWav(outFile)
        runCatching { outFile.delete() }
        if (decoded != null) {
            cueCache[text] = decoded
        }
        return decoded
    }

    private fun decodeNormalizedPcmWav(file: File): PcmCue? = runCatching {
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return null

        var channels = 1
        var sampleRate = 16_000
        var bitsPerSample = 16
        var dataStart = -1
        var dataLen = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = leInt(bytes, pos + 4)
            pos += 8
            if (chunkSize < 0 || pos + chunkSize > bytes.size) break
            when (chunkId) {
                "fmt " -> if (chunkSize >= 16) {
                    val audioFormat = leShort(bytes, pos)
                    if (audioFormat != 1) return null
                    channels = leShort(bytes, pos + 2).coerceAtLeast(1)
                    sampleRate = leInt(bytes, pos + 4).coerceIn(8_000, 48_000)
                    bitsPerSample = leShort(bytes, pos + 14)
                }
                "data" -> {
                    dataStart = pos
                    dataLen = chunkSize
                    break
                }
            }
            pos += chunkSize + (chunkSize and 1)
        }
        if (dataStart < 0 || dataLen < 2 || bitsPerSample != 16) return null

        val totalFrames = (dataLen / 2) / channels
        if (totalFrames <= 0) return null
        val mono = ShortArray(totalFrames)
        var peak = 1
        for (frameIdx in 0 until totalFrames) {
            var sum = 0
            for (ch in 0 until channels) {
                val idx = dataStart + (frameIdx * channels + ch) * 2
                val sample = leShortSigned(bytes, idx)
                sum += sample
            }
            val avg = sum / channels
            mono[frameIdx] = avg.toShort()
            val absVal = abs(avg)
            if (absVal > peak) peak = absVal
        }
        // Normalize quiet TTS voices up cleanly to ~75% full scale so speech stays audible over wind/road noise.
        val gain = (24_500.0 / peak).coerceIn(1.0, 2.5)
        if (gain > 1.05) {
            for (i in mono.indices) {
                mono[i] = (mono[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        PcmCue(sampleRate = sampleRate, samples = mono)
    }.getOrNull()

    private fun synthesizeChimePcm(event: MeshStatusEvent, sampleRate: Int): ShortArray {
        val tones: List<Pair<Double, Int>> = when (event) {
            MeshStatusEvent.OFFLINE_ACTIVE -> listOf(587.33 to 90, 440.0 to 130)      // calm downward 2-tone
            MeshStatusEvent.ONLINE_RECOVERED -> listOf(523.25 to 90, 783.99 to 130)  // bright upward 2-tone
            MeshStatusEvent.STARTING_OFFLINE -> listOf(587.33 to 100)
            MeshStatusEvent.STARTING_ONLINE -> listOf(659.25 to 100)
            MeshStatusEvent.WIFI_OFF, MeshStatusEvent.LINK_FAILED -> listOf(420.0 to 120, 330.0 to 160)
        }
        val gapSamples = (sampleRate * 25) / 1000
        val totalSamples = tones.sumOf { (sampleRate * it.second) / 1000 } + gapSamples * (tones.size - 1).coerceAtLeast(0)
        val out = ShortArray(totalSamples)
        var cursor = 0
        for ((idx, tone) in tones.withIndex()) {
            val (freqHz, ms) = tone
            val count = (sampleRate * ms) / 1000
            val ramp = (count / 6).coerceAtLeast(1)
            for (i in 0 until count) {
                val env = when {
                    i < ramp -> 0.5 * (1.0 - cos(PI * i / ramp))
                    i >= count - ramp -> 0.5 * (1.0 - cos(PI * (count - i) / ramp))
                    else -> 1.0
                }
                val wave = sin(2.0 * PI * freqHz * i / sampleRate)
                out[cursor + i] = (wave * env * 12_000.0).toInt().toShort()
            }
            cursor += count
            if (idx < tones.lastIndex) cursor += gapSamples
        }
        return out
    }

    private fun shouldUseVoiceCommunicationAttributes(): Boolean {
        val am = audioManager ?: return false
        val mode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        if (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL) return true
        @Suppress("DEPRECATION")
        if (runCatching { am.isBluetoothScoOn }.getOrDefault(false)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commType = runCatching { am.communicationDevice?.type }.getOrNull()
            if (commType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                commType == AudioDeviceInfo.TYPE_BLE_HEADSET
            ) return true
        }
        return false
    }

    private suspend fun playPcmSamples(samples: ShortArray, sampleRate: Int) {
        if (samples.isEmpty() || released.get()) return
        val useCommAttrs = shouldUseVoiceCommunicationAttributes()
        val attrs = (if (useCommAttrs) commAudioAttributes else navAudioAttributes) ?: return
        val minBuf = runCatching {
            AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        }.getOrDefault(-1)
        if (minBuf <= 0) return

        val pcmBytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            pcmBytes[i * 2] = (v and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        val useStatic = pcmBytes.size in minBuf..(sampleRate * 2 * 10)
        val bufSize = if (useStatic) pcmBytes.size else maxOf(minBuf * 2, pcmBytes.size.coerceAtMost(sampleRate * 2))

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(if (useStatic) AudioTrack.MODE_STATIC else AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return
        }

        acquireDuckFocus(attrs)
        synchronized(trackLock) {
            if (released.get()) {
                runCatching { track.release() }
                abandonDuckFocus()
                return
            }
            activeTrack = track
        }
        try {
            val writeStartNs = System.nanoTime()
            var written = 0
            if (useStatic) {
                while (written < pcmBytes.size && !released.get()) {
                    val n = track.write(pcmBytes, written, pcmBytes.size - written)
                    if (n <= 0) break
                    written += n
                }
                if (written <= 0 || released.get()) return
                track.play()
            } else {
                track.play()
                while (written < pcmBytes.size && !released.get()) {
                    val n = track.write(pcmBytes, written, pcmBytes.size - written)
                    if (n <= 0) break
                    written += n
                }
                if (written <= 0 || released.get()) return
            }
            val totalDurationMs = (samples.size * 1000L) / sampleRate.coerceAtLeast(1)
            val deadlineMs = ((System.nanoTime() - writeStartNs) / 1_000_000L) + totalDurationMs + 800L
            // Poll actual hardware playback head position so BT SCO/speaker buffers finish draining completely.
            var elapsedMs = 0L
            while (!released.get() && elapsedMs < deadlineMs) {
                val head = runCatching { track.playbackHeadPosition }.getOrDefault(samples.size)
                if (head >= samples.size - (sampleRate / 40)) {
                    delay(100L)
                    break
                }
                delay(30L)
                elapsedMs += 30L
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
        } finally {
            val shouldRelease = synchronized(trackLock) {
                if (activeTrack === track) {
                    activeTrack = null
                    true
                } else {
                    false
                }
            }
            if (shouldRelease) {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.stop() }
                runCatching { track.release() }
            }
            abandonDuckFocus()
        }
    }

    private fun acquireDuckFocus(attrs: AudioAttributes) {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .build()
            focusRequest = req
            runCatching { am.requestAudioFocus(req) }
        } else {
            @Suppress("DEPRECATION")
            val stream = if (attrs.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_NOTIFICATION
            }
            @Suppress("DEPRECATION")
            runCatching {
                am.requestAudioFocus(null, stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        }
    }

    private fun abandonDuckFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { req -> runCatching { am.abandonAudioFocusRequest(req) } }
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(null) }
        }
        focusRequest = null
    }

    private fun leInt(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun leShort(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun leShortSigned(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) or (b[o + 1].toInt() shl 8)).toShort().toInt()

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        synchronized(queueLock) { cueDeque.clear() }
        cueWake.close()
        ttsInitDeferred.complete(false)
        workerJob?.cancel()
        workerJob = null
        synchronized(trackLock) {
            activeTrack?.let { tr ->
                runCatching { tr.stop() }
                runCatching { tr.release() }
            }
            activeTrack = null
        }
        synthWaiters.values.forEach { it.complete(false) }
        synthWaiters.clear()
        abandonDuckFocus()
        runCatching { scope.cancel() }
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        offlineTtsReady = false
    }
}
