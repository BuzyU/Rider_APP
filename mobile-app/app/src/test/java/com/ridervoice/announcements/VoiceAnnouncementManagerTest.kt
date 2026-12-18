package com.ridervoice.announcements

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import com.ridervoice.mesh.notification.AndroidMeshAudioCuePlayer
import com.ridervoice.security.SecurePreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class VoiceAnnouncementManagerTest {
    @Test
    fun repeatedNetworkChangesDoNotDrownOutTheCommittedMode() {
        var now = 1000L
        val mgr = VoiceAnnouncementManager(FakeCuePlayer(), SecurePreferences(context = null)) { now }
        assertTrue(mgr.announce(AnnouncementEvent.ConnectionLost))
        now += 1000L
        assertTrue(mgr.announce(AnnouncementEvent.ConnectionRestored))
        now += 13000L
        assertFalse(mgr.announce(AnnouncementEvent.ConnectionLost))
        assertTrue(mgr.announce(AnnouncementEvent.SwitchedToOffline))
        now += 31000L
        assertTrue(mgr.announce(AnnouncementEvent.ConnectionLost))
    }

    @Test
    fun staticSpeechTracksCanReceiveTheirFirstWrite() {
        val pending = android.media.AudioTrack.STATE_NO_STATIC_DATA
        assertTrue(AndroidMeshAudioCuePlayer.canWriteTrack(pending, true))
        assertFalse(AndroidMeshAudioCuePlayer.canWriteTrack(pending, false))
        assertFalse(AndroidMeshAudioCuePlayer.canWriteTrack(android.media.AudioTrack.STATE_UNINITIALIZED, true))
        assertTrue(AndroidMeshAudioCuePlayer.canWriteTrack(android.media.AudioTrack.STATE_INITIALIZED, false))
    }


    @Test
    fun presenceKeepsNamesAcrossBlankUpdatesAndDetectsReconnectChanges() {
        val presence = com.ridervoice.network.RiderPresence()
        assertEquals("Piyush", presence.update(mapOf("u" to "Piyush")).single().name)
        assertTrue(presence.update(mapOf("u" to "")).isEmpty())
        val left = presence.update(emptyMap()).single()
        assertFalse(left.connected)
        assertEquals("Piyush", left.name)
        assertTrue(presence.update(mapOf("u" to "Piyush")).single().connected)
        presence.reset()
        assertTrue(presence.update(emptyMap()).isEmpty())
    }

    private data class PlayedCall(
        val priority: Int,
        val chime: AnnouncementChime,
        val spokenText: String,
        val fallbackEnglishText: String,
        val isDeafened: Boolean
    )

    private class FakeCuePlayer : AnnouncementCueSink {
        val played = mutableListOf<PlayedCall>()
        val warmed = mutableListOf<String>()

        override fun playAnnouncement(
            priority: Int,
            chime: AnnouncementChime,
            spokenText: String,
            fallbackEnglishText: String,
            isDeafened: Boolean
        ) {
            played.add(PlayedCall(priority, chime, spokenText, fallbackEnglishText, isDeafened))
        }

        override fun warmUp(phrases: List<String>) {
            warmed.addAll(phrases)
        }
    }

    @Test
    fun languageResolution_usesAppLanguagePreference_notSystemLocaleDefault() {
        assertEquals("en", AndroidMeshAudioCuePlayer.resolvePreferredLocale("en").language)
        assertEquals("hi", AndroidMeshAudioCuePlayer.resolvePreferredLocale("hi").language)
        assertEquals("mr", AndroidMeshAudioCuePlayer.resolvePreferredLocale("mr").language)
        assertEquals(Locale.getDefault().language, AndroidMeshAudioCuePlayer.resolvePreferredLocale("system").language)

        val prefs = SecurePreferences(context = null)
        val fake = FakeCuePlayer()
        val mgr = VoiceAnnouncementManager(fake, prefs, clock = { 10_000L })

        prefs.saveAppLanguage("hi")
        assertTrue(mgr.announce(AnnouncementEvent.RiderJoined("Umer")))
        assertEquals("Umer वॉइस रूम में शामिल हुए", fake.played[0].spokenText)
        assertEquals("Umer joined the voice room", fake.played[0].fallbackEnglishText)

        prefs.saveAppLanguage("mr")
        assertTrue(mgr.announce(AnnouncementEvent.SwitchedToOffline))
        assertEquals("ऑफलाइन इंटरकॉम सुरू झाले आहे", fake.played[1].spokenText)
        assertEquals("Switched to offline intercom", fake.played[1].fallbackEnglishText)

        prefs.saveAppLanguage("en")
        assertTrue(mgr.announce(AnnouncementEvent.RouteLeg2Started))
        assertEquals("Navigating to destination", fake.played[2].spokenText)
    }

    @Test
    fun roomPresenceUsesListenerLanguageAndPreservesNamesWithVowelSigns() {
        val prefs = SecurePreferences(context = null)
        val fake = FakeCuePlayer()
        val mgr = VoiceAnnouncementManager(fake, prefs, clock = { 10_000L })
        for ((lang, join, disconnect) in listOf(
            Triple("en", "Piyush joined the voice room", "Piyush disconnected from the voice room"),
            Triple("hi", "पीयूष वॉइस रूम में शामिल हुए", "पीयूष का वॉइस रूम से कनेक्शन टूट गया है"),
            Triple("mr", "पीयूष व्हॉइस रूममध्ये सामील झाले", "पीयूष यांचा व्हॉइस रूमशी संपर्क तुटला आहे")
        )) {
            prefs.saveAppLanguage(lang)
            val name = if (lang == "en") "Piyush" else "🏍️ पीयूष"
            assertTrue(mgr.announceRiderPresence(true, "peer", name, false))
            assertEquals(join, fake.played.last().spokenText)
            assertEquals(AnnouncementChime.RIDER_EVENT, fake.played.last().chime)
            assertTrue(mgr.announceRiderPresence(false, "peer", name, false))
            assertEquals(disconnect, fake.played.last().spokenText)
            assertEquals(AnnouncementChime.RIDER_DISCONNECT, fake.played.last().chime)
            assertTrue(fake.played.last().fallbackEnglishText.endsWith(" disconnected from the voice room"))
        }
    }

    @Test
    fun presenceDeduplicatesByPeerAndAllowsImmediateRejoinWithoutSpeakingIds() {
        val prefs = SecurePreferences(context = null).apply { saveAppLanguage("en") }
        val fake = FakeCuePlayer()
        val mgr = VoiceAnnouncementManager(fake, prefs, clock = { 10_000L })
        assertTrue(mgr.announceRiderPresence(true, "peer1", "Piyush", false))
        assertFalse(mgr.announceRiderPresence(true, "peer1", "Piyush", false))
        assertTrue(mgr.announceRiderPresence(true, "peer2", "Piyush", false))
        assertTrue(mgr.announceRiderPresence(false, "peer1", "Piyush", false))
        assertFalse(mgr.announceRiderPresence(false, "peer1", "Piyush", false))
        assertTrue(mgr.announceRiderPresence(true, "peer1", "Piyush", false))
        assertTrue(mgr.announceRiderPresence(false, "private-id", null, false))
        assertEquals("A rider disconnected from the voice room", fake.played.last().spokenText)
        assertFalse(mgr.announceRiderPresence(false, "peer2", "Piyush", true))
        prefs.setAnnouncementCategoryEnabled(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_RIDERS, false)
        assertFalse(mgr.announceRiderPresence(false, "peer2", "Piyush", false))
        assertEquals(5, fake.played.size)
    }

    @Test
    fun offlineSpeechPrefersInstalledLanguageThenLocalEnglishAndSkipsNetworkVoices() {
        fun voice(lang: String, network: Boolean = false, missing: Boolean = false): Voice = mockk {
            every { locale } returns Locale(lang)
            every { isNetworkConnectionRequired } returns network
            every { features } returns if (missing) setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) else emptySet()
        }
        val unavailable = listOf(voice("mr", network = true), voice("mr", missing = true), voice("hi"))
        val english = voice("en")
        val marathi = voice("mr")
        assertEquals(null, AndroidMeshAudioCuePlayer.offlineVoice(unavailable, "mr"))
        assertEquals(english, AndroidMeshAudioCuePlayer.offlineVoice(unavailable + english, "mr"))
        assertEquals(marathi, AndroidMeshAudioCuePlayer.offlineVoice(unavailable + english + marathi, "mr"))
    }

    @Test
    fun riderNamePronouncer_sanitizesHandlesEmojisCamelCaseAndFallbacks() {
        assertEquals("Umer Khan", RiderNamePronouncer.sanitize("UmerKhan", "en"))
        assertEquals("rahul sharma", RiderNamePronouncer.sanitize("@rahul_sharma#9921", "en"))
        assertEquals("A rider", RiderNamePronouncer.sanitize("🏍️🔥!!!", "en"))
        assertEquals("एक राइडर", RiderNamePronouncer.sanitize("   ", "hi"))
        assertEquals("एक रायडर", RiderNamePronouncer.sanitize("1234", "mr"))
        assertEquals("Rider", RiderNamePronouncer.sanitize("Rider https://example.com", "en"))
    }

    @Test
    fun prioritiesAndDeduplicationCooldowns_enforcedCorrectly() {
        val prefs = SecurePreferences(context = null)
        prefs.saveAppLanguage("en")
        val fake = FakeCuePlayer()
        var now = 10_000L
        val mgr = VoiceAnnouncementManager(fake, prefs, clock = { now })

        // P0 SOS dispatches with priority 0
        assertTrue(mgr.announce(AnnouncementEvent.SosReceived("Aarav")))
        assertEquals(0, fake.played.last().priority)
        assertEquals(AnnouncementChime.SOS_URGENT, fake.played.last().chime)

        // Duplicate SOS for same rider within 3 s cooldown is deduped
        now += 1_000L
        assertFalse(mgr.announce(AnnouncementEvent.SosReceived("Aarav")))

        // SOS from a DIFFERENT rider is NOT blocked by Aarav's cooldown
        assertTrue(mgr.announce(AnnouncementEvent.SosReceived("Kabir")))
        assertEquals(2, fake.played.size)

        // After 3 s cooldown expires, same rider SOS plays again
        now += 3_500L
        assertTrue(mgr.announce(AnnouncementEvent.SosReceived("Aarav")))
        assertEquals(3, fake.played.size)

        // Rider join cooldown (8 s) per rider
        assertTrue(mgr.announce(AnnouncementEvent.RiderJoined("Meera")))
        now += 4_000L
        assertFalse(mgr.announce(AnnouncementEvent.RiderJoined("Meera")))
        now += 5_000L
        assertTrue(mgr.announce(AnnouncementEvent.RiderJoined("Meera")))
    }

    @Test
    fun settingsTogglesVolumeAndDeafen_controlDispatchAndSurviveLogout() {
        val prefs = SecurePreferences(context = null)
        prefs.saveAppLanguage("en")
        val fake = FakeCuePlayer()
        var now = 1_000L
        val mgr = VoiceAnnouncementManager(fake, prefs, clock = { now })

        // Deafened suppresses non-SOS announcements, but P0_SOS bypasses deafen for life-safety
        assertFalse(mgr.announce(AnnouncementEvent.RiderJoined("Aarav"), isDeafened = true))
        assertEquals(0, fake.played.size)
        assertTrue(mgr.announce(AnnouncementEvent.SosReceived("Aarav"), isDeafened = true))
        assertEquals(1, fake.played.size)
        assertEquals(0, fake.played[0].priority)
        fake.played.clear()
        mgr.clearCooldowns()

        // Disable RIDERS category -> blocks RiderJoined, still allows Navigation & SOS
        prefs.setAnnouncementCategoryEnabled(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_RIDERS, false)
        assertFalse(mgr.announce(AnnouncementEvent.RiderJoined("Kabir")))
        assertTrue(mgr.announce(AnnouncementEvent.RouteAtStart))
        assertTrue(mgr.announce(AnnouncementEvent.SosSent))
        assertEquals(2, fake.played.size)

        // Disable master toggle -> suppresses everything
        prefs.setAnnouncementsEnabled(false)
        now += 10_000L
        assertFalse(mgr.announce(AnnouncementEvent.ConnectionLost))
        assertFalse(mgr.announce(AnnouncementEvent.SosSent))
        assertEquals(2, fake.played.size)

        // Volume clamps cleanly and preferences survive logout clear()
        prefs.setAnnouncementsEnabled(true)
        prefs.setAnnouncementVolume(0.50f)
        prefs.clear()
        assertTrue(prefs.isAnnouncementsEnabled())
        assertEquals(0.50f, prefs.getAnnouncementVolume(), 0.001f)
        assertFalse(prefs.isAnnouncementCategoryEnabled(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_RIDERS))
    }

    @Test
    fun warmUpCommonPhrases_populatesCacheInConfiguredLanguage() {
        val prefs = SecurePreferences(context = null)
        prefs.saveAppLanguage("hi")
        val fake = FakeCuePlayer()
        val mgr = VoiceAnnouncementManager(fake, prefs)

        mgr.warmUpCommonPhrases()
        assertTrue("Expected >= 8 common phrases pre-warmed", fake.warmed.size >= 8)
        assertTrue(fake.warmed.any { it.contains("ऑफ़लाइन") })
    }

    @Test
    fun ownBatteryMonitor_announcesLowAndCriticalWhenUnplugged_andRespectsChargingAndCooldown() {
        val prefs = SecurePreferences(context = null)
        prefs.saveAppLanguage("en")
        val fake = FakeCuePlayer()
        var now = 10_000L
        val mgr = VoiceAnnouncementManager(fake, prefs, clock = { now })

        // Healthy battery -> silent
        assertFalse(mgr.onLocalBatteryLevel(percent = 55, isCharging = false))
        // Low battery while charging -> silent
        assertFalse(mgr.onLocalBatteryLevel(percent = 15, isCharging = true))
        // Low battery unplugged -> announces OwnBatteryLow
        assertTrue(mgr.onLocalBatteryLevel(percent = 18, isCharging = false))
        assertEquals("Battery low, 18 percent", fake.played.last().spokenText)
        // Cooldown prevents repeat spam within 5 min
        now += 60_000L
        assertFalse(mgr.onLocalBatteryLevel(percent = 17, isCharging = false))
        // Dropping to <= 10% fires distinct OwnBatteryCritical immediately
        assertTrue(mgr.onLocalBatteryLevel(percent = 9, isCharging = false))
        assertEquals("Battery critical, 9 percent", fake.played.last().spokenText)

        // FeedbackMuted renders localized message when howling guard fires
        prefs.saveAppLanguage("hi")
        assertTrue(mgr.announce(AnnouncementEvent.FeedbackMuted))
        assertTrue(fake.played.last().spokenText.contains("फीडबैक"))
    }

    @Test
    fun queuedStatusKeepsTheLatestTransitionForEachRiderAndConnection() {
        val queue = AndroidMeshAudioCuePlayer.CuePriorityQueue()
        fun cue(event: AnnouncementEvent) = AndroidMeshAudioCuePlayer.CueRequest(
            null, event.chime, event.priority.level, "", "", 0, event)
        val old = cue(AnnouncementEvent.RiderDisconnected("Sam", "one"))
        val other = cue(AnnouncementEvent.RiderJoined("Sam", "two"))
        val current = cue(AnnouncementEvent.RiderJoined("Sam", "one"))
        queue.enqueue(old)
        queue.enqueue(other)
        queue.enqueue(current)
        queue.enqueue(cue(AnnouncementEvent.ConnectionLost))
        queue.enqueue(cue(AnnouncementEvent.SwitchedToOffline))
        assertTrue(queue.supersedes(old))
        assertEquals(3, queue.size)
        assertEquals(AnnouncementChime.SWITCH_OFFLINE, queue.pollFirst()?.chime)
        assertEquals(other, queue.pollFirst())
        assertEquals(current, queue.pollFirst())
    }

    @Test
    fun cuePriorityQueue_p0SosPreemptsToHead_andEnforcesMaxQueueBound() {
        val queue = AndroidMeshAudioCuePlayer.CuePriorityQueue(maxSize = 4)
        queue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.SYSTEM_INFO, 3, "info-1", "info-1", 1L))
        queue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.RIDER_EVENT, 2, "rider-1", "rider-1", 2L))
        queue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.NAVIGATION, 2, "nav-1", "nav-1", 3L))
        queue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.SYSTEM_INFO, 3, "info-2", "info-2", 4L))
        // Overflow with P1 -> must evict lowest-priority tail (P3) and keep size <= 4
        queue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.CONNECTION_LOST, 1, "conn-1", "conn-1", 5L))
        assertEquals(4, queue.size)

        // P0 SOS must jump straight to head and keep size <= 4
        queue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.SOS_URGENT, 0, "sos-1", "sos-1", 6L))
        assertEquals(4, queue.size)
        assertEquals("sos-1", queue.pollFirst()?.spokenText)
        assertEquals("conn-1", queue.pollFirst()?.spokenText)
        assertEquals("rider-1", queue.pollFirst()?.spokenText)
        assertEquals("nav-1", queue.pollFirst()?.spokenText)

        // R2-H7: When full of strictly higher-priority P0/P1 alerts, incoming P2/P3 cues MUST be dropped (never evict P0/P1)
        val highQueue = AndroidMeshAudioCuePlayer.CuePriorityQueue(maxSize = 3)
        highQueue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.SOS_URGENT, 0, "sos-A", "sos-A", 10L))
        highQueue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.CONNECTION_LOST, 1, "crit-B", "crit-B", 11L))
        highQueue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.CONNECTION_LOST, 1, "crit-C", "crit-C", 12L))
        highQueue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.RIDER_EVENT, 2, "rider-drop", "rider-drop", 13L))
        highQueue.enqueue(AndroidMeshAudioCuePlayer.CueRequest(null, AnnouncementChime.SYSTEM_INFO, 3, "info-drop", "info-drop", 14L))
        assertEquals(3, highQueue.size)
        assertEquals("sos-A", highQueue.pollFirst()?.spokenText)
        assertEquals("crit-B", highQueue.pollFirst()?.spokenText)
        assertEquals("crit-C", highQueue.pollFirst()?.spokenText)
    }
}
