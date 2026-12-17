package com.ridervoice.navigation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class GoogleMapsRequestsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val requests = mutableListOf<Request>()

    private fun service(reply: (Request) -> Pair<Int, String>): GooglePlacesRouteService {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val (status, body) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("test").body(body.toResponseBody()).build()
        }.build()
        return GooglePlacesRouteService(context, client, "test-key", allowDeviceGeocoder = false)
    }

    private fun payload(request: Request): JSONObject {
        val buffer = Buffer()
        requireNotNull(request.body).writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    @Test
    fun routeIncludesMeetupAndReadsBothLegs() = runBlocking {
        val svc = service { 200 to """
            {"routes":[{"distanceMeters":700,"duration":"60.1s","polyline":{"encodedPolyline":"abc"},
            "legs":[{"steps":[{"navigationInstruction":{"instructions":"Meet here"},"distanceMeters":200,
            "endLocation":{"latLng":{"latitude":18.5,"longitude":73.5}}}]},
            {"steps":[{"navigationInstruction":{"instructions":"Arrive"},"distanceMeters":500,
            "endLocation":{"latLng":{"latitude":19,"longitude":74}}}]}]}]}
        """ }
        val route = requireNotNull(svc.fetchRoute(18.0, 73.0, 19.0, 74.0, 18.5, 73.5))
        val req = requests.single()
        assertEquals("https://routes.googleapis.com/directions/v2:computeRoutes", req.url.toString())
        assertEquals("POST", req.method)
        assertEquals("test-key", req.header("X-Goog-Api-Key"))
        assertEquals(context.packageName, req.header("X-Android-Package"))
        assertTrue(req.header("X-Goog-FieldMask")!!.contains("navigationInstruction.instructions"))
        val stop = payload(req).getJSONArray("intermediates").getJSONObject(0)
        assertEquals(18.5, stop.getJSONObject("location").getJSONObject("latLng").getDouble("latitude"), 0.0)
        assertEquals("abc", route.encodedPolyline)
        assertEquals(700, route.distanceMeters)
        assertEquals(2, route.durationMinutes)
        assertEquals("Meet here", route.nextInstruction)
        assertEquals(listOf("Meet here", "Arrive"), route.steps.map { it.instruction })
    }

    @Test
    fun deniedRouteUsesExistingFallbackWithoutForwardingKeyOrDuplicatingStops() = runBlocking {
        val svc = service { req ->
            if (req.url.host == "routes.googleapis.com") 403 to "{}"
            else 200 to """{"code":"Ok","routes":[{"geometry":"fallback","distance":1500,"duration":180}]}"""
        }
        val route = svc.fetchRoute(18.0, 73.0, 19.0, 74.0, 18.0, 73.0)
        assertEquals("fallback", route?.encodedPolyline)
        assertEquals(2, requests.size)
        assertFalse(payload(requests.first()).has("intermediates"))
        val fallback = requests.last()
        assertEquals("router.project-osrm.org", fallback.url.host)
        assertNull(fallback.header("X-Goog-Api-Key"))
        assertFalse(fallback.url.toString().contains("test-key"))
    }

    @Test
    fun placeSearchUsesBiasAndResolvesTheSelectedId() = runBlocking {
        val svc = service { req ->
            if (req.method == "POST") 200 to """
                {"suggestions":[{"placePrediction":{"placeId":"station","text":{"text":"Station, Pune"},
                "structuredFormat":{"mainText":{"text":"Station"},"secondaryText":{"text":"Pune"}}}}]}
            """ else 200 to """{"location":{"latitude":18.5,"longitude":73.8}}"""
        }
        val suggestion = svc.autocompletePlaces("Sta", 18.5, 73.8).single()
        assertEquals("Station", suggestion.primaryText)
        assertEquals("Pune", suggestion.secondaryText)
        assertEquals("places.googleapis.com", requests.single().url.host)
        assertTrue(payload(requests.single()).has("locationBias"))
        val place = svc.resolveSuggestion(suggestion)
        assertEquals(ResolvedPlace("Station, Pune", 18.5, 73.8), place)
        assertEquals("/v1/places/station", requests.last().url.encodedPath)
        assertTrue(requests.all { it.header("X-Goog-Api-Key") == "test-key" && it.url.query == null })
    }

    @Test
    fun deniedAutocompleteDoesNotSendKeystrokesToPublicSearch() = runBlocking {
        val svc = service { 403 to "{}" }
        assertTrue(svc.autocompletePlaces("Pun").isEmpty())
        assertEquals("places.googleapis.com", requests.single().url.host)
    }
}
