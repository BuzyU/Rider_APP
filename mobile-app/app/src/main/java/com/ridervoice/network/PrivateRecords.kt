package com.ridervoice.network

import com.google.gson.JsonObject
import com.ridervoice.models.RideHistoryResponse
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.*

// Retain the app's authentication and timeouts, but keep group names and tracks out of debug logs.
internal fun Retrofit.privateRecords(): PrivateRecords {
    val client = (callFactory() as OkHttpClient).newBuilder().apply {
        interceptors().removeAll { it is HttpLoggingInterceptor }
    }.build()
    return newBuilder().client(client).build().create(PrivateRecords::class.java)
}

internal interface PrivateRecords {
    @GET("/api/expenses/shared")
    suspend fun sharedExpenses(@Header("X-Rider-Id") uid: String): Response<JsonObject>

    @POST("/api/expenses/sync")
    suspend fun syncExpenses(@Header("X-Rider-Id") uid: String, @Body request: JsonObject): Response<JsonObject>

    @GET("/api/rides/history")
    suspend fun olderRides(@Query("cursor") cursor: String): Response<List<RideHistoryResponse>>

    @PUT("/api/rides/route/{id}")
    suspend fun backUpTrack(@Path("id") rideId: String, @Body body: JsonObject): Response<Unit>

    @GET("/api/rides/route/{id}")
    suspend fun track(@Path("id") rideId: String): Response<JsonObject>
}
