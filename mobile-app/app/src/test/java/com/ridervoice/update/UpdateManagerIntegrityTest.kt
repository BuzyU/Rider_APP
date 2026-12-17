package com.ridervoice.update

import android.app.Application
import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateManagerIntegrityTest {

    @Test
    fun standardUpdateUsesOnlyTheTaggedApkAndItsMatchingChecksum() {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns mockk<Application>(relaxed = true)
        val manager = UpdateManager(context)
        val apk = "Rider_APP-v0.0.3.39.apk"
        val hash = "a".repeat(64)
        val unrelated = "b".repeat(64)
        fun asset(name: String) = GitHubAsset(name, 123, "https://github.com/BuzyU/Rider_APP/$name")
        val release = GitHubRelease("v0.0.3.39", null, "Migration digest $unrelated", null,
            listOf(asset("migration.apk"), asset("migration.apk.sha256"), asset("migration.zip"),
                asset(apk), asset("$apk.sha256")))
        var checksumText = "$hash  $apk\n"
        manager.httpClient = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("$apk.sha256", chain.request().url.pathSegments.last())
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(okhttp3.ResponseBody.create(null, checksumText)).build()
        }.build()
        val info = requireNotNull(manager.parseReleaseToInfo(release))
        assertEquals(apk, info.apkFileName)
        assertEquals(hash, info.sha256Checksum)
        checksumText = "$unrelated  migration.apk"
        assertEquals(null, manager.parseReleaseToInfo(release)?.sha256Checksum)
        val fallback = release.copy(body = "Migration digest $unrelated\nSHA-256: $hash")
        assertEquals(hash, manager.parseReleaseToInfo(fallback)?.sha256Checksum)
        assertEquals(null, manager.parseReleaseToInfo(release.copy(assets = release.assets.take(3))))
    }

    @Test
    @Suppress("DEPRECATION")
    fun mismatchedOrExtraSignersBlockInstallationWithoutRetry() {
        val context = mockk<Context>(relaxed = true)
        val pm = mockk<android.content.pm.PackageManager>()
        every { context.applicationContext } returns mockk<Application>(relaxed = true)
        every { context.packageName } returns "com.ridervoice"
        every { context.packageManager } returns pm
        every { context.getString(com.ridervoice.R.string.update_signer_mismatch) } returns "Signing key mismatch"
        val installed = mockk<android.content.pm.Signature>()
        val other = mockk<android.content.pm.Signature>()
        val current = android.content.pm.PackageInfo().apply { signatures = arrayOf(installed) }
        val archive = android.content.pm.PackageInfo().apply {
            packageName = "com.ridervoice"
            versionName = "9.9.9"
            versionCode = 999999
        }
        every { pm.getPackageInfo("com.ridervoice", any<Int>()) } returns current
        every { pm.getPackageArchiveInfo(any(), any<Int>()) } returns archive
        val manager = UpdateManager(context)
        val file = File.createTempFile("rv-signer", ".apk")
        try {
            archive.signatures = arrayOf(installed)
            assertEquals(null, manager.verifyArchiveSecurity(file))
            archive.signatures = arrayOf(installed, other)
            assertEquals("Signing key mismatch", manager.verifyArchiveSecurity(file))
            archive.signatures = arrayOf(other)
            file.writeText("test")
            val info = AppReleaseInfo("9.9.9", "v9.9.9", file.name, "https://github.com/test.apk",
                file.length(), "", "", UpdateManager.sha256Hex(file.readBytes()))
            manager.verifyAndPrepareInstall(file, info)
            val state = manager.uiState.value as UpdateUiState.Error
            assertEquals("Signing key mismatch", state.message)
            assertFalse(state.canRetry)
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test
    fun verifyAndPrepareInstall_failsClosed_whenChecksumMissing() {
        val mockContext = mockk<Context>(relaxed = true)
        val mockApp = mockk<Application>(relaxed = true)
        every { mockContext.applicationContext } returns mockApp

        val updateManager = UpdateManager(mockContext)

        val tempFile = File.createTempFile("test_ota_", ".apk")
        tempFile.writeText("fake apk binary payload")
        assertTrue(tempFile.exists())

        val releaseWithoutChecksum = AppReleaseInfo(
            versionName = "0.0.99",
            tagName = "v0.0.99",
            apkFileName = "app-debug.apk",
            downloadUrl = "https://example.com/app.apk",
            apkSizeBytes = tempFile.length(),
            releaseNotes = "Missing checksum",
            publishedAt = "2026-01-01T00:00:00Z",
            sha256Checksum = null
        )

        updateManager.verifyAndPrepareInstall(tempFile, releaseWithoutChecksum)

        val state = updateManager.uiState.value
        assertTrue("Expected UpdateUiState.Error, got $state", state is UpdateUiState.Error)
        val errorMsg = (state as UpdateUiState.Error).message
        assertTrue("Error must explain missing checksum, was: $errorMsg", errorMsg.contains("missing required SHA-256 checksum"))
        assertFalse("Temp file must be deleted on integrity failure", tempFile.exists())
    }

    @Test
    fun verifyAndPrepareInstall_failsClosed_whenChecksumBlank() {
        val mockContext = mockk<Context>(relaxed = true)
        val mockApp = mockk<Application>(relaxed = true)
        every { mockContext.applicationContext } returns mockApp

        val updateManager = UpdateManager(mockContext)

        val tempFile = File.createTempFile("test_ota_blank_", ".apk")
        tempFile.writeText("fake apk binary payload")

        val releaseWithBlankChecksum = AppReleaseInfo(
            versionName = "0.0.99",
            tagName = "v0.0.99",
            apkFileName = "app-debug.apk",
            downloadUrl = "https://example.com/app.apk",
            apkSizeBytes = tempFile.length(),
            releaseNotes = "Blank checksum",
            publishedAt = "2026-01-01T00:00:00Z",
            sha256Checksum = "   "
        )

        updateManager.verifyAndPrepareInstall(tempFile, releaseWithBlankChecksum)

        val state = updateManager.uiState.value
        assertTrue("Expected UpdateUiState.Error, got $state", state is UpdateUiState.Error)
        assertFalse("Temp file must be deleted on integrity failure", tempFile.exists())
    }

    @Test
    fun verifyAndPrepareInstall_failsClosed_whenChecksumMismatched() {
        val mockContext = mockk<Context>(relaxed = true)
        val mockApp = mockk<Application>(relaxed = true)
        every { mockContext.applicationContext } returns mockApp

        val updateManager = UpdateManager(mockContext)

        val tempFile = File.createTempFile("test_ota_mismatch_", ".apk")
        tempFile.writeText("fake apk binary payload")

        val releaseWithWrongChecksum = AppReleaseInfo(
            versionName = "0.0.99",
            tagName = "v0.0.99",
            apkFileName = "app-debug.apk",
            downloadUrl = "https://example.com/app.apk",
            apkSizeBytes = tempFile.length(),
            releaseNotes = "Wrong checksum",
            publishedAt = "2026-01-01T00:00:00Z",
            sha256Checksum = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        )

        updateManager.verifyAndPrepareInstall(tempFile, releaseWithWrongChecksum)

        val state = updateManager.uiState.value
        assertTrue("Expected UpdateUiState.Error, got $state", state is UpdateUiState.Error)
        val errorMsg = (state as UpdateUiState.Error).message
        assertTrue("Error must report checksum mismatch, was: $errorMsg", errorMsg.contains("checksum mismatch"))
        assertFalse("Temp file must be deleted on mismatch", tempFile.exists())
    }

    @Test
    fun cachedApk_withMissingChecksum_failsClosedAndDeletesUntrustedCache() {
        val tempCache = java.nio.file.Files.createTempDirectory("rv_update_cache_test").toFile()
        try {
            val updatesDir = File(tempCache, "updates").apply { mkdirs() }
            val cachedApk = File(updatesDir, "Rider_APP-v9.9.9.apk").apply {
                writeText("unverified cached payload")
            }
            assertTrue(cachedApk.exists())

            val mockContext = mockk<Context>(relaxed = true)
            val mockApp = mockk<Application>(relaxed = true)
            val mockPrefs = mockk<android.content.SharedPreferences>(relaxed = true)
            every { mockContext.applicationContext } returns mockApp
            every { mockContext.cacheDir } returns tempCache
            every { mockContext.getSharedPreferences(any(), any()) } returns mockPrefs

            val releaseJson = """
                {
                  "tag_name": "v9.9.9",
                  "name": "v9.9.9",
                  "body": "Release without sha256",
                  "published_at": "2026-11-21T00:00:00Z",
                  "assets": [
                    {
                      "name": "Rider_APP-v9.9.9.apk",
                      "size": 1024,
                      "browser_download_url": "https://example.com/Rider_APP-v9.9.9.apk"
                    }
                  ]
                }
            """.trimIndent()

            val fakeClient = okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(okhttp3.ResponseBody.create(null, releaseJson))
                        .build()
                }
                .build()

            val manager = UpdateManager(mockContext)
            manager.httpClient = fakeClient

            kotlinx.coroutines.runBlocking {
                manager.checkForUpdates(this, forceRefresh = true)
            }

            val state = manager.uiState.value
            assertTrue(
                "Cached APK without checksum must NEVER fast-path to ReadyToInstall; got $state",
                state is UpdateUiState.UpdateAvailable
            )
            assertFalse("Untrusted cached APK must be deleted", cachedApk.exists())
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun verifyArchiveSecurity_failsClosed_whenArchiveSignaturesNullOrEmpty() {
        val mockContext = mockk<Context>(relaxed = true)
        val mockApp = mockk<Application>(relaxed = true)
        val mockPm = mockk<android.content.pm.PackageManager>(relaxed = true)
        every { mockContext.applicationContext } returns mockApp
        every { mockContext.packageName } returns "com.ridervoice"
        every { mockContext.packageManager } returns mockPm

        val pkgInfo = android.content.pm.PackageInfo().apply {
            packageName = "com.ridervoice"
            versionName = "9.9.9"
            @Suppress("DEPRECATION")
            versionCode = 99999999
            @Suppress("DEPRECATION")
            signatures = emptyArray()
        }
        @Suppress("DEPRECATION")
        every { mockPm.getPackageArchiveInfo(any(), any<Int>()) } returns pkgInfo
        @Suppress("DEPRECATION")
        every { mockPm.getPackageInfo("com.ridervoice", any<Int>()) } returns pkgInfo

        val manager = UpdateManager(mockContext)
        val tempFile = File.createTempFile("test_ota_nosig_", ".apk")
        try {
            val error = manager.verifyArchiveSecurity(tempFile)
            assertTrue("Missing archive signatures must fail closed, got: $error", error != null && error.contains("signing certificate", ignoreCase = true))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun verifyArchiveSecurity_failsClosed_whenPackageManagerThrows() {
        val mockContext = mockk<Context>(relaxed = true)
        val mockApp = mockk<Application>(relaxed = true)
        val mockPm = mockk<android.content.pm.PackageManager>(relaxed = true)
        every { mockContext.applicationContext } returns mockApp
        every { mockContext.packageName } returns "com.ridervoice"
        every { mockContext.packageManager } returns mockPm

        val basicPkgInfo = android.content.pm.PackageInfo().apply {
            packageName = "com.ridervoice"
            versionName = "9.9.9"
        }
        @Suppress("DEPRECATION")
        every { mockPm.getPackageArchiveInfo(any(), 0) } returns basicPkgInfo
        @Suppress("DEPRECATION")
        every { mockPm.getPackageInfo("com.ridervoice", any<Int>()) } throws SecurityException("Simulated PM failure")

        val manager = UpdateManager(mockContext)
        val tempFile = File.createTempFile("test_ota_pmerr_", ".apk")
        try {
            val error = manager.verifyArchiveSecurity(tempFile)
            assertTrue("PackageManager exception must fail closed, got: $error", error != null && error.contains("Security violation", ignoreCase = true))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun versionNameSanitization_andDownloadUrlAllowlist_rejectUntrustedInputs() {
        assertFalse(UpdateManager.isValidVersionName("../evil"))
        assertFalse(UpdateManager.isValidVersionName("0.0.3/../../etc"))
        assertFalse(UpdateManager.isValidVersionName(""))
        assertTrue(UpdateManager.isValidVersionName("0.0.3.37"))
        assertTrue(UpdateManager.isValidVersionName("1.2.3-beta.1"))

        assertFalse(UpdateManager.isAllowedDownloadUrl("http://github.com/BuzyU/Rider_APP/releases/download/v1/app.apk"))
        assertFalse(UpdateManager.isAllowedDownloadUrl("https://evil.example.com/app.apk"))
        assertFalse(UpdateManager.isAllowedDownloadUrl("https://github.com.evil.com/app.apk"))
        assertTrue(UpdateManager.isAllowedDownloadUrl("https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.37/Rider_APP-v0.0.3.37.apk"))
        assertTrue(UpdateManager.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/foo.apk"))
    }
}
