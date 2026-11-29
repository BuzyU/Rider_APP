package com.ridervoice.mesh.notification

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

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
    private val appContext = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var offlineTtsReady: Boolean = false
    @Volatile private var lastEvent: MeshStatusEvent? = null
    @Volatile private var currentUtteranceId: String? = null
    private val activeUtterances = AtomicInteger(0)
    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var focusReleaseJob: Job? = null

    init {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts ?: return@TextToSpeech
                    runCatching { engine.setAudioAttributes(navAudioAttributes) }
                    runCatching { engine.setSpeechRate(1.05f) }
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
                            override fun onDone(utteranceId: String?) = onUtteranceFinished(utteranceId)
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) = onUtteranceFinished(utteranceId)
                            override fun onError(utteranceId: String?, errorCode: Int) = onUtteranceFinished(utteranceId)
                            override fun onStop(utteranceId: String?, interrupted: Boolean) = onUtteranceFinished(utteranceId)
                        })
                    }
                    val supportsOffline = langRes >= TextToSpeech.LANG_AVAILABLE ||
                        (selectedVoice != null && !selectedVoice.isNetworkConnectionRequired)
                    offlineTtsReady = supportsOffline
                }
            }
        }
    }

    private fun acquireDuckFocus() {
        val am = audioManager ?: return
        focusReleaseJob?.cancel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = navAudioAttributes
            if (attrs != null) {
                val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                    .also { focusRequest = it }
                runCatching { am.requestAudioFocus(req) }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_NOTIFICATION,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        }
        focusReleaseJob = scope.launch {
            delay(5_000L)
            activeUtterances.set(0)
            abandonDuckFocus()
        }
    }

    private fun onUtteranceFinished(utteranceId: String?) {
        // Ignore stale onStop/onError callbacks fired when QUEUE_FLUSH interrupts a previous utterance.
        val expected = currentUtteranceId
        if (utteranceId != null && expected != null && utteranceId != expected) {
            return
        }
        if (activeUtterances.decrementAndGet() <= 0) {
            activeUtterances.set(0)
            focusReleaseJob?.cancel()
            abandonDuckFocus()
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
    }

    override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) {
        if (isDeafened) return
        val toneType = when (event) {
            MeshStatusEvent.WIFI_OFF, MeshStatusEvent.LINK_FAILED -> ToneGenerator.TONE_PROP_NACK
            MeshStatusEvent.OFFLINE_ACTIVE -> ToneGenerator.TONE_PROP_BEEP2
            MeshStatusEvent.ONLINE_RECOVERED -> ToneGenerator.TONE_PROP_ACK
            MeshStatusEvent.STARTING_OFFLINE, MeshStatusEvent.STARTING_ONLINE -> ToneGenerator.TONE_PROP_BEEP
        }
        val toneMs = if (event == MeshStatusEvent.WIFI_OFF) 400 else 240
        val prevEvent = lastEvent
        lastEvent = event

        // Never truncate an in-progress "Switching..." announcement when the transition confirms shortly after.
        val isProgressiveConfirmation =
            (prevEvent == MeshStatusEvent.STARTING_OFFLINE && event == MeshStatusEvent.OFFLINE_ACTIVE) ||
            (prevEvent == MeshStatusEvent.STARTING_ONLINE && event == MeshStatusEvent.ONLINE_RECOVERED)
        val queueMode = if (isProgressiveConfirmation) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH

        val engine = tts
        @Suppress("DEPRECATION")
        val useVoiceStreamForBt = audioManager?.isBluetoothScoOn == true
        if (offlineTtsReady && engine != null) {
            val uttId = "rv_cue_${event.name}_${System.nanoTime()}"
            currentUtteranceId = uttId
            if (queueMode == TextToSpeech.QUEUE_FLUSH) {
                activeUtterances.set(1)
            } else {
                activeUtterances.incrementAndGet()
            }
            acquireDuckFocus()
            val spoke = runCatching {
                val bundle = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                    if (useVoiceStreamForBt) {
                        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_VOICE_CALL)
                    }
                }
                engine.speak(spokenText, queueMode, bundle, uttId) == TextToSpeech.SUCCESS
            }.getOrDefault(false)
            if (spoke) return
            onUtteranceFinished(uttId)
        }
        playGuidanceTone(toneType, toneMs)
    }

    private fun playGuidanceTone(toneType: Int, durationMs: Int) {
        @Suppress("DEPRECATION")
        val stream = if (audioManager?.isBluetoothScoOn == true) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
        runCatching {
            val tg = ToneGenerator(stream, 90)
            tg.startTone(toneType, durationMs)
            scope.launch {
                delay(durationMs.toLong() + 100L)
                runCatching { tg.release() }
            }
        }
    }

    override fun release() {
        runCatching { focusReleaseJob?.cancel() }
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
