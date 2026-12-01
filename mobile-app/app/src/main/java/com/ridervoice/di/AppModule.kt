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
        private val refreshLock = Any()
        @Volatile private var entry: Entry? = null
        @Volatile private var forceRefreshNext: Boolean = false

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
            synchronized(refreshLock) {
                val current = entry
                if (!forceRefreshNext && current != null && current.uid == uid && current.expiryTime > nowMs) {
                    return current.token
                }
                val force = forceRefreshNext
                val fetched = fetcher(force)
                if (fetched != null) {
                    val uidAfter = runCatching {
                        com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
                    }.getOrNull()
                    if (uidAfter == null || uidAfter == uid) {
                        entry = Entry(uid = uid, token = fetched, expiryTime = nowMs + 45 * 60 * 1000)
                        forceRefreshNext = false
                    }
                }
                return fetched
            }
        }

        fun markUnauthorized(failedToken: String? = null) {
            synchronized(refreshLock) {
                val current = entry
                if (failedToken != null && current != null && current.token != failedToken) {
                    // A newer token has already replaced the failed one; do not wipe it
                    return
                }
                entry = null
                forceRefreshNext = true
            }
        }

        fun clear() {
            synchronized(refreshLock) {
                entry = null
                forceRefreshNext = false
            }
        }
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
        appEvents: com.ridervoice.state.AppEvents
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)

        if (com.ridervoice.BuildConfig.DEBUG) {
            builder.addInterceptor(HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BODY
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
                            com.google.android.gms.tasks.Tasks.await(user.getIdToken(forceRefresh)).token
                        } catch (e: Exception) {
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

                // Part I3: X-Country header from EmergencyNumbers
                val country = com.ridervoice.utils.EmergencyNumbers.resolve(context).countryIso ?: "IN"
                requestBuilder.addHeader("X-Country", country)

                val response = chain.proceed(requestBuilder.build())
                if (response.code == 401 && user != null) {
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
        ).addMigrations(com.ridervoice.data.local.RideDatabase.MIGRATION_1_2)
            .fallbackToDestructiveMigration()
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
