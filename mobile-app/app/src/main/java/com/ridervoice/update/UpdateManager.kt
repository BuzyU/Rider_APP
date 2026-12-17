package com.ridervoice.update

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.ridervoice.BuildConfig
import com.ridervoice.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UpdateManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val GITHUB_REPO_OWNER = "BuzyU"
        const val GITHUB_REPO_NAME = "Rider_APP"
        private const val GITHUB_API_URL = "https://api.github.com/repos/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/latest"
        private const val GITHUB_WEB_LATEST_URL = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/latest"
        private const val PREFS_NAME = "app_update_prefs"
        private const val KEY_LAST_ETAG = "last_etag"
        private const val KEY_LAST_RELEASE_JSON = "last_release_json"
        private const val CACHE_TTL_MS = 60_000L // 60s in-memory TTL to avoid rapid spamming
        private const val TAG = "UpdateManager"

        private val ALLOWED_DOWNLOAD_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
            "codeload.github.com"
        )
        private val SAFE_VERSION_NAME_REGEX = Regex("^[0-9A-Za-z._-]+$")

        internal fun isAllowedDownloadUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
            return host in ALLOWED_DOWNLOAD_HOSTS
        }

        internal fun isValidVersionName(versionName: String?): Boolean {
            if (versionName.isNullOrBlank()) return false
            if (versionName.contains("..")) return false
            return SAFE_VERSION_NAME_REGEX.matches(versionName)
        }

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }

        internal val DEFAULT_V00320_NOTES = """
            • Offline backup mesh is now enabled by default in release builds with DEX verification during CI release packaging
            • Improved hands-free VOX speech tracking for continuous talking and deferred Bluetooth or audio route changes until TX is quiet
            • Added measurable audio and VOX telemetry counters in RvLog for real-device field diagnosis
            • Independent 120-second ghost rider expiry and fixed-width controls in online and offline rooms to prevent layout shifts
            • Continuous backend database schema self-repair loop beyond 10 attempts with automatic column repair when enabled
            • Complete cross-ride session isolation, instant invite notification handling, and idempotent ride stats sync
            • Non-destructive Room database migration and higher default group polling headroom behind shared hotspots
            • Not verified on real devices: multi-device field audio, Bluetooth SCO helmet, and phone hotspot endurance
        """.trimIndent()

        internal val DEFAULT_V00319_NOTES = """
            • Per-ride waiting room offline mesh backup configuration with automatic 16-character pairing code provisioning and zero global settings clutter
            • Automatic online to offline voice switching with 10-second loss confirmation, 400ms audio hardware quiet guard, 8-second recovery stability window, and anti-flapping protection
            • Offline multi-hop voice intercom supporting up to 6 riders across 5 hops with Opus 16 kbps compression, packet loss concealment, and 20ms monotonic playback pacing
            • Non-sticky database schema health handling with automatic exponential backoff re-validation and full emergency SOS route protection
            • Redesigned ride top bar with fixed 48dp Leave button touch target, display cutout padding, and zero layout shift during active speaker changes
            • Complete Android 12 to 14 runtime permission handling for microphone, location, notifications, and Bluetooth headset teardown safety
            • Google Play Protect compliant regional emergency SOS dialing without telephony carrier inspection
        """.trimIndent()

        internal fun formatReleaseNotesForApp(rawBody: String?): String {
            if (rawBody.isNullOrBlank()) return DEFAULT_V00320_NOTES

            val cleanedLines = mutableListOf<String>()
            var inCodeBlock = false
            val markdownLinkRegex = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
            val urlRegex = Regex("https?://\\S+")
            val multiSpaceRegex = Regex("\\s{2,}")

            for (rawLine in rawBody.lines()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("```")) {
                    inCodeBlock = !inCodeBlock
                    continue
                }
                if (inCodeBlock || trimmed.isEmpty()) continue
                if (trimmed.startsWith("|") || trimmed.startsWith("---") || trimmed.startsWith("===")) continue
                if (trimmed.startsWith(">")) continue
                if (trimmed.startsWith("SHA-256", ignoreCase = true)) continue
                if (trimmed.startsWith("Full Changelog", ignoreCase = true) || trimmed.startsWith("New Contributors", ignoreCase = true)) continue

                var line = markdownLinkRegex.replace(trimmed, "$1")
                line = urlRegex.replace(line, "")
                line = line.replace(Regex("^[#*•\\-]+\\s*"), "")
                line = line.replace("#", "")
                line = line.replace("*", "")
                line = line.replace("`", "")
                line = line.replace("|", " ")
                line = line.replace("[", "").replace("]", "")
                line = line.replace("/", " and ")
                line = multiSpaceRegex.replace(line, " ").trim()

                if (line.isEmpty()) continue
                val lower = line.lowercase()
                if (lower.startsWith("ridervoice v") ||
                    lower == "release highlights" ||
                    lower == "overview" ||
                    lower.contains("cryptographic checksum") ||
                    lower.contains("release notes") ||
                    lower == "key improvements and fixes"
                ) {
                    continue
                }
                cleanedLines.add("• $line")
            }

            return if (cleanedLines.isEmpty()) DEFAULT_V00320_NOTES else cleanedLines.joinToString("\n")
        }
    }

    @Volatile private var lastCheckTimestamp = 0L
    @Volatile private var cachedReleaseInfo: AppReleaseInfo? = null

    @androidx.annotation.VisibleForTesting
    internal var httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @androidx.annotation.VisibleForTesting
    internal var downloadHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val reqUrl = chain.request().url.toString()
            if (!isAllowedDownloadUrl(reqUrl)) {
                throw SecurityException("Blocked untrusted OTA download/redirect URL: $reqUrl")
            }
            chain.proceed(chain.request())
        }
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .build()

    private val gson = Gson()

    /** Application-scoped coroutine scope so downloads survive screen/ViewModel navigation. */
    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    private var downloadJob: Job? = null

    /** APK waiting for the user to grant "install unknown apps"; installed automatically on return. */
    @Volatile private var pendingInstall: Pair<File, AppReleaseInfo>? = null

    /** Weak reference to currently foregrounded activity for clean package installer launching */
    @Volatile private var currentActivityRef: java.lang.ref.WeakReference<Activity>? = null

    /** Number of started activities; > 0 means the app is visible, so we may launch other screens. */
    @Volatile private var startedActivities = 0
    private val isAppVisible: Boolean get() = startedActivities > 0

    init {
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) { startedActivities++ }
                override fun onActivityStopped(activity: Activity) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                }
                override fun onActivityResumed(activity: Activity) {
                    currentActivityRef = java.lang.ref.WeakReference(activity)
                    resumePendingInstallIfAllowed()
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {}
                override fun onActivityPaused(activity: Activity) {
                    if (currentActivityRef?.get() === activity) {
                        currentActivityRef = null
                    }
                }
                override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            }
        )
    }

    /** Called when the user comes back from Settings: if they allowed it, go straight to the installer. */
    private fun resumePendingInstallIfAllowed() {
        val pending = pendingInstall ?: return
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
        if (allowed) {
            pendingInstall = null
            _uiState.value = UpdateUiState.ReadyToInstall(
                releaseInfo = pending.second,
                apkFile = pending.first
            )
            installUpdate(pending.first, pending.second)
        }
    }

    val currentVersionName: String
        get() = BuildConfig.VERSION_NAME.removePrefix("v").removePrefix("V")

    val currentVersionCode: Long
        get() {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
                }
            } catch (e: Exception) {
                BuildConfig.VERSION_CODE.toLong()
            }
        }

    fun checkForUpdates(scope: CoroutineScope = updateScope, forceRefresh: Boolean = false) {
        if (_uiState.value is UpdateUiState.Checking || _uiState.value is UpdateUiState.Downloading) return

        val now = System.currentTimeMillis()
        val cached = cachedReleaseInfo
        if (!forceRefresh && cached != null && (now - lastCheckTimestamp < CACHE_TTL_MS)) {
            val installedVer = AppVersion.parse(currentVersionName)
            val latestVer = AppVersion.parse(cached.versionName)
            if (latestVer.isNewerThan(installedVer)) {
                _uiState.value = UpdateUiState.UpdateAvailable(
                    releaseInfo = cached,
                    currentVersion = currentVersionName
                )
            } else {
                _uiState.value = UpdateUiState.UpToDate(
                    currentVersion = currentVersionName,
                    releaseNotes = cached.releaseNotes.ifBlank { DEFAULT_V00320_NOTES }
                )
            }
            return
        }

        _uiState.value = UpdateUiState.Checking

        scope.launch(Dispatchers.IO) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedEtag = prefs.getString(KEY_LAST_ETAG, null)

            var releaseInfo: AppReleaseInfo? = null
            var rateLimited = false

            try {
                val reqBuilder = Request.Builder()
                    .url(GITHUB_API_URL)
                    .header("Accept", "application/vnd.github.v3+json")
                    .header("User-Agent", "RiderVoice-AppUpdater")

                if (!cachedEtag.isNullOrBlank()) {
                    reqBuilder.header("If-None-Match", cachedEtag)
                }

                httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    when (val code = response.code) {
                        304 -> {
                            val cachedJson = prefs.getString(KEY_LAST_RELEASE_JSON, null)
                            if (!cachedJson.isNullOrBlank()) {
                                try {
                                    val cachedRel = gson.fromJson(cachedJson, GitHubRelease::class.java)
                                    releaseInfo = parseReleaseToInfo(cachedRel)
                                } catch (_: Exception) {}
                            }
                            if (releaseInfo == null) {
                                _uiState.value = UpdateUiState.UpToDate(
                                    currentVersion = currentVersionName,
                                    releaseNotes = DEFAULT_V00320_NOTES
                                )
                                return@launch
                            }
                        }
                        403, 429 -> {
                            rateLimited = true
                            Log.w(TAG, "GitHub REST API rate limit encountered ($code). Falling back to direct web release redirect.")
                        }
                        200 -> {
                            val newEtag = response.header("ETag")
                            val body = response.body?.string()
                            if (!body.isNullOrBlank()) {
                                if (!newEtag.isNullOrBlank()) {
                                    prefs.edit().putString(KEY_LAST_ETAG, newEtag).putString(KEY_LAST_RELEASE_JSON, body).apply()
                                }
                                val release = gson.fromJson(body, GitHubRelease::class.java)
                                releaseInfo = parseReleaseToInfo(release)
                            }
                        }
                        404 -> {
                            _uiState.value = UpdateUiState.Error("No releases published yet on repository.")
                            return@launch
                        }
                        else -> Unit
                    }
                    Unit
                }
            } catch (e: Exception) {
                Log.w(TAG, "GitHub REST API call failed (${e.message}). Falling back to web release redirect.")
            }

            // Resilient Fallback: If GitHub API was rate limited or failed, fetch from the official web redirect
            // https://github.com/BuzyU/Rider_APP/releases/latest which has NO REST API rate limit!
            var resolvedRelease = releaseInfo
            if (resolvedRelease == null) {
                try {
                    resolvedRelease = fetchReleaseViaWebRedirect()
                    if (resolvedRelease != null) {
                        Log.i(TAG, "Successfully resolved release ${resolvedRelease.tagName} via web redirect fallback.")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Web redirect fallback failed: ${e.message}")
                }
            }

            if (resolvedRelease == null) {
                if (rateLimited) {
                    _uiState.value = UpdateUiState.Error("GitHub API rate limit exceeded and fallback failed. Please try again later.")
                } else {
                    _uiState.value = UpdateUiState.Error("Unable to check for updates. Please check your internet connection.")
                }
                return@launch
            }

            lastCheckTimestamp = System.currentTimeMillis()
            cachedReleaseInfo = resolvedRelease

            val releaseVersion = resolvedRelease.versionName
            val latestVer = AppVersion.parse(releaseVersion)
            val installedVer = AppVersion.parse(currentVersionName)

            val updatesDir = File(context.cacheDir, "updates")
            pruneStaleUpdates(updatesDir, keepVersion = releaseVersion)

            if (latestVer.isNewerThan(installedVer)) {
                val existingApk = File(updatesDir, "Rider_APP-v${releaseVersion}.apk")
                if (existingApk.exists() && existingApk.length() > 0) {
                    val expectedHash = resolvedRelease.sha256Checksum
                    // Fail closed: cached APK MUST pass SHA-256 + package/signature/non-downgrade verification
                    val verifiedCached = !expectedHash.isNullOrBlank() &&
                        calculateSha256(existingApk).equals(expectedHash.trim(), ignoreCase = true) &&
                        verifyArchiveSecurity(existingApk) == null
                    if (verifiedCached) {
                        _uiState.value = UpdateUiState.ReadyToInstall(
                            releaseInfo = resolvedRelease,
                            apkFile = existingApk
                        )
                        return@launch
                    } else {
                        existingApk.delete()
                    }
                }

                _uiState.value = UpdateUiState.UpdateAvailable(
                    releaseInfo = resolvedRelease,
                    currentVersion = currentVersionName
                )
            } else {
                _uiState.value = UpdateUiState.UpToDate(
                    currentVersion = currentVersionName,
                    releaseNotes = resolvedRelease.releaseNotes.ifBlank { DEFAULT_V00320_NOTES }
                )
            }
        }
    }

    private fun pruneStaleUpdates(updatesDir: File, keepVersion: String) {
        if (!updatesDir.isDirectory) return
        val keepApk = "Rider_APP-v${keepVersion}.apk"
        val keepPart = "Rider_APP-v${keepVersion}.apk.part"
        updatesDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name != keepApk && file.name != keepPart) {
                file.delete()
            }
        }
    }

    private fun readApkChecksum(text: String?, apkName: String): String? {
        val parts = text?.trim()?.split(Regex("\\s+"), limit = 2) ?: return null
        if (parts.size > 1 && parts[1].removePrefix("*") != apkName) return null
        return parts[0].takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) }
    }

    @androidx.annotation.VisibleForTesting
    internal fun parseReleaseToInfo(release: GitHubRelease): AppReleaseInfo? {
        // Migration downloads are for manual use only. Never let asset order pick the update.
        val releaseVersion = release.tagName.removePrefix("v").removePrefix("V")
        if (!isValidVersionName(releaseVersion)) return null
        val apkAsset = release.assets.singleOrNull { it.name == "Rider_APP-v$releaseVersion.apk" } ?: return null

        var sha256Checksum: String? = null
        val shaAsset = release.assets.singleOrNull { it.name == "${apkAsset.name}.sha256" }

        if (shaAsset != null) {
            try {
                val shaReq = Request.Builder().url(shaAsset.downloadUrl).build()
                httpClient.newCall(shaReq).execute().use { shaResp ->
                    if (shaResp.isSuccessful) sha256Checksum = readApkChecksum(shaResp.body?.string(), apkAsset.name)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to download sha256 asset: ${e.message}")
            }
        }

        if (sha256Checksum == null && !release.body.isNullOrBlank()) {
            sha256Checksum = Regex("(?im)^SHA-256:[ \\t]*([a-f0-9]{64})[ \\t]*$")
                .find(release.body)?.groupValues?.get(1)
        }

        return AppReleaseInfo(
            versionName = releaseVersion,
            tagName = release.tagName,
            apkFileName = apkAsset.name,
            downloadUrl = apkAsset.downloadUrl,
            apkSizeBytes = apkAsset.size,
            releaseNotes = formatReleaseNotesForApp(release.body),
            publishedAt = release.publishedAt ?: "Recently",
            sha256Checksum = sha256Checksum
        )
    }

    private fun fetchReleaseViaWebRedirect(): AppReleaseInfo? {
        val nonRedirectingClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        val req = Request.Builder()
            .url(GITHUB_WEB_LATEST_URL)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36")
            .build()

        val location = nonRedirectingClient.newCall(req).execute().use { resp ->
            resp.header("Location")
        } ?: return null

        // Location header format: https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.5
        val tagName = location.substringAfterLast("/").trim()
        if (tagName.isBlank() || !tagName.startsWith("v", ignoreCase = true)) {
            return null
        }

        val releaseVersion = tagName.removePrefix("v").removePrefix("V")
        val apkFileName = "Rider_APP-v${releaseVersion}.apk"
        val apkDownloadUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$tagName/$apkFileName"
        val shaDownloadUrl = "https://github.com/$GITHUB_REPO_OWNER/$GITHUB_REPO_NAME/releases/download/$tagName/$apkFileName.sha256"

        var sha256Checksum: String? = null
        try {
            val shaReq = Request.Builder().url(shaDownloadUrl).build()
            httpClient.newCall(shaReq).execute().use { shaResp ->
                if (shaResp.isSuccessful) {
                    sha256Checksum = readApkChecksum(shaResp.body?.string(), apkFileName)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Direct sha256 fetch failed: ${e.message}")
        }

        var apkSizeBytes = 0L
        try {
            val headReq = Request.Builder().url(apkDownloadUrl).head().build()
            httpClient.newCall(headReq).execute().use { headResp ->
                if (headResp.isSuccessful) {
                    apkSizeBytes = headResp.header("Content-Length")?.toLongOrNull() ?: 0L
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Direct HEAD content-length fetch failed: ${e.message}")
        }

        return AppReleaseInfo(
            versionName = releaseVersion,
            tagName = tagName,
            apkFileName = apkFileName,
            downloadUrl = apkDownloadUrl,
            apkSizeBytes = apkSizeBytes,
            releaseNotes = DEFAULT_V00320_NOTES,
            publishedAt = "Latest Release",
            sha256Checksum = sha256Checksum
        )
    }

    fun promptDownloadConfirmation(releaseInfo: AppReleaseInfo) {
        _uiState.value = UpdateUiState.ConfirmDownload(
            releaseInfo = releaseInfo,
            currentVersion = currentVersionName
        )
    }

    fun startDownload(releaseInfo: AppReleaseInfo, scope: CoroutineScope = updateScope) {
        downloadJob?.cancel()

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        pruneStaleUpdates(updatesDir, keepVersion = releaseInfo.versionName)

        val requiredBytes = if (releaseInfo.apkSizeBytes > 0) releaseInfo.apkSizeBytes + 20_000_000 else 80_000_000
        if (updatesDir.usableSpace < requiredBytes) {
            _uiState.value = UpdateUiState.Error(
                message = "Insufficient storage space on device to download update.",
                downloadUrl = releaseInfo.downloadUrl
            )
            return
        }

        if (!isValidVersionName(releaseInfo.versionName)) {
            _uiState.value = UpdateUiState.Error(
                message = "Security violation: Invalid release version name.",
                canRetry = false,
                downloadUrl = null
            )
            return
        }
        if (!isAllowedDownloadUrl(releaseInfo.downloadUrl)) {
            _uiState.value = UpdateUiState.Error(
                message = "Security violation: Untrusted download URL rejected.",
                canRetry = false,
                downloadUrl = null
            )
            return
        }

        val partFile = File(updatesDir, "Rider_APP-v${releaseInfo.versionName}.apk.part")

        _uiState.value = UpdateUiState.Downloading(
            releaseInfo = releaseInfo,
            downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
            totalBytes = releaseInfo.apkSizeBytes,
            progressPercent = if (releaseInfo.apkSizeBytes > 0 && partFile.exists()) {
                ((partFile.length() * 100) / releaseInfo.apkSizeBytes).toInt().coerceIn(0, 99)
            } else 0,
            speedText = "Connecting..."
        )

        downloadJob = scope.launch(Dispatchers.IO) {
            val maxRetries = 5
            var attempt = 0
            var isCompleted = false
            var lastError: Exception? = null

            while (attempt < maxRetries && !isCompleted) {
                ensureActive()
                attempt++

                try {
                    val downloadedSoFar = if (partFile.exists()) partFile.length() else 0L

                    // Check if file is already fully downloaded
                    if (releaseInfo.apkSizeBytes > 0 && downloadedSoFar >= releaseInfo.apkSizeBytes) {
                        Log.i(TAG, "Part file already matches target size ($downloadedSoFar bytes). Verifying integrity.")
                        isCompleted = true
                        break
                    }

                    val reqBuilder = Request.Builder()
                        .url(releaseInfo.downloadUrl)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; ${Build.MODEL}) RiderVoice/${currentVersionName}")
                        .header("Accept", "application/octet-stream")
                        .header("Accept-Encoding", "identity")

                    if (downloadedSoFar > 0) {
                        reqBuilder.header("Range", "bytes=$downloadedSoFar-")
                        Log.i(TAG, "Resuming update download at byte $downloadedSoFar (attempt $attempt/$maxRetries)")
                    }

                    downloadHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                        val code = response.code

                        if (code != 200 && code != 206) {
                            if (code == 416) {
                                Log.w(TAG, "HTTP 416 Range Not Satisfiable. Resetting partial file and restarting.")
                                partFile.delete()
                                return@use
                            }
                            throw java.io.IOException("Download server returned HTTP $code.")
                        }

                        val isResume = (code == 206)
                        val body = response.body ?: throw java.io.IOException("Empty response body from download server")
                        val totalLength = when {
                            isResume -> {
                                val contentRange = response.header("Content-Range")
                                val totalFromRange = contentRange?.substringAfterLast("/")?.toLongOrNull()
                                totalFromRange ?: if (releaseInfo.apkSizeBytes > 0) releaseInfo.apkSizeBytes else (downloadedSoFar + body.contentLength())
                            }
                            body.contentLength() > 0 -> body.contentLength()
                            releaseInfo.apkSizeBytes > 0 -> releaseInfo.apkSizeBytes
                            else -> 0L
                        }

                        val append = isResume && downloadedSoFar > 0
                        if (!append && partFile.exists()) {
                            partFile.delete()
                        }

                        body.byteStream().use { input ->
                            FileOutputStream(partFile, append).use { output ->
                                val buffer = ByteArray(64 * 1024) // 64 KB buffer for high-bandwidth mobile streaming
                                var bytesRead: Int
                                var totalDownloaded = if (append) downloadedSoFar else 0L
                                var lastTimestamp = System.currentTimeMillis()
                                var bytesSinceLastTimestamp = 0L

                                while (input.read(buffer).also { bytesRead = it } != -1) {
                                    ensureActive()

                                    output.write(buffer, 0, bytesRead)
                                    totalDownloaded += bytesRead
                                    bytesSinceLastTimestamp += bytesRead

                                    val now = System.currentTimeMillis()
                                    val elapsed = now - lastTimestamp
                                    if (elapsed >= 500) {
                                        val speedBps = (bytesSinceLastTimestamp.toDouble() / (elapsed / 1000.0)).toLong()
                                        val currentSpeedText = formatSpeed(speedBps)
                                        lastTimestamp = now
                                        bytesSinceLastTimestamp = 0L

                                        val progressPercent = if (totalLength > 0) {
                                            ((totalDownloaded * 100) / totalLength).toInt().coerceIn(0, 99)
                                        } else 0

                                        _uiState.value = UpdateUiState.Downloading(
                                            releaseInfo = releaseInfo,
                                            downloadedBytes = totalDownloaded,
                                            totalBytes = totalLength,
                                            progressPercent = progressPercent,
                                            speedText = currentSpeedText
                                        )
                                    }
                                }
                                output.flush()
                            }
                        }

                        if (totalLength <= 0 || partFile.length() >= totalLength) {
                            isCompleted = true
                        } else {
                            Log.w(TAG, "Stream ended prematurely: got ${partFile.length()} of $totalLength bytes. Retrying...")
                        }
                    }

                } catch (e: CancellationException) {
                    _uiState.value = UpdateUiState.Idle
                    return@launch
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "Download attempt $attempt failed with: ${e.message}. Retrying...")
                    if (attempt < maxRetries) {
                        val backoffMs = (attempt * 1200L).coerceAtMost(4000L)
                        val bytesSoFar = if (partFile.exists()) partFile.length() else 0L
                        val total = if (releaseInfo.apkSizeBytes > 0) releaseInfo.apkSizeBytes else bytesSoFar
                        val pct = if (total > 0) ((bytesSoFar * 100) / total).toInt().coerceIn(0, 99) else 0

                        _uiState.value = UpdateUiState.Downloading(
                            releaseInfo = releaseInfo,
                            downloadedBytes = bytesSoFar,
                            totalBytes = total,
                            progressPercent = pct,
                            speedText = "Reconnecting (attempt $attempt)..."
                        )
                        delay(backoffMs)
                    }
                }
            }

            if (isCompleted) {
                verifyAndPrepareInstall(partFile, releaseInfo)
            } else {
                val errorMsg = lastError?.localizedMessage ?: "Connection interrupted."
                _uiState.value = UpdateUiState.Error(
                    message = "Download failed: $errorMsg\n\nYou can retry or tap 'Download in Browser'.",
                    canRetry = true,
                    downloadUrl = releaseInfo.downloadUrl
                )
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _uiState.value = UpdateUiState.Idle
    }

    @androidx.annotation.VisibleForTesting
    internal fun verifyAndPrepareInstall(tempFile: File, releaseInfo: AppReleaseInfo) {
        _uiState.value = UpdateUiState.Verifying(releaseInfo)

        try {

            if (!tempFile.exists() || tempFile.length() <= 0) {
                tempFile.delete()
                _uiState.value = UpdateUiState.Error("Downloaded update file is missing or empty.")
                return
            }

            // F-16: Fail closed when no checksum is provided in release
            if (releaseInfo.sha256Checksum.isNullOrBlank()) {
                tempFile.delete()
                _uiState.value = UpdateUiState.Error("Update verification failed: release is missing required SHA-256 checksum. Download rejected.")
                return
            }

            val computedHash = calculateSha256(tempFile)
            if (!computedHash.equals(releaseInfo.sha256Checksum.trim(), ignoreCase = true)) {
                tempFile.delete()
                _uiState.value = UpdateUiState.Error("Update integrity verification failed (checksum mismatch). Download rejected.")
                return
            }

            val securityError = verifyArchiveSecurity(tempFile)
            if (securityError != null) {
                tempFile.delete()
                _uiState.value = UpdateUiState.Error(securityError, canRetry = false)
                return
            }

            if (!isValidVersionName(releaseInfo.versionName)) {
                tempFile.delete()
                _uiState.value = UpdateUiState.Error("Security violation: Invalid release version name (${releaseInfo.versionName}). Download rejected.")
                return
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val finalApkFile = File(updatesDir, "Rider_APP-v${releaseInfo.versionName}.apk")
            if (finalApkFile.exists()) finalApkFile.delete()

            val success = tempFile.renameTo(finalApkFile)
            val targetFile = if (success) finalApkFile else tempFile

            _uiState.value = UpdateUiState.ReadyToInstall(
                releaseInfo = releaseInfo,
                apkFile = targetFile
            )

            // Go straight to install (or to the permission screen) without another tap.
            // If the app is in the background Android blocks activity launches, so the
            // ReadyToInstall dialog stays as the fallback.
            if (isAppVisible) installUpdate(targetFile, releaseInfo)

        } catch (e: Exception) {
            tempFile.delete()
            _uiState.value = UpdateUiState.Error("Verification error: ${e.localizedMessage ?: "Unknown verification fault"}")
        }
    }

    /**
     * Validates an APK archive's package ID, signing certificate (API-level safe for API <28, 28-32, and 33+),
     * and non-downgrade version constraints. Returns null if valid, or a user-facing error message if rejected.
     */
    @androidx.annotation.VisibleForTesting
    internal fun verifyArchiveSecurity(apkFile: File): String? {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        } ?: return "Downloaded file is not a valid Android application package (APK)."

        if (packageInfo.packageName != context.packageName) {
            return "Security violation: Package ID (${packageInfo.packageName}) does not match RiderVoice (${context.packageName})."
        }

        // SEC-2: Verify signing certificate matches currently installed app (API 33+, API 28-32, and API <28 safe)
        try {
            val currentSignatures = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                    ).signingInfo?.apkContentsSigners
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    ).signingInfo?.apkContentsSigners
                }
                else -> {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
                }
            }

            val archiveSignatures = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    context.packageManager.getPackageArchiveInfo(
                        apkFile.absolutePath,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                    )?.signingInfo?.apkContentsSigners
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageArchiveInfo(
                        apkFile.absolutePath,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    )?.signingInfo?.apkContentsSigners
                }
                else -> {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)?.signatures
                }
            }

            if (archiveSignatures == null || archiveSignatures.isEmpty()) {
                return "Security violation: APK archive has no verifiable signing certificates. Update rejected."
            }

            if (currentSignatures == null || currentSignatures.isEmpty()) {
                return "Security violation: Unable to verify installed app signing certificate. Update rejected."
            }

            // Both normal releases and the completed migration have one current production signer.
            val archiveSigner = archiveSignatures.singleOrNull()
            if (archiveSigner == null || currentSignatures.singleOrNull() != archiveSigner) {
                return context.getString(R.string.update_signer_mismatch)
            }
            val expectedPin = BuildConfig.EXPECTED_SIGNER_SHA256.replace(":", "").trim()
            if (expectedPin.isNotEmpty() && !sha256Hex(archiveSigner.toByteArray()).equals(expectedPin, ignoreCase = true)) {
                return context.getString(R.string.update_signer_mismatch)
            }
        } catch (certEx: Throwable) {
            Log.e(TAG, "Signing certificate verification failed closed: ${certEx.message}")
            return "Security violation: APK signing certificate verification failed (${certEx.javaClass.simpleName}). Update rejected."
        }

        val archiveVersion = AppVersion.parse(packageInfo.versionName)
        val installedVersion = AppVersion.parse(currentVersionName)

        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }

        if (archiveVersion < installedVersion || archiveVersionCode < currentVersionCode) {
            return "Downgrade attack rejected: Downloaded version ($archiveVersion / code $archiveVersionCode) is older than currently installed ($installedVersion / code $currentVersionCode)."
        }

        return null
    }

    fun installUpdate(apkFile: File, releaseInfo: AppReleaseInfo) {
        if (!apkFile.exists()) {
            _uiState.value = UpdateUiState.Error("Installation file could not be found.")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                pendingInstall = apkFile to releaseInfo
                _uiState.value = UpdateUiState.RequestUnknownSourcesPermission(apkFile, releaseInfo)
                // Open the "Allow from this source" screen right away; the install resumes
                // automatically when the user returns with the permission granted.
                if (isAppVisible) openUnknownSourcesSettings()
                return
            }
        }
        pendingInstall = null

        try {
            _uiState.value = UpdateUiState.Installing(apkFile, releaseInfo)

            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            }

            // Explicitly grant read uri permission to all resolving installer packages
            val resInfoList = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            for (resolveInfo in resInfoList) {
                context.grantUriPermission(
                    resolveInfo.activityInfo.packageName,
                    contentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }

            val currentAct = currentActivityRef?.get()
            if (currentAct != null && !currentAct.isFinishing && !currentAct.isDestroyed) {
                currentAct.startActivity(intent)
            } else {
                context.startActivity(intent)
            }

        } catch (e: Exception) {
            _uiState.value = UpdateUiState.Error("Failed to launch package installer: ${e.localizedMessage ?: "Unknown error"}")
        }
    }

    fun openUnknownSourcesSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = android.net.Uri.parse("package:${context.packageName}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        }
    }

    fun dismissUpdate() {
        pendingInstall = null
        _uiState.value = UpdateUiState.Idle
    }

    private fun calculateSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        return when {
            bytesPerSecond >= 1024 * 1024 -> "%.1f MB/s".format(bytesPerSecond.toDouble() / (1024 * 1024))
            bytesPerSecond >= 1024 -> "%d KB/s".format(bytesPerSecond / 1024)
            else -> "$bytesPerSecond B/s"
        }
    }
}
