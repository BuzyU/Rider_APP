package com.ridervoice.expenses

import com.google.gson.JsonParser
import com.ridervoice.network.privateRecords
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class PrivateRecordsTest {
    @Test fun usesAuthenticatedClientWithoutBodyLoggingAndRoundTripsExactPaise() = runBlocking {
        val logged = mutableListOf<String>()
        val trip = Trip("Ride", listOf("Ana", "Sam"), listOf(
            Expense("Lunch", 0, 12345, mapOf(0 to 5000L, 1 to 7345L), SplitMode.EXACT)
        ))
        val ledger = Ledger().edit(listOf(trip))
        val client = OkHttpClient.Builder()
            .addInterceptor(HttpLoggingInterceptor { logged.add(it) }.apply { level = HttpLoggingInterceptor.Level.BODY })
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("Authorization", "test").build())
            }
            .addInterceptor { chain ->
                val request = chain.request()
                assertEquals("test", request.header("Authorization"))
                assertEquals("owner", request.header("X-Rider-Id"))
                assertEquals("/api/expenses/sync", request.url.encodedPath)
                val output = Buffer()
                requireNotNull(request.body).writeTo(output)
                val changes = JSONObject(output.readUtf8()).getJSONArray("changes")
                val payload = JSONObject().put("versions", JSONObject().put(trip.id, "v1"))
                    .put("incoming", changes)
                okhttp3.Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(payload.toString().toResponseBody()).build()
            }.build()
        val api = Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(GsonConverterFactory.create()).build().privateRecords()
        val response = api.syncExpenses("owner", JsonParser.parseString(ledger.request()).asJsonObject)
        val restored = Ledger().merge(requireNotNull(response.body()).toString(), "Copy")
        assertEquals(listOf(trip), restored.trips)
        assertTrue(logged.isEmpty())
    }
}
