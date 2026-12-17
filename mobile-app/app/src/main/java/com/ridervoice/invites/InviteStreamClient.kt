package com.ridervoice.invites

import android.util.Log
import androidx.annotation.VisibleForTesting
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
import okhttp3.logging.HttpLoggingInterceptor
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
 * - Automatically reacts to Firebase Auth sign-in/sign-out/account-switch while foregrounded,
 *   canceling any open socket and clearing `lastEventId` on sign-out or user change so events
 *   never leak across accounts on the same device.
 * - Strips [HttpLoggingInterceptor] from the streaming OkHttpClient so `Level.BODY` in debug builds
 *   never buffers the infinite SSE body and hangs `call.execute()`.
 * - Disconnects immediately when app backgrounds (`stopForeground()`) so battery isn't drained;
 *   background and killed delivery is handled by data-only high-priority FCM in [com.ridervoice.services.FcmService].
 */
@Singleton
class InviteStreamClient private constructor(
    private val okHttpClient: OkHttpClient,
    private val inviteEventBus: InviteEventBus,
    private val voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager?
) {
    @Inject
    constructor(
        okHttpClient: OkHttpClient,
        inviteEventBus: InviteEventBus,
        voiceAnnouncementManager: dagger.Lazy<com.ridervoice.announcements.VoiceAnnouncementManager>,
        liveKitManager: dagger.Lazy<com.ridervoice.network.LiveKitManager>,
        offlineRoomEnginePort: dagger.Lazy<com.ridervoice.engine.OfflineRoomEnginePort>
    ) : this(okHttpClient, inviteEventBus, null) {
        lazyAnnouncementManager = voiceAnnouncementManager
        lazyLiveKitManager = liveKitManager
        lazyOfflinePort = offlineRoomEnginePort
    }

    constructor(
        okHttpClient: OkHttpClient,
        inviteEventBus: InviteEventBus
    ) : this(okHttpClient, inviteEventBus, null)

    @Inject lateinit var splitUpdates: com.ridervoice.expenses.SplitUpdates

    private var lazyAnnouncementManager: dagger.Lazy<com.ridervoice.announcements.VoiceAnnouncementManager>? = null
    private var lazyLiveKitManager: dagger.Lazy<com.ridervoice.network.LiveKitManager>? = null
    private var lazyOfflinePort: dagger.Lazy<com.ridervoice.engine.OfflineRoomEnginePort>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleLock = Any()

    @VisibleForTesting
    internal var baseUrlProvider: () -> String = { Constants.BASE_URL }

    @VisibleForTesting
    internal var currentUserIdProvider: () -> String? = {
        runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
    }

    private val sseClient: OkHttpClient by lazy {
        val builder = okHttpClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
        // Critical: HttpLoggingInterceptor(Level.BODY) buffers the entire response body until EOF,
        // which hangs an infinite text/event-stream forever and leaks memory in debug builds.
        builder.interceptors().removeAll { it is HttpLoggingInterceptor }
        builder.networkInterceptors().removeAll { it is HttpLoggingInterceptor }
        builder.build()
    }

    private val _isStreamConnected = MutableStateFlow(false)
    val isStreamConnected: StateFlow<Boolean> = _isStreamConnected.asStateFlow()

    @Volatile private var lastEventId: String? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var isForegrounded: Boolean = false
    @Volatile private var activeUserId: String? = null
    private var streamGeneration: Long = 0L
    private var streamJob: Job? = null
    private var authListenerRegistered: Boolean = false

    private val authStateListener = FirebaseAuth.AuthStateListener { auth ->
        onAuthStateChanged(runCatching { auth.currentUser?.uid }.getOrNull())
    }

    private fun ensureAuthListenerRegistered() {
        if (authListenerRegistered) return
        runCatching {
            FirebaseAuth.getInstance().addAuthStateListener(authStateListener)
            authListenerRegistered = true
        }
    }

    fun startForeground() {
        synchronized(lifecycleLock) {
            isForegrounded = true
            ensureAuthListenerRegistered()
            val uid = currentUserIdProvider()
            if (uid == null) {
                cancelStreamLocked(clearLastEventId = true)
                return
            }
            if (activeUserId != null && activeUserId != uid) {
                com.ridervoice.di.AppModule.AuthTokenCache.clear()
                cancelStreamLocked(clearLastEventId = true)
            }
            activeUserId = uid
            if (streamJob?.isActive == true) return
            launchStreamLocked(uid)
        }
    }

    fun stopForeground() {
        synchronized(lifecycleLock) {
            isForegrounded = false
            cancelStreamLocked(clearLastEventId = false)
        }
    }

    /**
     * Handles sign-in, sign-out, or account switch while foregrounded or backgrounded.
     * Always aborts the previous user's open SSE socket and clears `lastEventId` on user change/logout.
     */
    fun onAuthStateChanged(newUid: String?) {
        synchronized(lifecycleLock) {
            if (newUid == null) {
                if (activeUserId != null) {
                    com.ridervoice.di.AppModule.AuthTokenCache.clear()
                }
                activeUserId = null
                cancelStreamLocked(clearLastEventId = true)
                return
            }
            val switchedUser = activeUserId != null && activeUserId != newUid
            if (switchedUser) {
                com.ridervoice.di.AppModule.AuthTokenCache.clear()
                cancelStreamLocked(clearLastEventId = true)
            }
            activeUserId = newUid
            if (isForegrounded && streamJob?.isActive != true) {
                launchStreamLocked(newUid)
            }
        }
    }

    private fun cancelStreamLocked(clearLastEventId: Boolean) {
        streamGeneration++
        streamJob?.cancel()
        streamJob = null
        runCatching { activeCall?.cancel() }
        activeCall = null
        if (clearLastEventId) {
            lastEventId = null
        }
        _isStreamConnected.value = false
    }

    private fun launchStreamLocked(boundUid: String) {
        val myGen = ++streamGeneration
        streamJob = scope.launch {
            var attempt = 0
            while (isActive && isForegrounded) {
                val stillCurrent = synchronized(lifecycleLock) {
                    streamGeneration == myGen && isForegrounded && activeUserId == boundUid
                }
                val currentUid = currentUserIdProvider()
                if (!stillCurrent || currentUid == null || currentUid != boundUid) {
                    synchronized(lifecycleLock) {
                        if (streamGeneration == myGen) {
                            _isStreamConnected.value = false
                        }
                    }
                    break
                }
                val connectedCleanly = runOnce(boundUid, myGen)
                synchronized(lifecycleLock) {
                    if (streamGeneration == myGen) {
                        _isStreamConnected.value = false
                    }
                }
                val shouldRetry = synchronized(lifecycleLock) {
                    isActive && isForegrounded && streamGeneration == myGen && activeUserId == boundUid
                }
                if (!shouldRetry || currentUserIdProvider() != boundUid) break
                attempt = if (connectedCleanly) 0 else (attempt + 1)
                val waitMs = computeBackoffMs(attempt, Random.nextLong(0L, 500L))
                delay(waitMs)
            }
        }
    }

    private fun runOnce(boundUid: String, myGen: Long): Boolean {
        val baseUrl = baseUrlProvider().trimEnd('/')
        val url = "$baseUrl/api/invites/stream"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .get()
        val resumeId = synchronized(lifecycleLock) {
            if (streamGeneration == myGen && activeUserId == boundUid) lastEventId else null
        }
        resumeId?.takeIf { it.isNotBlank() }?.let { id ->
            reqBuilder.header("Last-Event-ID", id)
        }

        val call = sseClient.newCall(reqBuilder.build())
        val registered = synchronized(lifecycleLock) {
            if (streamGeneration != myGen || !isForegrounded || activeUserId != boundUid) {
                false
            } else {
                activeCall = call
                true
            }
        }
        if (!registered) return false

        var receivedAnyData = false
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 401) {
                        val isCurrent = synchronized(lifecycleLock) {
                            streamGeneration == myGen && activeUserId == boundUid
                        }
                        if (isCurrent) {
                            val failedToken = response.request.header("Authorization")?.removePrefix("Bearer ")
                            if (!failedToken.isNullOrBlank()) {
                                com.ridervoice.di.AppModule.AuthTokenCache.markUnauthorized(failedToken)
                            }
                        }
                    }
                    Log.w(TAG, "SSE stream HTTP ${response.code}")
                    return false
                }
                val canMarkConnected = synchronized(lifecycleLock) {
                    if (streamGeneration == myGen && isForegrounded && activeUserId == boundUid) {
                        _isStreamConnected.value = true
                        true
                    } else {
                        false
                    }
                }
                if (!canMarkConnected) return false
                val body = response.body ?: return false
                // Trigger an immediate sync on connect/reconnect to catch anything outside ring buffer
                inviteEventBus.emit(InviteLiveEvent.ForceRefresh)

                val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))
                var curEvent: String? = null
                var curId: String? = null
                val curData = StringBuilder()

                while (true) {
                    val stillValid = synchronized(lifecycleLock) {
                        streamGeneration == myGen && isForegrounded && activeUserId == boundUid
                    }
                    if (!stillValid) break
                    val line = reader.readLine() ?: break
                    receivedAnyData = true
                    when {
                        line.isEmpty() -> {
                            if (curData.isNotEmpty()) {
                                val frameEvent = curEvent
                                val frameData = curData.toString()
                                val frameId = curId
                                val allowDispatch = synchronized(lifecycleLock) {
                                    if (streamGeneration == myGen && activeUserId == boundUid) {
                                        frameId?.let { lastEventId = it }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                if (allowDispatch) {
                                    dispatchSseFrame(frameEvent, frameData)
                                }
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
            synchronized(lifecycleLock) {
                if (activeCall === call) {
                    activeCall = null
                }
                if (streamGeneration == myGen) {
                    _isStreamConnected.value = false
                }
            }
        }
        return receivedAnyData
    }

    internal fun dispatchSseFrame(eventName: String?, jsonData: String) {
        if (eventName == "SPLIT_UPDATED") {
            val data = runCatching { JSONObject(jsonData) }.getOrNull() ?: return
            if (::splitUpdates.isInitialized) splitUpdates.receive(
                data.optString("recipient"), data.optString("changeId"), data.optString("actor"))
            return
        }
        val parsed = parseSseEvent(eventName, jsonData) ?: return
        inviteEventBus.emit(parsed)
        if (parsed is InviteLiveEvent.InviteCreated) {
            runCatching {
                val offlinePort = lazyOfflinePort?.get()
                val deafened = if (offlinePort != null && offlinePort.isOfflineEngineActive.value) {
                    offlinePort.deafened.value
                } else {
                    lazyLiveKitManager?.get()?.deafened?.value == true
                }
                (voiceAnnouncementManager ?: lazyAnnouncementManager?.get())?.announce(
                    com.ridervoice.announcements.AnnouncementEvent.InviteReceived(parsed.inviterHandle),
                    isDeafened = deafened
                )
            }
        }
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
                fun optClean(key: String): String? =
                    if (obj.has(key) && !obj.isNull(key)) obj.optString(key).takeIf { it.isNotBlank() } else null
                val type = eventName?.takeIf { it.isNotBlank() } ?: optClean("eventType").orEmpty()
                when (type) {
                    "INVITE_CREATED" -> InviteLiveEvent.InviteCreated(
                        inviteId = optClean("inviteId").orEmpty(),
                        roomId = optClean("roomId").orEmpty(),
                        roomName = optClean("roomName") ?: "Ride",
                        inviterHandle = optClean("inviterDisplayName")
                            ?: optClean("senderCallsign")
                            ?: optClean("inviterHandle")
                            ?: "A rider"
                    )
                    "INVITE_ACCEPTED" -> InviteLiveEvent.InviteAccepted(
                        inviteId = optClean("inviteId").orEmpty(),
                        roomId = optClean("roomId").orEmpty()
                    )
                    "INVITE_DECLINED" -> InviteLiveEvent.InviteDeclined(
                        inviteId = optClean("inviteId").orEmpty(),
                        roomId = optClean("roomId").orEmpty()
                    )
                    "ROOM_ENDED" -> InviteLiveEvent.RoomEnded(
                        roomId = optClean("roomId").orEmpty(),
                        roomName = optClean("roomName") ?: "Ride"
                    )
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
