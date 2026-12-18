package com.ridervoice.announcements

import com.ridervoice.security.SecurePreferences
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Distinct local chime contours played before spoken announcement phrases. */
enum class AnnouncementChime {
    SOS_URGENT,
    CONNECTION_LOST,
    CONNECTION_RESTORED,
    SWITCH_OFFLINE,
    SWITCH_ONLINE,
    RIDER_EVENT,
    RIDER_DISCONNECT,
    NAVIGATION,
    SYSTEM_INFO
}

/** Local-only audio cue output port implemented by [com.ridervoice.mesh.notification.AndroidMeshAudioCuePlayer]. */
interface AnnouncementCueSink {
    fun playAnnouncement(
        priority: Int,
        chime: AnnouncementChime,
        spokenText: String,
        fallbackEnglishText: String = spokenText,
        isDeafened: Boolean = false
    )
    fun warmUp(phrases: List<String>) {}
}

/** Retain the event so delayed speech uses the current language and most recent status. */
interface LocalizedAnnouncementSink {
    fun enqueueEvent(event: AnnouncementEvent)
}

/** Priority tiers: lower numeric value plays first; P0_SOS preempts active playback immediately. */
enum class AnnouncementPriority(val level: Int) {
    P0_SOS(0),
    P1_CRITICAL(1),
    P2_IMPORTANT(2),
    P3_INFO(3)
}

/** User-configurable announcement categories persisted in [SecurePreferences]. */
enum class AnnouncementCategory(val prefKey: String?) {
    SAFETY_SOS(null), // Safety SOS is always enabled unless master toggle is off; P0_SOS bypasses deafen
    CONNECTION(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_CONNECTION),
    RIDERS(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_RIDERS),
    NAVIGATION(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_NAVIGATION),
    SYSTEM(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_SYSTEM)
}

/** Exhaustive on-device voice announcement event catalog (no cloud APIs). */
sealed class AnnouncementEvent(
    val eventKey: String,
    val priority: AnnouncementPriority,
    val category: AnnouncementCategory,
    val chime: AnnouncementChime,
    val cooldownMs: Long
) {
    data class SosReceived(val riderName: String?) : AnnouncementEvent(
        "sos_received", AnnouncementPriority.P0_SOS, AnnouncementCategory.SAFETY_SOS, AnnouncementChime.SOS_URGENT, 3_000L
    )
    object SosSent : AnnouncementEvent(
        "sos_sent", AnnouncementPriority.P0_SOS, AnnouncementCategory.SAFETY_SOS, AnnouncementChime.SOS_URGENT, 3_000L
    )

    // P1: Connection, Switching, GPS, Critical Own Battery
    object ConnectionLost : AnnouncementEvent(
        "conn_lost", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.CONNECTION, AnnouncementChime.CONNECTION_LOST, 12_000L
    )
    object ConnectionRestored : AnnouncementEvent(
        "conn_restored", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.CONNECTION, AnnouncementChime.CONNECTION_RESTORED, 10_000L
    )
    object SwitchedToOffline : AnnouncementEvent(
        "switch_offline", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.CONNECTION, AnnouncementChime.SWITCH_OFFLINE, 8_000L
    )
    object SwitchedToOnline : AnnouncementEvent(
        "switch_online", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.CONNECTION, AnnouncementChime.SWITCH_ONLINE, 8_000L
    )
    object GpsLost : AnnouncementEvent(
        "gps_lost", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.CONNECTION, AnnouncementChime.CONNECTION_LOST, 30_000L
    )
    object GpsRestored : AnnouncementEvent(
        "gps_restored", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.CONNECTION, AnnouncementChime.CONNECTION_RESTORED, 15_000L
    )
    data class OwnBatteryCritical(val percent: Int) : AnnouncementEvent(
        "battery_critical", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.SYSTEM, AnnouncementChime.CONNECTION_LOST, 180_000L
    )
    data class OwnBatteryLow(val percent: Int) : AnnouncementEvent(
        "battery_low", AnnouncementPriority.P1_CRITICAL, AnnouncementCategory.SYSTEM, AnnouncementChime.SYSTEM_INFO, 300_000L
    )

    // P2: Rider membership, Audio/Bluetooth, Route Legs
    data class RiderJoined(val riderName: String?, val riderId: String? = null) : AnnouncementEvent(
        "rider_joined", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.RIDERS, AnnouncementChime.RIDER_EVENT, 8_000L
    )
    data class RiderDisconnected(val riderName: String?, val riderId: String? = null) : AnnouncementEvent(
        "rider_disconnected", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.RIDERS, AnnouncementChime.RIDER_DISCONNECT, 8_000L
    )
    data class BluetoothChanged(val connected: Boolean, val deviceName: String? = null) : AnnouncementEvent(
        if (connected) "bt_connected" else "bt_disconnected",
        AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.SYSTEM, AnnouncementChime.SYSTEM_INFO, 5_000L
    )
    data class MicStateChanged(val muted: Boolean) : AnnouncementEvent(
        if (muted) "mic_muted" else "mic_unmuted",
        AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.SYSTEM, AnnouncementChime.SYSTEM_INFO, 2_500L
    )
    object FeedbackMuted : AnnouncementEvent(
        "feedback_muted", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.SYSTEM, AnnouncementChime.SYSTEM_INFO, 5_000L
    )
    object RouteAtStart : AnnouncementEvent(
        "route_at_start", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.NAVIGATION, AnnouncementChime.NAVIGATION, 15_000L
    )
    object RouteLeg2Started : AnnouncementEvent(
        "route_leg2", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.NAVIGATION, AnnouncementChime.NAVIGATION, 15_000L
    )
    object RouteOffRoute : AnnouncementEvent(
        "route_off_route", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.NAVIGATION, AnnouncementChime.NAVIGATION, 20_000L
    )
    object RouteArrived : AnnouncementEvent(
        "route_arrived", AnnouncementPriority.P2_IMPORTANT, AnnouncementCategory.NAVIGATION, AnnouncementChime.NAVIGATION, 30_000L
    )

    // P3: Informational ride & invite lifecycle
    object RideStarted : AnnouncementEvent(
        "ride_started", AnnouncementPriority.P3_INFO, AnnouncementCategory.SYSTEM, AnnouncementChime.SYSTEM_INFO, 15_000L
    )
    object RideEnded : AnnouncementEvent(
        "ride_ended", AnnouncementPriority.P3_INFO, AnnouncementCategory.SYSTEM, AnnouncementChime.SYSTEM_INFO, 15_000L
    )
    data class InviteReceived(val hostName: String?) : AnnouncementEvent(
        "invite_received", AnnouncementPriority.P3_INFO, AnnouncementCategory.RIDERS, AnnouncementChime.SYSTEM_INFO, 10_000L
    )

    fun subjectKey(): String = when (this) {
        is SosReceived -> riderName.orEmpty().lowercase(Locale.ROOT)
        is RiderJoined -> riderId ?: riderName.orEmpty().lowercase(Locale.ROOT)
        is RiderDisconnected -> riderId ?: riderName.orEmpty().lowercase(Locale.ROOT)
        is InviteReceived -> hostName.orEmpty().lowercase(Locale.ROOT)
        else -> ""
    }
}

/**
 * Cleans arbitrary user handles/display names for natural offline TTS pronunciation.
 * Strips emojis, symbols, URLs, numeric tags (#1234), splits camelCase/snake_case,
 * and falls back to localized "A rider" when unpronounceable.
 */
object RiderNamePronouncer {
    private val URL_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val TRAILING_TAG_REGEX = Regex("[#_\\-\\s]*\\d{2,}$")
    // Keep vowel signs and viramas in Devanagari names, but drop emoji variation selectors.
    private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{M}\\p{N}\\s]+|[\\uFE0E\\uFE0F]")
    private val CAMEL_SPLIT_REGEX = Regex("(?<=[\\p{Ll}])(?=[\\p{Lu}])")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    fun sanitize(rawName: String?, langCode: String): String {
        val fallback = when (langCode) {
            "hi" -> "एक राइडर"
            "mr" -> "एक रायडर"
            else -> "A rider"
        }
        val input = rawName?.trim().orEmpty()
        if (input.isBlank()) return fallback

        val cleaned = input
            .replace(URL_REGEX, " ")
            .removePrefix("@")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(CAMEL_SPLIT_REGEX, " ")
            .replace(TRAILING_TAG_REGEX, "")
            .replace(NON_WORD_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        val hasLetter = cleaned.any { Character.isLetter(it) }
        if (!hasLetter || cleaned.length < 2) return fallback
        return if (cleaned.length > 24) cleaned.substring(0, 24).trimEnd() else cleaned
    }
}

/** Localized phrase renderer across English (`en`), Hindi (`hi`), and Marathi (`mr`). */
object AnnouncementPhrases {

    fun render(event: AnnouncementEvent, langCode: String): Pair<String, String> {
        val normalizedLang = normalizeLang(langCode)
        val english = renderForLang(event, "en")
        val localized = if (normalizedLang == "en") english else renderForLang(event, normalizedLang)
        return localized to english
    }

    fun normalizeLang(appLanguagePref: String?): String {
        val pref = appLanguagePref?.trim()?.lowercase(Locale.ROOT)
        return when (pref) {
            "en", "hi", "mr" -> pref
            else -> when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
                "hi" -> "hi"
                "mr" -> "mr"
                else -> "en"
            }
        }
    }

    private fun renderForLang(event: AnnouncementEvent, lang: String): String {
        return when (event) {
            is AnnouncementEvent.SosReceived -> {
                val name = RiderNamePronouncer.sanitize(event.riderName, lang)
                when (lang) {
                    "hi" -> "आपातकालीन अलर्ट! $name को मदद की ज़रूरत है"
                    "mr" -> "आणीबाणीचा इशारा! $name यांना मदतीची गरज आहे"
                    else -> "Emergency SOS! $name needs help"
                }
            }
            AnnouncementEvent.SosSent -> when (lang) {
                "hi" -> "एसओएस अलर्ट काफिले को भेज दिया गया है"
                "mr" -> "एसओएस इशारा ताफ्याला पाठवला आहे"
                else -> "SOS alert sent to convoy"
            }
            AnnouncementEvent.ConnectionLost -> when (lang) {
                "hi" -> "कनेक्शन टूट गया है"
                "mr" -> "कनेक्शन तुटले आहे"
                else -> "Connection lost"
            }
            AnnouncementEvent.ConnectionRestored -> when (lang) {
                "hi" -> "कनेक्शन वापस आ गया है"
                "mr" -> "कनेक्शन पुन्हा जोडले गेले आहे"
                else -> "Connection restored"
            }
            AnnouncementEvent.SwitchedToOffline -> when (lang) {
                "hi" -> "ऑफ़लाइन इंटरकॉम चालू हो गया है"
                "mr" -> "ऑफलाइन इंटरकॉम सुरू झाले आहे"
                else -> "Switched to offline intercom"
            }
            AnnouncementEvent.SwitchedToOnline -> when (lang) {
                "hi" -> "ऑनलाइन आवाज़ वापस चालू हो गई है"
                "mr" -> "ऑनलाइन आवाज पुन्हा सुरू झाला आहे"
                else -> "Back on online voice"
            }
            AnnouncementEvent.GpsLost -> when (lang) {
                "hi" -> "जीपीएस सिग्नल खो गया है"
                "mr" -> "जीपीएस सिग्नल गेला आहे"
                else -> "GPS signal lost"
            }
            AnnouncementEvent.GpsRestored -> when (lang) {
                "hi" -> "जीपीएस सिग्नल वापस आ गया है"
                "mr" -> "जीपीएस सिग्नल पुन्हा मिळाला आहे"
                else -> "GPS signal restored"
            }
            is AnnouncementEvent.OwnBatteryCritical -> when (lang) {
                "hi" -> "बैटरी बहुत कम है, ${event.percent} प्रतिशत"
                "mr" -> "बॅटरी अत्यंत कमी आहे, ${event.percent} टक्के"
                else -> "Battery critical, ${event.percent} percent"
            }
            is AnnouncementEvent.OwnBatteryLow -> when (lang) {
                "hi" -> "बैटरी कम है, ${event.percent} प्रतिशत"
                "mr" -> "बॅटरी कमी आहे, ${event.percent} टक्के"
                else -> "Battery low, ${event.percent} percent"
            }
            is AnnouncementEvent.RiderJoined -> {
                val name = RiderNamePronouncer.sanitize(event.riderName, lang)
                when (lang) {
                    "hi" -> "$name वॉइस रूम में शामिल हुए"
                    "mr" -> "$name व्हॉइस रूममध्ये सामील झाले"
                    else -> "$name joined the voice room"
                }
            }
            is AnnouncementEvent.RiderDisconnected -> {
                val name = RiderNamePronouncer.sanitize(event.riderName, lang)
                when (lang) {
                    "hi" -> "$name का वॉइस रूम से कनेक्शन टूट गया है"
                    "mr" -> "$name यांचा व्हॉइस रूमशी संपर्क तुटला आहे"
                    else -> "$name disconnected from the voice room"
                }
            }
            is AnnouncementEvent.BluetoothChanged -> when {
                event.connected -> when (lang) {
                    "hi" -> "ब्लूटूथ हेडसेट जुड़ गया है"
                    "mr" -> "ब्लूटूथ हेडसेट जोडले गेले आहे"
                    else -> "Bluetooth headset connected"
                }
                else -> when (lang) {
                    "hi" -> "ब्लूटूथ हेडसेट हट गया है"
                    "mr" -> "ब्लूटूथ हेडसेट डिस्कनेक्ट झाले आहे"
                    else -> "Bluetooth headset disconnected"
                }
            }
            is AnnouncementEvent.MicStateChanged -> when {
                event.muted -> when (lang) {
                    "hi" -> "माइक म्यूट है"
                    "mr" -> "माइक म्यूट आहे"
                    else -> "Microphone muted"
                }
                else -> when (lang) {
                    "hi" -> "माइक चालू है"
                    "mr" -> "माइक सुरू आहे"
                    else -> "Microphone active"
                }
            }
            AnnouncementEvent.FeedbackMuted -> when (lang) {
                "hi" -> "फीडबैक मिला, माइक थोड़ी देर के लिए बंद है"
                "mr" -> "फीडबॅक आढळला, माइक थोड्या वेळासाठी बंद आहे"
                else -> "Audio feedback detected, mic paused briefly"
            }
            AnnouncementEvent.RouteAtStart -> when (lang) {
                "hi" -> "प्रारंभ बिंदु पर पहुंच गए"
                "mr" -> "प्रारंभ बिंदूवर पोहोचले"
                else -> "Arrived at starting point"
            }
            AnnouncementEvent.RouteLeg2Started -> when (lang) {
                "hi" -> "गंतव्य की ओर मार्ग शुरू"
                "mr" -> "गंतव्याकडे मार्ग सुरू"
                else -> "Navigating to destination"
            }
            AnnouncementEvent.RouteOffRoute -> when (lang) {
                "hi" -> "मार्ग से भटक गए, नया रास्ता खोज रहे हैं"
                "mr" -> "मार्गाबाहेर गेले, नवीन मार्ग शोधत आहे"
                else -> "Off route, recalculating"
            }
            AnnouncementEvent.RouteArrived -> when (lang) {
                "hi" -> "गंतव्य पर पहुंच गए"
                "mr" -> "गंतव्यावर पोहोचले"
                else -> "Arrived at destination"
            }
            AnnouncementEvent.RideStarted -> when (lang) {
                "hi" -> "राइड शुरू हो गई है"
                "mr" -> "राईड सुरू झाली आहे"
                else -> "Ride started"
            }
            AnnouncementEvent.RideEnded -> when (lang) {
                "hi" -> "राइड समाप्त हो गई है"
                "mr" -> "राईड संपली आहे"
                else -> "Ride ended"
            }
            is AnnouncementEvent.InviteReceived -> {
                val name = RiderNamePronouncer.sanitize(event.hostName, lang)
                when (lang) {
                    "hi" -> "$name ने राइड का निमंत्रण भेजा है"
                    "mr" -> "$name यांनी राईडचे निमंत्रण पाठवले आहे"
                    else -> "Ride invite from $name"
                }
            }
        }
    }
}

/**
 * Unified local-only Voice Announcement Manager backed by the existing [MeshAudioCuePlayer]
 * (no parallel audio player, zero cloud APIs). Handles category toggles, cooldowns,
 * deduplication, language resolution (`en`/`hi`/`mr`), and priority ordering with P0 SOS preemption.
 */
class VoiceAnnouncementManager(
    private val cuePlayer: AnnouncementCueSink,
    private val securePrefs: SecurePreferences,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class LastCue(val eventKey: String, val timeMs: Long)
    private val lastPlayed = ConcurrentHashMap<String, LastCue>()
    private val connectionCues = ArrayDeque<Long>()

    fun announceRiderPresence(connected: Boolean, riderId: String?, displayName: String?, isDeafened: Boolean): Boolean {
        val event = if (connected) {
            AnnouncementEvent.RiderJoined(displayName, riderId)
        } else {
            AnnouncementEvent.RiderDisconnected(displayName, riderId)
        }
        return announce(event, isDeafened)
    }

    /**
     * Announces [event] locally if enabled by settings and outside its deduplication cooldown.
     * Returns `true` if dispatched to [cuePlayer], `false` if suppressed/deduped.
     */
    fun announce(event: AnnouncementEvent, isDeafened: Boolean = false): Boolean {
        if (isDeafened && event.priority != AnnouncementPriority.P0_SOS) return false
        if (!securePrefs.isAnnouncementsEnabled()) return false

        val catKey = event.category.prefKey
        if (catKey != null && !securePrefs.isAnnouncementCategoryEnabled(catKey)) {
            return false
        }

        val now = clock()
        if (event == AnnouncementEvent.ConnectionLost || event == AnnouncementEvent.ConnectionRestored) {
            // A flapping data connection can alternate loss and restore indefinitely.
            // Reserve speech for one pair per window. Actual mode switches and SOS remain independent.
            synchronized(connectionCues) {
                while (connectionCues.isNotEmpty() && now - connectionCues.first() >= 30_000L) connectionCues.removeFirst()
                if (connectionCues.size >= 2) return false
                val previous = lastPlayed["${event.eventKey}:${event.subjectKey()}"]
                if (previous != null && now - previous.timeMs < event.cooldownMs) return false
                connectionCues.addLast(now)
            }
        }
        // Only suppress a repeated transition. A real leave and rejoin can happen within eight seconds.
        val group = when (event) {
            is AnnouncementEvent.RiderJoined, is AnnouncementEvent.RiderDisconnected -> "presence"
            else -> event.eventKey
        }
        val dedupeKey = "$group:${event.subjectKey()}"
        var allowed = false
        lastPlayed.compute(dedupeKey) { _, prev ->
            if (prev != null && prev.eventKey == event.eventKey && (now - prev.timeMs) < event.cooldownMs) {
                prev
            } else {
                allowed = true
                LastCue(event.eventKey, now)
            }
        }
        if (!allowed) return false
        if (lastPlayed.size > 128) {
            val cutoff = now - 600_000L
            lastPlayed.entries.removeIf { it.value.timeMs < cutoff }
        }

        if (cuePlayer is LocalizedAnnouncementSink) {
            cuePlayer.enqueueEvent(event)
            return true
        }
        val lang = AnnouncementPhrases.normalizeLang(securePrefs.getAppLanguage())
        val (localizedText, englishFallback) = AnnouncementPhrases.render(event, lang)

        cuePlayer.playAnnouncement(
            priority = event.priority.level,
            chime = event.chime,
            spokenText = localizedText,
            fallbackEnglishText = englishFallback,
            isDeafened = false
        )
        return true
    }

    /**
     * Evaluates local device battery level and announces low (<= 20%) or critical (<= 10%)
     * when not charging. Respects category toggle, master toggle, and cooldowns.
     */
    fun onLocalBatteryLevel(percent: Int, isCharging: Boolean, isDeafened: Boolean = false): Boolean {
        if (isCharging || percent !in 1..100) return false
        return when {
            percent <= 10 -> announce(AnnouncementEvent.OwnBatteryCritical(percent), isDeafened = isDeafened)
            percent <= 20 -> announce(AnnouncementEvent.OwnBatteryLow(percent), isDeafened = isDeafened)
            else -> false
        }
    }

    /** Pre-warms static high-frequency ride phrases in the user's configured language. */
    fun warmUpCommonPhrases() {
        val lang = AnnouncementPhrases.normalizeLang(securePrefs.getAppLanguage())
        val phrases = listOf(
            AnnouncementEvent.ConnectionLost,
            AnnouncementEvent.ConnectionRestored,
            AnnouncementEvent.SwitchedToOffline,
            AnnouncementEvent.SwitchedToOnline,
            AnnouncementEvent.RouteAtStart,
            AnnouncementEvent.RouteLeg2Started,
            AnnouncementEvent.RouteOffRoute,
            AnnouncementEvent.RouteArrived,
            AnnouncementEvent.GpsLost,
            AnnouncementEvent.GpsRestored
        ).map { AnnouncementPhrases.render(it, lang).first }
        cuePlayer.warmUp(phrases)
    }

    fun clearCooldowns() {
        synchronized(connectionCues) { connectionCues.clear() }
        lastPlayed.clear()
    }
}
