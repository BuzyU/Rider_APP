package com.ridervoice.invites

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.utils.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.random.Random

/**
 * Foreground-only Server-Sent Events (SSE) client for live ride invites (`GET /api/invites/stream`).
 *
 * Lifecycle:
 * - Connects ONLY while app is foregrounded and user is signed in (`startForeground()`).
 * - Disconnects immediately when app backgrounds (`stopForeground()`) so battery isn't drained;
 *   background and killed delivery is handled by data-only high-priority FCM in [com.ridervoice.services.FcmService].
 * - Reconnects with exponential backoff + jitter and sends `Last-Event-ID` to replay missed events.
 * - Exposes [isStreamConnected] so [com.ridervoice.ui.viewmodels.InvitesInboxViewModel] falls back
 *   to periodic polling while SSE is unreachable.
 */
@Singleton
class InviteStreamClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val inviteEventBus: InviteEventBus
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sseClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val _isStreamConnected = MutableStateFlow(false)
    val isStreamConnected: StateFlow<Boolean> = _isStreamConnected.asStateFlow()

    @Volatile private var lastEventId: String? = null
    @Volatile private var activeCall: Call? = null
    private var streamJob: Job? = null

    fun startForeground() {
        val signedIn = runCatching { FirebaseAuth.getInstance().currentUser != null }.getOrDefault(false)
        if (!signedIn) return
        if (streamJob?.isActive == true) return

        streamJob = scope.launch {
            var attempt = 0
            while (isActive) {
                val stillSignedIn = runCatching { FirebaseAuth.getInstance().currentUser != null }.getOrDefault(false)
                if (!stillSignedIn) {
                    _isStreamConnected.value = false
                    break
                }
                val connectedCleanly = runOnce()
                _isStreamConnected.value = false
                if (!isActive) break
                attempt = if (connectedCleanly) 0 else (attempt + 1)
                val waitMs = computeBackoffMs(attempt, Random.nextLong(0L, 500L))
                delay(waitMs)
            }
        }
    }

    fun stopForeground() {
        streamJob?.cancel()
        streamJob = null
        runCatching { activeCall?.cancel() }
        activeCall = null
        _isStreamConnected.value = false
    }

    private fun runOnce(): Boolean {
        val baseUrl = Constants.BASE_URL.trimEnd('/')
        val url = "$baseUrl/api/invites/stream"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .get()
        lastEventId?.takeIf { it.isNotBlank() }?.let { id ->
            reqBuilder.header("Last-Event-ID", id)
        }

        val call = sseClient.newCall(reqBuilder.build())
        activeCall = call
        var receivedAnyData = false
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "SSE stream HTTP ${response.code}")
                    return false
                }
                val body = response.body ?: return false
                _isStreamConnected.value = true
                // Trigger an immediate sync on connect/reconnect to catch anything outside ring buffer
                inviteEventBus.emit(InviteLiveEvent.ForceRefresh)

                val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))
                var curEvent: String? = null
                var curId: String? = null
                val curData = StringBuilder()

                while (true) {
                    val line = reader.readLine() ?: break
                    receivedAnyData = true
                    when {
                        line.isEmpty() -> {
                            if (curData.isNotEmpty()) {
                                curId?.let { lastEventId = it }
                                dispatchSseFrame(curEvent, curData.toString())
                            }
                            curEvent = null
                            curId = null
                            curData.setLength(0)
                        }
                        line.startsWith(":") -> {
                            // SSE comment / heartbeat
                        }
                        line.startsWith("id:") -> {
                            curId = line.substring(3).trim()
                        }
                        line.startsWith("event:") -> {
                            curEvent = line.substring(6).trim()
                        }
                        line.startsWith("data:") -> {
                            if (curData.isNotEmpty()) curData.append('\n')
                            curData.append(line.substring(5).trim())
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.d(TAG, "SSE stream closed: ${e.message}")
        } finally {
            activeCall = null
            _isStreamConnected.value = false
        }
        return receivedAnyData
    }

    internal fun dispatchSseFrame(eventName: String?, jsonData: String) {
        val parsed = parseSseEvent(eventName, jsonData) ?: return
        inviteEventBus.emit(parsed)
    }

    companion object {
        private const val TAG = "InviteStreamClient"
        const val MAX_BACKOFF_MS = 30_000L

        fun computeBackoffMs(attempt: Int, jitterMs: Long = 0L): Long {
            val shift = attempt.coerceIn(0, 5)
            val base = min(1_000L shl shift, MAX_BACKOFF_MS)
            return min(base + jitterMs.coerceAtLeast(0L), MAX_BACKOFF_MS + 500L)
        }

        fun parseSseEvent(eventName: String?, jsonData: String): InviteLiveEvent? {
            return try {
                val obj = JSONObject(jsonData)
                val type = eventName?.takeIf { it.isNotBlank() } ?: obj.optString("eventType")
                when (type) {
                    "INVITE_CREATED" -> InviteLiveEvent.InviteCreated(
                        inviteId = obj.optString("inviteId"),
                        roomId = obj.optString("roomId"),
                        roomName = obj.optString("roomName", "Ride"),
                        inviterHandle = obj.optString("inviterHandle", "A rider")
                    )
                    "INVITE_ACCEPTED" -> InviteLiveEvent.InviteAccepted(
                        inviteId = obj.optString("inviteId"),
                        roomId = obj.optString("roomId")
                    )
                    "INVITE_DECLINED" -> InviteLiveEvent.InviteDeclined(
                        inviteId = obj.optString("inviteId"),
                        roomId = obj.optString("roomId")
                    )
                    "ROOM_ENDED" -> InviteLiveEvent.RoomEnded(
                        roomId = obj.optString("roomId"),
                        roomName = obj.optString("roomName", "Ride")
                    )
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
