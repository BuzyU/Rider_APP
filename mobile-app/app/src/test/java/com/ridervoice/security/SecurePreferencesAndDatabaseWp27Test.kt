package com.ridervoice.security

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.ridervoice.data.local.RideDatabase
import com.ridervoice.data.local.entities.ConvoyEventEntity
import com.ridervoice.data.local.entities.RideSessionEntity
import com.ridervoice.di.AppModule
import com.ridervoice.diagnostics.data.DiagnosticsDatabase
import com.ridervoice.state.AppEvents
import com.ridervoice.utils.EmergencyNumbers
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class SecurePreferencesAndDatabaseWp27Test {

    @After
    fun tearDown() {
        EmergencyNumbers.updateCachedCountry(null)
    }

    @Test
    fun okHttpInterceptor_usesSingletonSecurePreferences_encryptedCreateCalledOnceAcross20Requests() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val createCalls = AtomicInteger(0)
        val backingPrefs = context.getSharedPreferences("test_mock_encrypted_prefs", Context.MODE_PRIVATE)
        backingPrefs.edit().clear().commit()

        val singletonPrefs = SecurePreferences(context) {
            createCalls.incrementAndGet()
            backingPrefs
        }
        singletonPrefs.saveEmergencyCountry("GB")

        mockkStatic(com.google.firebase.auth.FirebaseAuth::class)
        try {
            val mockAuth = mockk<com.google.firebase.auth.FirebaseAuth>(relaxed = true)
            every { mockAuth.currentUser } returns null
            every { com.google.firebase.auth.FirebaseAuth.getInstance() } returns mockAuth

            val baseClient = AppModule.provideOkHttpClient(context, AppEvents(), singletonPrefs)
            val capturedCountries = mutableListOf<String?>()
            val testClient = baseClient.newBuilder()
                .addInterceptor(Interceptor { chain ->
                    capturedCountries.add(chain.request().header("X-Country"))
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                })
                .build()

            repeat(20) { idx ->
                val req = Request.Builder().url("https://api.ridervoice.test/ping/$idx").build()
                testClient.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
            }

            assertEquals("EncryptedSharedPreferences factory must be called exactly once", 1, createCalls.get())
            assertEquals(20, capturedCountries.size)
            assertTrue(capturedCountries.all { it == "GB" })
        } finally {
            unmockkStatic(com.google.firebase.auth.FirebaseAuth::class)
        }
    }

    @Test
    fun securePreferences_keystoreFailure_failsClosedWithZeroPlaintextFallbackWrites() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sharedPrefsDir = File(context.filesDir.parentFile, "shared_prefs").apply { mkdirs() }
        val legacyPlaintextFile = File(sharedPrefsDir, "secure_prefs_unencrypted_fallback.xml")
        legacyPlaintextFile.writeText("<map><string name=\"token\">stale-secret</string></map>")
        assertTrue(legacyPlaintextFile.exists())

        val prefs = SecurePreferences(context) {
            throw GeneralSecurityException("Simulated AndroidKeyStore permanent failure")
        }

        assertTrue("KeyStore failure must flag keystoreRecoveryRequired", prefs.keystoreRecoveryRequired)
        assertFalse("Legacy plaintext fallback file must be purged on init", legacyPlaintextFile.exists())

        prefs.saveToken("ephemeral-secret-token")
        assertEquals("ephemeral-secret-token", prefs.getToken())

        // Verify zero writes to any unencrypted fallback SharedPreferences
        val fallbackSp: SharedPreferences = context.getSharedPreferences(
            "secure_prefs_unencrypted_fallback",
            Context.MODE_PRIVATE
        )
        assertTrue("Unencrypted fallback prefs must have zero entries", fallbackSp.all.isEmpty())
        assertFalse("Unencrypted fallback XML must not be recreated", legacyPlaintextFile.exists())
    }

    @Test
    fun displayPreferences_fastHelpersReadMirroredLocaleAndThemeWithoutKeyStore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backing = context.getSharedPreferences("test_enc_display", Context.MODE_PRIVATE)
        backing.edit().clear().commit()
        context.getSharedPreferences(SecurePreferences.DISPLAY_PREFS_FILE, Context.MODE_PRIVATE)
            .edit().clear().commit()

        val prefs = SecurePreferences(context) { backing }
        prefs.saveAppLanguage("hi")
        prefs.saveBoolean(SecurePreferences.KEY_DARK_THEME_ENABLED, true)

        assertEquals("hi", SecurePreferences.readAppLanguageFast(context))
        assertTrue(SecurePreferences.readDarkThemeFast(context))
    }

    @Test
    fun rideDatabase_migrationsAndCascadeFkAndRetentionWork() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_ride_migration_wp27.db"
        context.deleteDatabase(dbName)

        // Create a v1 database manually and run MIGRATION_1_2 -> MIGRATION_2_3 -> MIGRATION_3_4
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE `ride_sessions` (`id` TEXT NOT NULL, `roomName` TEXT NOT NULL, `startTime` INTEGER NOT NULL, `endTime` INTEGER, `totalDistanceMeters` REAL NOT NULL, `isSynced` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE `raw_waypoints` (`id` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `lat` REAL NOT NULL, `lng` REAL NOT NULL, `speedMps` REAL NOT NULL, `heading` REAL NOT NULL, `timestamp` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE `convoy_events` (`id` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `eventType` TEXT NOT NULL, `lat` REAL NOT NULL, `lng` REAL NOT NULL, `timestamp` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("INSERT INTO `ride_sessions` VALUES ('s-valid', 'Hill Run', 1000, 2000, 5000.0, 1)")
                        db.execSQL("INSERT INTO `convoy_events` VALUES ('e-valid', 's-valid', 'STOP', 18.5, 73.8, 1500)")
                        db.execSQL("INSERT INTO `convoy_events` VALUES ('e-orphan', 's-missing', 'STOP', 18.5, 73.8, 1600)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        helper.writableDatabase.close()

        val db = Room.databaseBuilder(context, RideDatabase::class.java, dbName)
            .addMigrations(
                RideDatabase.MIGRATION_1_2,
                RideDatabase.MIGRATION_2_3,
                RideDatabase.MIGRATION_3_4
            )
            .allowMainThreadQueries()
            .build()

        try {
            val dao = db.rideDao()
            val migratedSession = dao.getSessionById("s-valid")
            assertNotNull(migratedSession)
            assertEquals("PRIVATE", migratedSession!!.privacyState)

            // Orphan convoy_event must be cleaned during v3->v4 FK migration; valid event retained
            assertEquals(1, dao.getEventsForSession("s-valid").size)
            assertTrue(dao.getEventsForSession("s-missing").isEmpty())

            // Verify indexes exist on ride_sessions and convoy_events
            val indexes = mutableSetOf<String>()
            db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='index'").use { c ->
                while (c.moveToNext()) indexes.add(c.getString(0))
            }
            assertTrue(indexes.contains("index_ride_sessions_startTime"))
            assertTrue(indexes.contains("index_ride_sessions_isSynced"))
            assertTrue(indexes.contains("index_convoy_events_sessionId"))
            assertTrue(indexes.contains("index_raw_waypoints_sessionId"))

            // Deleting parent ride_session must CASCADE delete child convoy_events
            dao.insertSession(RideSessionEntity(id = "s-cascade", roomName = "Loop", startTime = 5000L, isSynced = true))
            dao.insertEvent(ConvoyEventEntity(id = "e-cascade", sessionId = "s-cascade", eventType = "SOS", lat = 1.0, lng = 2.0, timestamp = 5100L))
            assertEquals(1, dao.getEventsForSession("s-cascade").size)
            dao.deleteSession("s-cascade")
            assertTrue("CASCADE FK must delete child convoy_events", dao.getEventsForSession("s-cascade").isEmpty())

            // Retention pruning removes old synced sessions only
            val pruned = dao.pruneOldSyncedSessions(cutoffTimestamp = 2000L)
            assertEquals(1, pruned)
            assertNull(dao.getSessionById("s-valid"))
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun diagnosticsDatabase_migration1To2CreatesAllSecondaryIndexes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_diag_migration_wp27.db"
        context.deleteDatabase(dbName)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE `diag_session` (`localSessionId` TEXT NOT NULL, `convoyId` TEXT NOT NULL, `runId` TEXT, `startedAt` INTEGER NOT NULL, `state` TEXT NOT NULL, `lastSeq` INTEGER NOT NULL, PRIMARY KEY(`localSessionId`))")
                        db.execSQL("CREATE TABLE `diag_sample` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `localSessionId` TEXT NOT NULL, `type` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE `diag_outbox` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `localSessionId` TEXT NOT NULL, `seq` INTEGER NOT NULL, `type` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `lastError` TEXT, `createdAt` INTEGER NOT NULL)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        helper.writableDatabase.close()

        val db = Room.databaseBuilder(context, DiagnosticsDatabase::class.java, dbName)
            .addMigrations(DiagnosticsDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()

        try {
            val indexes = mutableSetOf<String>()
            db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='index'").use { c ->
                while (c.moveToNext()) indexes.add(c.getString(0))
            }
            assertTrue(indexes.contains("index_diag_outbox_localSessionId"))
            assertTrue(indexes.contains("index_diag_outbox_createdAt"))
            assertTrue(indexes.contains("index_diag_outbox_seq_id"))
            assertTrue(indexes.contains("index_diag_sample_localSessionId"))
            assertTrue(indexes.contains("index_diag_sample_createdAt"))
            assertTrue(indexes.contains("index_diag_session_state"))
            assertTrue(indexes.contains("index_diag_session_startedAt"))
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
