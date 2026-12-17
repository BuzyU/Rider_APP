package com.ridervoice.audio

import android.content.Context
import android.content.Intent
import android.os.Build
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HardwarePTTManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private var mediaSession: MediaSessionCompat? = null
    @Volatile private var isMicOpen = false

    /** When true, ACTION_DOWN opens mic and ACTION_UP closes mic (hold-to-talk). When false, toggles on ACTION_DOWN. */
    @Volatile var holdToTalkMode: Boolean = false

    private val _debugLogs = MutableStateFlow<List<String>>(emptyList())
    val debugLogs: StateFlow<List<String>> = _debugLogs

    private var lastEventTime = 0L
    private val DEBOUNCE_MS = 300L

    var onMicToggleRequest: ((Boolean) -> Unit)? = null

    /** Syncs internal state from the active voice transport's single source of truth. */
    fun syncMicState(open: Boolean) {
        isMicOpen = open
    }

    fun isMicOpenState(): Boolean = isMicOpen

    internal fun handleKeyEvent(keyEvent: KeyEvent?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (keyEvent == null) return false
        val supported = keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            keyEvent.keyCode == KeyEvent.KEYCODE_HEADSETHOOK
        if (!supported) return false

        if (holdToTalkMode) {
            when (keyEvent.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (!isMicOpen && keyEvent.repeatCount == 0) {
                        isMicOpen = true
                        onMicToggleRequest?.invoke(true)
                        logDebug("PTT Hold: ACTION_DOWN -> mic OPEN")
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (isMicOpen) {
                        isMicOpen = false
                        onMicToggleRequest?.invoke(false)
                        logDebug("PTT Hold: ACTION_UP -> mic CLOSED")
                    }
                }
            }
            return true
        }

        if (keyEvent.action == KeyEvent.ACTION_DOWN) {
            if (nowMs - lastEventTime > DEBOUNCE_MS) {
                lastEventTime = nowMs
                handlePttToggle()
                logDebug("AVRCP: KEYCODE_MEDIA_PLAY_PAUSE (ACTION_DOWN) - Accepted")
            } else {
                logDebug("AVRCP: KEYCODE_MEDIA_PLAY_PAUSE (ACTION_DOWN) - DEBOUNCED GHOST")
            }
        }
        return true
    }

    fun activateSession() {
        if (mediaSession?.isActive == true) {
            logDebug("MediaSession: Already active — ignoring duplicate activateSession()")
            return
        }

        if (mediaSession == null) {
            mediaSession = MediaSessionCompat(context, "HardwarePTTManager")
            mediaSession?.setCallback(object : MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                    val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonEvent?.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    }
                    if (handleKeyEvent(keyEvent)) {
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
            })
        }

        val state = PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY_PAUSE)
            .setState(PlaybackStateCompat.STATE_PLAYING, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .build()

        mediaSession?.setPlaybackState(state)

        mediaSession?.isActive = true
        logDebug("MediaSession: ACTIVATED")
    }

    fun deactivateSession() {
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        logDebug("MediaSession: DEACTIVATED")
    }

    fun isSessionActive(): Boolean {
        return mediaSession?.isActive == true
    }

    private fun handlePttToggle() {
        isMicOpen = !isMicOpen
        onMicToggleRequest?.invoke(isMicOpen)
        logDebug("Mic State Toggled: $isMicOpen")
    }

    private fun logDebug(message: String) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss.SSS").format(java.util.Date())
        val newLog = "[$timestamp] $message"
        _debugLogs.value = (_debugLogs.value + newLog).takeLast(20)
    }
}
