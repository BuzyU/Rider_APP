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
import android.speech.tts.Voice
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.ridervoice.announcements.AnnouncementEvent
import com.ridervoice.announcements.AnnouncementPhrases
import com.ridervoice.announcements.LocalizedAnnouncementSink
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import com.ridervoice.announcements.AnnouncementChime
import com.ridervoice.announcements.AnnouncementCueSink
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

interface MeshAudioCuePlayer : AnnouncementCueSink {
    fun refreshLanguage() {}
    val missingTtsLanguageCode: StateFlow<String?>
        get() = NO_MISSING_TTS_LANGUAGE

    fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean)
    fun playCue(
        event: MeshStatusEvent,
        spokenText: String,
        fallbackEnglishText: String,
        isDeafened: Boolean
    ) {
        playCue(event, spokenText, isDeafened)
    }
    override fun playAnnouncement(
        priority: Int,
        chime: AnnouncementChime,
        spokenText: String,
        fallbackEnglishText: String,
        isDeafened: Boolean
    ) {
        val mapped = when (chime) {
            AnnouncementChime.SWITCH_OFFLINE -> MeshStatusEvent.OFFLINE_ACTIVE
            AnnouncementChime.SWITCH_ONLINE -> MeshStatusEvent.ONLINE_RECOVERED
            AnnouncementChime.CONNECTION_LOST, AnnouncementChime.SOS_URGENT -> MeshStatusEvent.LINK_FAILED
            else -> MeshStatusEvent.STARTING_ONLINE
        }
        playCue(mapped, spokenText, fallbackEnglishText, isDeafened)
    }
    override fun warmUp(phrases: List<String>) {}
    fun release() {}

    companion object {
        private val NO_MISSING_TTS_LANGUAGE: StateFlow<String?> = MutableStateFlow(null)
    }
}

object NoOpMeshAudioCuePlayer : MeshAudioCuePlayer {
    override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) {}
}

class AndroidMeshAudioCuePlayer(
    private val context: Context,
    private val preferredLanguageProvider: () -> String = { "system" },
    private val volumeProvider: () -> Float = { 0.85f },
    private val onPlaybackActiveChanged: ((Boolean) -> Unit)? = null,
    private val isConnectionCueAllowedProvider: () -> Boolean = { true }
) : MeshAudioCuePlayer, LocalizedAnnouncementSink {
    private val speechLock = Mutex()
    private data class PcmCue(
        val sampleRate: Int,
        val samples: ShortArray
    )

    internal data class CueRequest(
        val event: MeshStatusEvent?,
        val chime: AnnouncementChime,
        val priority: Int,
        val spokenText: String,
        val fallbackEnglishText: String,
        val enqueuedAtMs: Long,
        val announcement: AnnouncementEvent? = null
    ) {
        val statusKey: String? get() = when (announcement) {
            AnnouncementEvent.SwitchedToOnline, AnnouncementEvent.SwitchedToOffline,
            AnnouncementEvent.ConnectionLost, AnnouncementEvent.ConnectionRestored -> "connection"
            AnnouncementEvent.GpsLost, AnnouncementEvent.GpsRestored -> "gps"
            is AnnouncementEvent.RiderJoined, is AnnouncementEvent.RiderDisconnected ->
                announcement.subjectKey().takeIf { it.isNotBlank() }?.let { "peer:$it" }
            is AnnouncementEvent.MicStateChanged -> "mic"
            is AnnouncementEvent.BluetoothChanged -> "headset"
            else -> null
        }
    }

    /**
     * Pure-Kotlin bounded priority queue for audio cues.
     * P0 SOS always preempts to the head of the queue; lower priorities insert in order and evict lowest-priority tail on overflow.
     */
    internal class CuePriorityQueue(
        private val maxSize: Int = 8,
        private val deque: ArrayDeque<CueRequest> = ArrayDeque()
    ) {

        val size: Int get() = deque.size

        fun supersedes(req: CueRequest): Boolean = req.statusKey?.let { key ->
            deque.any { it.statusKey == key }
        } == true

        fun enqueue(req: CueRequest) {
            req.statusKey?.let { key -> deque.removeAll { it.statusKey == key } }
            if (req.event == MeshStatusEvent.OFFLINE_ACTIVE) {
                deque.removeAll { it.event == MeshStatusEvent.STARTING_OFFLINE }
            } else if (req.event == MeshStatusEvent.ONLINE_RECOVERED) {
                deque.removeAll { it.event == MeshStatusEvent.STARTING_ONLINE }
            }
            if (req.priority == 0) {
                while (deque.size >= maxSize) {
                    deque.removeLast()
                }
                deque.addFirst(req)
            } else {
                while (deque.size >= maxSize) {
                    val dropIdx = deque.indexOfLast { it.priority >= req.priority }
                    if (dropIdx >= 0) {
                        deque.removeAt(dropIdx)
                    } else {
                        // Queue is full of strictly higher-priority alerts (e.g. P0 SOS / P1 Critical);
                        // never evict higher-priority alerts for a lower-priority cue.
                        return
                    }
                }
                val insertAt = deque.indexOfFirst { it.priority > req.priority }
                if (insertAt >= 0) deque.add(insertAt, req) else deque.addLast(req)
            }
        }

        fun pollFirst(): CueRequest? = if (deque.isEmpty()) null else deque.removeFirst()

        fun clear() = deque.clear()
    }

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
    @Volatile private var riderVoiceAvailable: Boolean = false
    @Volatile private var activeTtsLanguage: String = resolvePreferredLocale(preferredLanguageProvider()).language
    @Volatile private var configuredPrefLanguage: String = resolvePreferredLocale(preferredLanguageProvider()).language
    private val _missingTtsLanguageCode = MutableStateFlow<String?>(null)
    override val missingTtsLanguageCode: StateFlow<String?> = _missingTtsLanguageCode.asStateFlow()
    @Volatile private var ttsInitDeferred = CompletableDeferred<Boolean>()
    @Volatile private var lastTtsInitMs: Long = 0L
    private val ttsInitLock = Any()
    private val trackLock = Any()
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var focusRequest: AudioFocusRequest? = null
    private val released = AtomicBoolean(false)

    private val cueCache = ConcurrentHashMap<String, PcmCue>()
    private val synthWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val queueLock = Any()
    private val cueDeque = ArrayDeque<CueRequest>()
    private val cueQueue = CuePriorityQueue(maxSize = 8, deque = cueDeque)
    private val cueWake = Channel<Unit>(capacity = Channel.CONFLATED)
    private var workerJob: Job? = null

    companion object {
        // Static tracks enter INITIALIZED only after the first PCM write.
        internal fun canWriteTrack(state: Int, static: Boolean) =
            state == AudioTrack.STATE_INITIALIZED || (static && state == AudioTrack.STATE_NO_STATIC_DATA)

        private fun Voice.isInstalledOffline(): Boolean =
            !isNetworkConnectionRequired && features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true

        internal fun offlineVoice(voices: Collection<Voice>, language: String): Voice? =
            voices.firstOrNull { it.locale.language == language && it.locale.country == "IN" && it.isInstalledOffline() }
                ?: voices.firstOrNull { it.locale.language == language && it.isInstalledOffline() }
                ?: voices.firstOrNull { it.locale.language == "en" && it.isInstalledOffline() }

        fun resolvePreferredLocale(appLanguagePref: String?): Locale {
            return when (appLanguagePref?.trim()?.lowercase(Locale.ROOT)) {
                "en" -> Locale.ENGLISH
                "hi" -> Locale("hi", "IN")
                "mr" -> Locale("mr", "IN")
                else -> Locale.getDefault()
            }
        }
    }

    init {
        initTts()
        workerJob = scope.launch {
            while (!released.get()) {
                val req = synchronized(queueLock) {
                    cueQueue.pollFirst()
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
        val deferred = CompletableDeferred<Boolean>()
        synchronized(ttsInitLock) {
            if (released.get()) {
                deferred.complete(false)
                ttsInitDeferred = deferred
                return
            }
            lastTtsInitMs = System.currentTimeMillis()
            ttsInitDeferred = deferred
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            offlineTtsReady = false
            riderVoiceAvailable = false
        }
        runCatching {
            var created: TextToSpeech? = null
            created = TextToSpeech(appContext) { status ->
                if (status != TextToSpeech.SUCCESS || released.get() || ttsInitDeferred !== deferred) {
                    deferred.complete(false)
                    return@TextToSpeech
                }
                val engine = created ?: tts ?: run {
                    deferred.complete(false)
                    return@TextToSpeech
                }
                tts = engine
                runCatching { engine.setSpeechRate(1.0f) }
                val targetLocale = resolvePreferredLocale(preferredLanguageProvider())
                configuredPrefLanguage = targetLocale.language
                val langRes = applyTtsLocale(engine, targetLocale)
                val selectedVoice = runCatching { engine.voice }.getOrNull()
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
                val usable = langRes >= TextToSpeech.LANG_AVAILABLE || selectedVoice != null
                offlineTtsReady = usable
                deferred.complete(usable)
            }
            if (tts == null && created != null && !released.get()) {
                tts = created
            }
        }.onFailure {
            deferred.complete(false)
        }
    }

    private fun applyTtsLocale(engine: TextToSpeech, targetLocale: Locale): Int {
        var langRes = runCatching { engine.setLanguage(targetLocale) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
        var selectedVoice = runCatching { engine.voice }.getOrNull()
        if (langRes < TextToSpeech.LANG_AVAILABLE || selectedVoice?.isInstalledOffline() != true ||
            selectedVoice.locale.language != targetLocale.language
        ) {
            val voices = runCatching { engine.voices }.getOrNull().orEmpty()
            val preferredVoice = offlineVoice(voices, targetLocale.language)
            if (preferredVoice != null) {
                // Calling setLanguage after setVoice can reselect a network-only default.
                if (runCatching { engine.setVoice(preferredVoice) }.getOrNull() == TextToSpeech.SUCCESS) {
                    langRes = TextToSpeech.LANG_AVAILABLE
                }
                selectedVoice = runCatching { engine.voice }.getOrNull()
            } else if (langRes < TextToSpeech.LANG_AVAILABLE) {
                langRes = runCatching { engine.setLanguage(Locale.US) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
                selectedVoice = runCatching { engine.voice }.getOrNull()
            }
        }
        activeTtsLanguage = runCatching {
            selectedVoice?.locale?.language ?: engine.language?.language
        }.getOrNull() ?: targetLocale.language
        riderVoiceAvailable = selectedVoice?.isInstalledOffline() == true &&
            (activeTtsLanguage == targetLocale.language || activeTtsLanguage == "en")
        val wantsLocalizedIndianPack = targetLocale.language == "hi" || targetLocale.language == "mr"
        _missingTtsLanguageCode.value = if (
            wantsLocalizedIndianPack &&
            (!riderVoiceAvailable || activeTtsLanguage != targetLocale.language)
        ) {
            targetLocale.language
        } else {
            null
        }
        return langRes
    }

    override fun refreshLanguage() {
        scope.launch {
            awaitSpeechEngine()
            speechLock.withLock { ensurePreferredLanguageApplied(force = true) }
        }
    }

    private fun ensurePreferredLanguageApplied(force: Boolean = false) {
        val targetLocale = resolvePreferredLocale(preferredLanguageProvider())
        if (!force && targetLocale.language == configuredPrefLanguage && _missingTtsLanguageCode.value == null) return
        configuredPrefLanguage = targetLocale.language
        cueCache.clear()
        val engine = tts ?: return
        if (offlineTtsReady) {
            applyTtsLocale(engine, targetLocale)
        }
    }

    override fun warmUp(phrases: List<String>) {
        if (released.get() || phrases.isEmpty()) return
        scope.launch {
            if (!offlineTtsReady && !ttsInitDeferred.isCompleted) {
                withTimeoutOrNull(4_000L) { ttsInitDeferred.await() }
            }
            val language = resolvePreferredLocale(preferredLanguageProvider()).language
            for (phrase in phrases.distinct()) {
                if (released.get()) break
                speechLock.withLock {
                    if (language != resolvePreferredLocale(preferredLanguageProvider()).language) return@launch
                    ensurePreferredLanguageApplied()
                    if (phrase.isNotBlank() && activeTtsLanguage == language && riderVoiceAvailable) {
                        getOrSynthesizeSpeech(phrase)
                    }
                }
            }
        }
    }

    override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) {
        playCue(event, spokenText, spokenText, isDeafened)
    }

    override fun playCue(
        event: MeshStatusEvent,
        spokenText: String,
        fallbackEnglishText: String,
        isDeafened: Boolean
    ) {
        if (isDeafened || released.get() || !isConnectionCueAllowedProvider()) return
        val chime = when (event) {
            MeshStatusEvent.OFFLINE_ACTIVE -> AnnouncementChime.SWITCH_OFFLINE
            MeshStatusEvent.ONLINE_RECOVERED -> AnnouncementChime.SWITCH_ONLINE
            MeshStatusEvent.STARTING_OFFLINE -> AnnouncementChime.SWITCH_OFFLINE
            MeshStatusEvent.STARTING_ONLINE -> AnnouncementChime.SWITCH_ONLINE
            MeshStatusEvent.WIFI_OFF, MeshStatusEvent.LINK_FAILED -> AnnouncementChime.CONNECTION_LOST
        }
        enqueueRequest(
            CueRequest(
                event = event,
                chime = chime,
                priority = 1,
                spokenText = spokenText,
                fallbackEnglishText = fallbackEnglishText.ifBlank { spokenText },
                enqueuedAtMs = System.currentTimeMillis()
            )
        )
    }

    override fun playAnnouncement(
        priority: Int,
        chime: AnnouncementChime,
        spokenText: String,
        fallbackEnglishText: String,
        isDeafened: Boolean
    ) {
        if (isDeafened || released.get()) return
        val req = CueRequest(
            event = null,
            chime = chime,
            priority = priority.coerceIn(0, 3),
            spokenText = spokenText,
            fallbackEnglishText = fallbackEnglishText.ifBlank { spokenText },
            enqueuedAtMs = System.currentTimeMillis()
        )
        if (req.priority == 0) {
            interruptActivePlayback()
        }
        enqueueRequest(req)
    }

    override fun enqueueEvent(event: AnnouncementEvent) {
        if (released.get()) return
        val (text, english) = AnnouncementPhrases.render(event, preferredLanguageProvider())
        if (event.priority.level == 0) interruptActivePlayback()
        enqueueRequest(CueRequest(null, event.chime, event.priority.level, text, english,
            System.currentTimeMillis(), event))
    }

    private fun enqueueRequest(req: CueRequest) {
        synchronized(queueLock) {
            cueQueue.enqueue(req)
        }
        cueWake.trySend(Unit)
    }

    private fun interruptActivePlayback() {
        synchronized(trackLock) {
            activeTrack?.let { tr ->
                runCatching { tr.pause() }
                runCatching { tr.flush() }
                runCatching { tr.stop() }
            }
        }
        runCatching { tts?.stop() }
    }

    private fun resolveTextForVoice(req: CueRequest): String {
        val preferredLang = resolvePreferredLocale(preferredLanguageProvider()).language
        val ttsLang = activeTtsLanguage
        req.announcement?.let {
            val (localized, english) = AnnouncementPhrases.render(it, preferredLang)
            return if (ttsLang == preferredLang) localized else english
        }
        return if (ttsLang.isNotBlank() && preferredLang.isNotBlank() && ttsLang != preferredLang && ttsLang == Locale.ENGLISH.language) {
            req.fallbackEnglishText.ifBlank { req.spokenText }
        } else {
            req.spokenText.ifBlank { req.fallbackEnglishText }
        }
    }

    private fun obsolete(req: CueRequest): Boolean =
        req.statusKey != null && (System.currentTimeMillis() - req.enqueuedAtMs > 12_000L ||
            synchronized(queueLock) { cueQueue.supersedes(req) })

    private suspend fun processCue(req: CueRequest) {
        if (obsolete(req)) return
        // Allow AudioManager / BT HFP SCO time to settle across LiveKit <-> Mesh handoff.
        val useComm = shouldUseVoiceCommunicationAttributes()
        val settleMs = when {
            req.priority == 0 -> 0L // SOS preempts immediately with zero artificial delay
            req.event in setOf(
                MeshStatusEvent.STARTING_OFFLINE,
                MeshStatusEvent.OFFLINE_ACTIVE,
                MeshStatusEvent.STARTING_ONLINE,
                MeshStatusEvent.ONLINE_RECOVERED
            ) && useComm -> 450L
            req.event in setOf(MeshStatusEvent.OFFLINE_ACTIVE, MeshStatusEvent.ONLINE_RECOVERED) -> 280L
            req.event in setOf(MeshStatusEvent.STARTING_OFFLINE, MeshStatusEvent.STARTING_ONLINE) -> 120L
            else -> 60L
        }
        if (settleMs > 0L) delay(settleMs)
        if (released.get()) return

        // Wait for the engine before choosing between localized speech and the English fallback.
        awaitSpeechEngine()
        val (textToSpeak, speech) = speechLock.withLock {
            if (obsolete(req)) return
            ensurePreferredLanguageApplied()
            // Never submit names to network-only voices. An installed English voice can
            // still read the translated fallback while an Indian pack is being installed.
            val text = if (riderVoiceAvailable) resolveTextForVoice(req) else ""
            text to if (text.isBlank()) null else getOrSynthesizeSpeech(text)
        }
        if (obsolete(req)) return
        val sampleRate = speech?.sampleRate ?: 16_000
        val chime = if (req.event != null) {
            synthesizeChimePcm(req.event, sampleRate)
        } else {
            synthesizeAnnouncementChimePcm(req.chime, sampleRate)
        }
        val leadPad = ShortArray((sampleRate * if (useComm) 220 else 70) / 1000)
        val gapPad = ShortArray((sampleRate * 90) / 1000)
        val trailPad = ShortArray((sampleRate * if (useComm) 320 else 140) / 1000)

        val speechSamples = speech?.samples ?: ShortArray(0)
        val totalLen = leadPad.size + chime.size + gapPad.size + speechSamples.size + trailPad.size
        val combined = ShortArray(totalLen)
        var offset = leadPad.size
        System.arraycopy(chime, 0, combined, offset, chime.size)
        offset += chime.size + gapPad.size
        if (speechSamples.isNotEmpty()) {
            System.arraycopy(speechSamples, 0, combined, offset, speechSamples.size)
        }
        val vol = if (req.priority == 0) 1.0f else volumeProvider().coerceIn(0.2f, 1.0f)
        if (vol < 0.99f) {
            for (i in combined.indices) {
                combined[i] = (combined[i] * vol).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        val played = playPcmSamples(combined, sampleRate)
        if ((!played || speechSamples.isEmpty()) && textToSpeak.isNotBlank() && !released.get()) {
            speechLock.withLock {
                if (!obsolete(req)) {
                    ensurePreferredLanguageApplied()
                    if (riderVoiceAvailable) speakDirectFallback(resolveTextForVoice(req), vol)
                }
            }
        }
    }

    private suspend fun awaitSpeechEngine() {
        if (!offlineTtsReady) {
            if (!ttsInitDeferred.isCompleted) {
                withTimeoutOrNull(2_200L) { ttsInitDeferred.await() }
            } else if ((System.currentTimeMillis() - lastTtsInitMs) >= 15_000L) {
                initTts()
                withTimeoutOrNull(2_200L) { ttsInitDeferred.await() }
            }
        }
    }

    private suspend fun getOrSynthesizeSpeech(text: String): PcmCue? {
        val cacheKey = "${activeTtsLanguage}:$text"
        cueCache[cacheKey]?.let { return it }
        val engine = tts
        if (!offlineTtsReady || engine == null) return null

        val outFile = runCatching {
            File(appContext.cacheDir, "rv_cue_${System.nanoTime()}.wav")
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

        val done = withTimeoutOrNull(2_500L) { deferred.await() } == true
        synthWaiters.remove(uttId)
        if (!done || !outFile.exists()) {
            runCatching { outFile.delete() }
            return null
        }
        val decoded = decodeNormalizedPcmWav(outFile)
        runCatching { outFile.delete() }
        if (decoded != null) {
            if (cueCache.size >= 48) {
                cueCache.clear()
            }
            cueCache[cacheKey] = decoded
        }
        return decoded
    }

    private suspend fun speakDirectFallback(text: String, volume: Float = 1.0f) {
        val engine = tts ?: return
        if (!offlineTtsReady || released.get()) return
        val attrs = (if (shouldUseVoiceCommunicationAttributes()) commAudioAttributes else navAudioAttributes)
        val uttId = "rv_direct_${System.nanoTime()}"
        val deferred = CompletableDeferred<Boolean>()
        synthWaiters[uttId] = deferred
        if (attrs != null) {
            runCatching { engine.setAudioAttributes(attrs) }
            acquireDuckFocus(attrs)
        }
        onPlaybackActiveChanged?.invoke(true)
        try {
            val ok = runCatching {
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.2f, 1.0f))
                }
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId) == TextToSpeech.SUCCESS
            }.getOrDefault(false)
            if (ok) {
                withTimeoutOrNull(3_500L) { deferred.await() }
            }
        } finally {
            onPlaybackActiveChanged?.invoke(false)
            synthWaiters.remove(uttId)
            abandonDuckFocus()
        }
    }

    private fun decodeNormalizedPcmWav(file: File): PcmCue? = runCatching {
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return null

        var audioFormat = 1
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
                    audioFormat = leShort(bytes, pos)
                    channels = leShort(bytes, pos + 2).coerceAtLeast(1)
                    sampleRate = leInt(bytes, pos + 4).coerceIn(8_000, 48_000)
                    bitsPerSample = leShort(bytes, pos + 14)
                    if (audioFormat == 0xFFFE && chunkSize >= 40) {
                        audioFormat = leShort(bytes, pos + 24)
                    }
                    if (audioFormat != 1 && audioFormat != 3) return null
                }
                "data" -> {
                    dataStart = pos
                    dataLen = chunkSize
                    break
                }
            }
            pos += chunkSize + (chunkSize and 1)
        }
        val bytesPerSample = bitsPerSample / 8
        if (dataStart < 0 || dataLen < bytesPerSample || bytesPerSample <= 0) return null
        if (!(audioFormat == 1 && (bitsPerSample == 8 || bitsPerSample == 16 || bitsPerSample == 24)) &&
            !(audioFormat == 3 && bitsPerSample == 32)
        ) return null

        val frameStride = channels * bytesPerSample
        val totalFrames = dataLen / frameStride
        if (totalFrames <= 0) return null
        val mono = ShortArray(totalFrames)
        var peak = 1
        for (frameIdx in 0 until totalFrames) {
            var sum = 0L
            for (ch in 0 until channels) {
                val idx = dataStart + frameIdx * frameStride + ch * bytesPerSample
                val sample = when {
                    audioFormat == 3 && bitsPerSample == 32 -> {
                        val f = Float.fromBits(leInt(bytes, idx)).coerceIn(-1f, 1f)
                        (f * 32767f).toInt()
                    }
                    bitsPerSample == 8 -> ((bytes[idx].toInt() and 0xFF) - 128) shl 8
                    bitsPerSample == 24 -> {
                        val b0 = bytes[idx].toInt() and 0xFF
                        val b1 = bytes[idx + 1].toInt() and 0xFF
                        val b2 = bytes[idx + 2].toInt()
                        val v24 = (b0 or (b1 shl 8) or (b2 shl 16))
                        (v24 shr 8)
                    }
                    else -> leShortSigned(bytes, idx)
                }
                sum += sample
            }
            val avg = (sum / channels).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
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

    private fun synthesizeAnnouncementChimePcm(chime: AnnouncementChime, sampleRate: Int): ShortArray {
        val tones: List<Pair<Double, Int>> = when (chime) {
            AnnouncementChime.SOS_URGENT -> listOf(880.0 to 110, 660.0 to 110, 880.0 to 130)
            AnnouncementChime.CONNECTION_LOST -> listOf(420.0 to 110, 330.0 to 150)
            AnnouncementChime.CONNECTION_RESTORED -> listOf(523.25 to 90, 783.99 to 130)
            AnnouncementChime.SWITCH_OFFLINE -> listOf(587.33 to 90, 440.0 to 130)
            AnnouncementChime.SWITCH_ONLINE -> listOf(523.25 to 90, 783.99 to 130)
            AnnouncementChime.RIDER_EVENT -> listOf(587.33 to 65, 880.0 to 85)
            AnnouncementChime.RIDER_DISCONNECT -> listOf(880.0 to 65, 587.33 to 85)
            AnnouncementChime.NAVIGATION -> listOf(659.25 to 80, 783.99 to 90)
            AnnouncementChime.SYSTEM_INFO -> listOf(523.25 to 75)
        }
        return renderToneSequence(tones, sampleRate)
    }

    private fun synthesizeChimePcm(event: MeshStatusEvent, sampleRate: Int): ShortArray {
        val tones: List<Pair<Double, Int>> = when (event) {
            MeshStatusEvent.OFFLINE_ACTIVE -> listOf(587.33 to 90, 440.0 to 130)      // calm downward 2-tone
            MeshStatusEvent.ONLINE_RECOVERED -> listOf(523.25 to 90, 783.99 to 130)  // bright upward 2-tone
            MeshStatusEvent.STARTING_OFFLINE -> listOf(587.33 to 100)
            MeshStatusEvent.STARTING_ONLINE -> listOf(659.25 to 100)
            MeshStatusEvent.WIFI_OFF, MeshStatusEvent.LINK_FAILED -> listOf(420.0 to 120, 330.0 to 160)
        }
        return renderToneSequence(tones, sampleRate)
    }

    private fun renderToneSequence(tones: List<Pair<Double, Int>>, sampleRate: Int): ShortArray {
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

    private suspend fun playPcmSamples(samples: ShortArray, sampleRate: Int): Boolean {
        if (samples.isEmpty() || released.get()) return false
        val useCommAttrs = shouldUseVoiceCommunicationAttributes()
        val attrs = (if (useCommAttrs) commAudioAttributes else navAudioAttributes) ?: return false
        val minBuf = runCatching {
            AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        }.getOrDefault(-1)
        if (minBuf <= 0) return false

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
        }.getOrNull() ?: return false

        if (!canWriteTrack(track.state, useStatic)) {
            runCatching { track.release() }
            return false
        }

        acquireDuckFocus(attrs)
        onPlaybackActiveChanged?.invoke(true)
        synchronized(trackLock) {
            if (released.get()) {
                runCatching { track.release() }
                onPlaybackActiveChanged?.invoke(false)
                abandonDuckFocus()
                return false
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
                if (written != pcmBytes.size || released.get()) return false
                track.play()
            } else {
                track.play()
                while (written < pcmBytes.size && !released.get()) {
                    val n = track.write(pcmBytes, written, pcmBytes.size - written)
                    if (n <= 0) break
                    written += n
                }
                if (written <= 0 || released.get()) return false
            }
            val totalDurationMs = (samples.size * 1000L) / sampleRate.coerceAtLeast(1)
            val deadlineMs = ((System.nanoTime() - writeStartNs) / 1_000_000L) + totalDurationMs + 800L
            // Poll actual hardware playback head position so BT SCO/speaker buffers finish draining completely.
            var elapsedMs = 0L
            while (!released.get() && elapsedMs < deadlineMs) {
                val head = runCatching { track.playbackHeadPosition }.getOrDefault(samples.size)
                if (head >= samples.size) {
                    delay(120L)
                    break
                }
                delay(30L)
                elapsedMs += 30L
            }
            return true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return false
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
            onPlaybackActiveChanged?.invoke(false)
            abandonDuckFocus()
        }
    }

    private fun acquireDuckFocus(attrs: AudioAttributes) {
        // Avoid double-ducking when software ducking callback already attenuates active playback
        if (onPlaybackActiveChanged != null) return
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
        synchronized(queueLock) { cueQueue.clear() }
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
