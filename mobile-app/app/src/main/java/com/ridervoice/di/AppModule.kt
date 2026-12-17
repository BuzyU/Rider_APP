package com.ridervoice.di

import com.ridervoice.BuildConfig
import com.ridervoice.network.ApiService
import com.ridervoice.utils.Constants
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    object AuthTokenCache {
        private data class Entry(val uid: String, val token: String, val expiryTime: Long)
        private val stateLock = Any()
        private val refreshLock = Any()
        @Volatile private var entry: Entry? = null
        @Volatile private var forceRefreshNext: Boolean = false
        private var clearGeneration: Long = 0L
        private var lastInvalidatedToken: String? = null

        val cachedToken: String? get() = entry?.token
        val expiryTime: Long get() = entry?.expiryTime ?: 0L

        fun getOrFetch(
            uid: String,
            nowMs: Long,
            fetcher: (forceRefresh: Boolean) -> String?
        ): String? {
            val fast = entry
            if (!forceRefreshNext && fast != null && fast.uid == uid && fast.expiryTime > nowMs) {
                return fast.token
            }
            // Serialize network token refreshes on refreshLock while keeping clear()/markUnauthorized()
            // lock-free wrt network I/O (only taking fast stateLock, never blocking the Main Thread).
            synchronized(refreshLock) {
                val startClearGen: Long
                val force: Boolean
                synchronized(stateLock) {
                    val current = entry
                    if (!forceRefreshNext && current != null && current.uid == uid && current.expiryTime > nowMs) {
                        return current.token
                    }
                    startClearGen = clearGeneration
                    force = forceRefreshNext
                }
                val fetched = fetcher(force)
                if (fetched != null) {
                    val auth = runCatching {
                        com.google.firebase.auth.FirebaseAuth.getInstance()
                    }.getOrNull()
                    synchronized(stateLock) {
                        // Distinguish JVM unit tests (auth == null) from signed-out state (auth.currentUser == null)
                        val stillSameUser = auth == null || auth.currentUser?.uid == uid
                        if (clearGeneration == startClearGen && stillSameUser) {
                            entry = Entry(uid = uid, token = fetched, expiryTime = nowMs + 45 * 60 * 1000)
                            forceRefreshNext = false
                            lastInvalidatedToken = null
                        }
                    }
                }
                return fetched
            }
        }

        fun markUnauthorized(failedToken: String? = null) {
            synchronized(stateLock) {
                val current = entry
                if (failedToken != null) {
                    if (current != null && current.token != failedToken) {
                        // A newer token has already replaced the failed one; do not wipe it
                        return
                    }
                    if (current == null && lastInvalidatedToken == failedToken) {
                        // Duplicate 401 for an already-invalidated token while refresh is in flight
                        return
                    }
                    lastInvalidatedToken = failedToken
                }
                clearGeneration++
                entry = null
                forceRefreshNext = true
            }
        }

        fun clear() {
            synchronized(stateLock) {
                clearGeneration++
                entry = null
                forceRefreshNext = false
                lastInvalidatedToken = null
            }
        }
    }

    internal fun createTokenRefreshAuthenticator(
        refreshToken: (failedToken: String?) -> String?
    ): okhttp3.Authenticator = okhttp3.Authenticator { _, response ->
        // Abort after 1 retry so revoked/signed-out users never enter an infinite 401 loop
        var priorCount = 1
        var prior = response.priorResponse
        while (prior != null) {
            priorCount++
            prior = prior.priorResponse
        }
        if (priorCount >= 2) return@Authenticator null

        val authHeader = response.request.header("Authorization")
        val failedToken = authHeader?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotEmpty() }
        val freshToken = refreshToken(failedToken) ?: return@Authenticator null

        response.request.newBuilder()
            .header("Authorization", "Bearer $freshToken")
            .build()
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
        appEvents: com.ridervoice.state.AppEvents,
        securePreferences: com.ridervoice.security.SecurePreferences
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .authenticator(createTokenRefreshAuthenticator { failedToken ->
                val user = runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser }.getOrNull()
                    ?: return@createTokenRefreshAuthenticator null
                AuthTokenCache.markUnauthorized(failedToken)
                AuthTokenCache.getOrFetch(
                    uid = user.uid,
                    nowMs = System.currentTimeMillis()
                ) { _ ->
                    try {
                        com.google.android.gms.tasks.Tasks.await(
                            user.getIdToken(true),
                            15,
                            java.util.concurrent.TimeUnit.SECONDS
                        ).token
                    } catch (e: Exception) {
                        if (e is InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        null
                    }
                }
            })

        if (com.ridervoice.BuildConfig.DEBUG) {
            builder.addInterceptor(HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BODY
                redactHeader("Authorization")
            })
        }

        return builder
            .addInterceptor { chain ->

                var token: String? = null
                val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
                if (user != null) {
                    token = AuthTokenCache.getOrFetch(
                        uid = user.uid,
                        nowMs = System.currentTimeMillis()
                    ) { forceRefresh ->
                        try {
                            com.google.android.gms.tasks.Tasks.await(
                                user.getIdToken(forceRefresh),
                                15,
                                java.util.concurrent.TimeUnit.SECONDS
                            ).token
                        } catch (e: Exception) {
                            if (e is InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                            e.printStackTrace()
                            null
                        }
                    }
                } else {
                    AuthTokenCache.clear()
                }

                val requestBuilder = chain.request().newBuilder()
                if (token != null) {
                    requestBuilder.addHeader("Authorization", "Bearer $token")
                }
                // Phase 0 – P0.6: X-App-Version header for server-side client identification
                requestBuilder.addHeader("X-App-Version", BuildConfig.VERSION_NAME)

                // V3-6: Generate or propagate X-Request-Id for end-to-end tracing and user support
                val existingReqId = chain.request().header("X-Request-Id")
                val requestId = if (!existingReqId.isNullOrBlank()) existingReqId else java.util.UUID.randomUUID().toString()
                requestBuilder.header("X-Request-Id", requestId)

                // Part I3: X-Country header from EmergencyNumbers using injected singleton SecurePreferences
                val country = com.ridervoice.utils.EmergencyNumbers.resolve(
                    context = context,
                    overrideIso = securePreferences.getEmergencyCountry()
                ).countryIso ?: "IN"
                requestBuilder.addHeader("X-Country", country)

                val response = chain.proceed(requestBuilder.build())
                if (response.code == 401 && user != null && token != null) {
                    AuthTokenCache.markUnauthorized(token)
                }
                if (response.code == 426) {
                    appEvents.emitUpdateRequired()
                }
                response
            }
            .build()
    }

    @Provides
    @Singleton
    fun provideRetrofit(client: OkHttpClient): Retrofit {
        return Retrofit.Builder()
            .baseUrl(Constants.BASE_URL)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    @Provides
    @Singleton
    fun provideApiService(retrofit: Retrofit): ApiService {
        return retrofit.create(ApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideRideDatabase(@dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context): com.ridervoice.data.local.RideDatabase {
        return androidx.room.Room.databaseBuilder(
            context,
            com.ridervoice.data.local.RideDatabase::class.java,
            "ridervoice_flight_recorder.db"
        ).addMigrations(
            com.ridervoice.data.local.RideDatabase.MIGRATION_1_2,
            com.ridervoice.data.local.RideDatabase.MIGRATION_2_3,
            com.ridervoice.data.local.RideDatabase.MIGRATION_3_4
        )
            .build()
    }

    @Provides
    @Singleton
    fun provideRideDao(database: com.ridervoice.data.local.RideDatabase): com.ridervoice.data.local.RideDao {
        return database.rideDao()
    }

    @Provides
    @Singleton
    fun provideSecurePreferences(@dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context): com.ridervoice.security.SecurePreferences {
        return com.ridervoice.security.SecurePreferences(context)
    }

    @Provides
    @Singleton
    fun provideAudioManagerGateway(@dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context): com.ridervoice.audio.AudioManagerGateway {
        val audioManager = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        return com.ridervoice.audio.AndroidAudioManagerGateway(audioManager)
    }
}
