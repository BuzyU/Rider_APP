package com.ridervoice.navigation

import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.android.gms.maps.model.LatLng
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class PlaceSuggestion(
    val placeId: String,
    val primaryText: String,
    val secondaryText: String,
    val fullText: String,
    val lat: Double? = null,
    val lng: Double? = null
)

data class ResolvedPlace(
    val name: String,
    val lat: Double,
    val lng: Double
)

data class ComputedDirections(
    val encodedPolyline: String,
    val distanceMeters: Int,
    val durationMinutes: Int,
    val nextInstruction: String? = null,
    val steps: List<RouteStep> = emptyList()
)

@Singleton
class GooglePlacesRouteService internal constructor(
    private val context: Context,
    private val injectedHttpClient: OkHttpClient? = null,
    private val injectedApiKey: String? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val allowDeviceGeocoder: Boolean = true
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        context = context,
        injectedHttpClient = null,
        injectedApiKey = null,
        nowMs = { System.currentTimeMillis() },
        allowDeviceGeocoder = true
    )

    private val httpClient: OkHttpClient by lazy {
        injectedHttpClient ?: OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val apiKey: String? by lazy { injectedApiKey ?: readManifestMapsApiKey(context) }
    // Custom credential headers must never follow a redirect to another host.
    private val googleClient by lazy { httpClient.newBuilder().followRedirects(false).followSslRedirects(false).build() }
    private val androidCertSha1: String? by lazy { readAppSigningSha1Hex(context) }
    private val nominatimLock = Any()
    private var lastNominatimCallMs: Long = Long.MIN_VALUE / 2

    private fun googleRestRequest(url: String, key: String? = null, fields: String? = null, payload: JSONObject? = null): Request {
        val builder = Request.Builder()
            .url(url)
            .header("X-Android-Package", context.packageName)
            .get()
        androidCertSha1?.let { sha1 ->
            builder.header("X-Android-Cert", sha1)
        }
        if (key != null) builder.header("X-Goog-Api-Key", key)
        if (fields != null) builder.header("X-Goog-FieldMask", fields)
        if (payload != null) builder.post(payload.toString().toRequestBody("application/json".toMediaType()))
        return builder.build()
    }

    private fun latLng(lat: Double, lng: Double) = JSONObject().put("latitude", lat).put("longitude", lng)

    private fun nominatimRequest(url: String): Request {
        return Request.Builder()
            .url(url)
            .header("User-Agent", "RiderVoice-Android/1.0 (${context.packageName})")
            .header("Accept", "application/json")
            .get()
            .build()
    }

    suspend fun autocompletePlaces(
        query: String,
        biasLat: Double? = null,
        biasLng: Double? = null,
        allowNominatimFallback: Boolean = false
    ): List<PlaceSuggestion> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()

        val key = apiKey
        if (!key.isNullOrBlank()) {
            try {
                val payload = JSONObject().put("input", trimmed)
                if (biasLat != null && biasLng != null) {
                    val circle = JSONObject().put("center", latLng(biasLat, biasLng)).put("radius", 50000.0)
                    payload.put("locationBias", JSONObject().put("circle", circle))
                }
                val request = googleRestRequest(
                    "https://places.googleapis.com/v1/places:autocomplete", key,
                    "suggestions.placePrediction.placeId,suggestions.placePrediction.text,suggestions.placePrediction.structuredFormat",
                    payload
                )
                googleClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrBlank()) {
                        val parsed = parseAutocompleteResponse(body)
                        if (parsed.isNotEmpty()) return@withContext parsed
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Places autocomplete failed, falling back: ${e.javaClass.simpleName}")
            }
        }

        // Fallback 1: device Android Geocoder (local / platform geocoder)
        val geocoderResults = geocodeSuggestionsFallback(trimmed)
        if (geocoderResults.isNotEmpty()) return@withContext geocoderResults

        // Fallback 2: Public OSM Nominatim strictly forbids live keystroke autocomplete.
        // Only query Nominatim on explicit submit (allowNominatimFallback = true) with >= 1.1s debounce.
        if (!allowNominatimFallback) return@withContext emptyList()
        return@withContext fetchNominatimSuggestions(trimmed, limit = 5, biasLat = biasLat, biasLng = biasLng)
    }

    suspend fun searchPlacesOnSubmit(
        query: String,
        biasLat: Double? = null,
        biasLng: Double? = null
    ): List<PlaceSuggestion> = autocompletePlaces(
        query = query,
        biasLat = biasLat,
        biasLng = biasLng,
        allowNominatimFallback = true
    )

    suspend fun resolveSuggestion(suggestion: PlaceSuggestion): ResolvedPlace? = withContext(Dispatchers.IO) {
        if (suggestion.lat != null && suggestion.lng != null) {
            return@withContext ResolvedPlace(
                name = suggestion.fullText.ifBlank { suggestion.primaryText },
                lat = suggestion.lat,
                lng = suggestion.lng
            )
        }

        val key = apiKey
        if (!key.isNullOrBlank() &&
            suggestion.placeId.isNotBlank() &&
            !suggestion.placeId.startsWith("geocoder:") &&
            !suggestion.placeId.startsWith("nominatim:")
        ) {
            try {
                val encodedPlaceId = URLEncoder.encode(suggestion.placeId, "UTF-8")
                val request = googleRestRequest(
                    "https://places.googleapis.com/v1/places/$encodedPlaceId", key, "location,formattedAddress"
                )
                googleClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrBlank()) {
                        val parsed = parsePlaceDetailsResponse(body, fallbackName = suggestion.fullText)
                        if (parsed != null) return@withContext parsed
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Place details failed, falling back to geocodeName: ${e.javaClass.simpleName}")
            }
        }

        return@withContext geocodeName(suggestion.fullText.ifBlank { suggestion.primaryText })
    }

    suspend fun geocodeName(placeName: String): ResolvedPlace? = withContext(Dispatchers.IO) {
        val trimmed = placeName.trim()
        if (trimmed.isBlank()) return@withContext null

        val key = apiKey
        if (!key.isNullOrBlank()) {
            try {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "https://maps.googleapis.com/maps/api/geocode/json?address=$encoded&key=$key"
                googleClient.newCall(googleRestRequest(url)).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrBlank()) {
                        val parsed = parseGeocodeResponse(body, fallbackName = trimmed)
                        if (parsed != null) return@withContext parsed
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Geocoding REST failed, trying Android Geocoder: ${e.javaClass.simpleName}")
            }
        }

        val fallbackList = geocodeSuggestionsFallback(trimmed, maxResults = 1)
            .ifEmpty { fetchNominatimSuggestions(trimmed, limit = 1) }
        val first = fallbackList.firstOrNull() ?: return@withContext null
        val lat = first.lat ?: return@withContext null
        val lng = first.lng ?: return@withContext null
        return@withContext ResolvedPlace(name = trimmed, lat = lat, lng = lng)
    }

    suspend fun reverseGeocode(lat: Double, lng: Double): String? = withContext(Dispatchers.IO) {
        try {
            if (Geocoder.isPresent()) {
                val addr = getFromLocationCompat(lat, lng)
                if (addr != null) return@withContext addr
            }
        } catch (e: Exception) {
            Log.w(TAG, "Android reverse geocoder failed: ${e.message}")
        }

        val key = apiKey
        if (!key.isNullOrBlank()) {
            try {
                val url = "https://maps.googleapis.com/maps/api/geocode/json?latlng=$lat,$lng&key=$key"
                googleClient.newCall(googleRestRequest(url)).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrBlank()) {
                        val parsed = parseReverseGeocodeResponse(body)
                        if (!parsed.isNullOrBlank()) return@withContext parsed
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "REST reverse geocode failed: ${e.javaClass.simpleName}")
            }
        }
        return@withContext String.format(Locale.US, "%.4f, %.4f", lat, lng)
    }

    suspend fun fetchRoute(
        originLat: Double,
        originLng: Double,
        destLat: Double,
        destLng: Double,
        waypointLat: Double? = null,
        waypointLng: Double? = null
    ): ComputedDirections? = withContext(Dispatchers.IO) {
        val useWaypoint = waypointLat != null && waypointLng != null &&
            !isNearlySamePoint(originLat, originLng, waypointLat, waypointLng) &&
            !isNearlySamePoint(destLat, destLng, waypointLat, waypointLng)
        val key = apiKey
        if (!key.isNullOrBlank()) {
            try {
                fun waypoint(lat: Double, lng: Double) =
                    JSONObject().put("location", JSONObject().put("latLng", latLng(lat, lng)))
                val payload = JSONObject()
                    .put("origin", waypoint(originLat, originLng))
                    .put("destination", waypoint(destLat, destLng))
                    .put("travelMode", "DRIVE")
                if (useWaypoint && waypointLat != null && waypointLng != null) {
                    payload.put("intermediates", JSONArray().put(waypoint(waypointLat, waypointLng)))
                }
                val request = googleRestRequest(
                    "https://routes.googleapis.com/directions/v2:computeRoutes", key,
                    "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline," +
                        "routes.legs.steps.distanceMeters,routes.legs.steps.endLocation.latLng," +
                        "routes.legs.steps.navigationInstruction.instructions",
                    payload
                )
                googleClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrBlank()) {
                        val parsed = parseDirectionsResponse(body)
                        if (parsed != null) return@withContext parsed
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Google Routes failed, falling back to OSRM: ${e.javaClass.simpleName}")
            }
        }
        // Keep the road route available when Google Routes is unavailable.
        return@withContext fetchOsrmDirections(
            originLat = originLat,
            originLng = originLng,
            destLat = destLat,
            destLng = destLng,
            waypointLat = if (useWaypoint) waypointLat else null,
            waypointLng = if (useWaypoint) waypointLng else null
        )
    }

    private fun isNearlySamePoint(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Boolean {
        return kotlin.math.abs(lat1 - lat2) < 0.0005 && kotlin.math.abs(lng1 - lng2) < 0.0005
    }

    private fun fetchNominatimSuggestions(
        query: String,
        limit: Int = 5,
        biasLat: Double? = null,
        biasLng: Double? = null
    ): List<PlaceSuggestion> {
        synchronized(nominatimLock) {
            val now = nowMs()
            if (now - lastNominatimCallMs < MIN_NOMINATIM_INTERVAL_MS) {
                return emptyList()
            }
            lastNominatimCallMs = now
        }
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val viewbox = if (biasLat != null && biasLng != null) {
                "&viewbox=${biasLng - 0.5},${biasLat + 0.5},${biasLng + 0.5},${biasLat - 0.5}"
            } else {
                ""
            }
            val url =
                "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=$limit&q=$encoded$viewbox"
            httpClient.newCall(nominatimRequest(url)).execute().use { resp ->
                val body = resp.body?.string()
                if (resp.isSuccessful && !body.isNullOrBlank()) {
                    parseNominatimResponse(body)
                } else {
                    emptyList()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Nominatim search failed: ${e.message}")
            emptyList()
        }
    }

    private fun fetchOsrmDirections(
        originLat: Double,
        originLng: Double,
        destLat: Double,
        destLng: Double,
        waypointLat: Double? = null,
        waypointLng: Double? = null
    ): ComputedDirections? {
        return try {
            val coords = if (waypointLat != null && waypointLng != null) {
                "$originLng,$originLat;$waypointLng,$waypointLat;$destLng,$destLat"
            } else {
                "$originLng,$originLat;$destLng,$destLat"
            }
            val url =
                "https://router.project-osrm.org/route/v1/driving/$coords?overview=full&geometries=polyline&steps=true"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "RiderVoice-Android/1.0 (${context.packageName})")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string()
                if (resp.isSuccessful && !body.isNullOrBlank()) {
                    parseOsrmDirectionsResponse(body)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OSRM directions fallback failed: ${e.message}")
            null
        }
    }

    private suspend fun geocodeSuggestionsFallback(
        query: String,
        maxResults: Int = 5
    ): List<PlaceSuggestion> {
        if (!allowDeviceGeocoder || !Geocoder.isPresent()) return emptyList()
        return try {
            val geocoder = Geocoder(context, Locale.getDefault())
            val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                withTimeoutOrNull(3_000L) {
                    suspendCancellableCoroutine<List<android.location.Address>> { cont ->
                        geocoder.getFromLocationName(query, maxResults) { list ->
                            if (cont.isActive) cont.resume(list)
                        }
                    }
                } ?: emptyList()
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocationName(query, maxResults) ?: emptyList()
            }
            addresses.mapIndexedNotNull { index, address ->
                if (!address.hasLatitude() || !address.hasLongitude()) return@mapIndexedNotNull null
                val full = (0..address.maxAddressLineIndex)
                    .mapNotNull { address.getAddressLine(it)?.takeIf { s -> s.isNotBlank() } }
                    .joinToString(", ")
                    .ifBlank { listOfNotNull(address.featureName, address.locality, address.adminArea).joinToString(", ") }
                    .ifBlank { query }
                val primary = address.featureName?.takeIf { it.isNotBlank() }
                    ?: address.locality?.takeIf { it.isNotBlank() }
                    ?: full.substringBefore(',')
                val secondary = full.removePrefix(primary).trimStart(',', ' ')
                PlaceSuggestion(
                    placeId = "geocoder:$index:${address.latitude},${address.longitude}",
                    primaryText = primary,
                    secondaryText = secondary,
                    fullText = full,
                    lat = address.latitude,
                    lng = address.longitude
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Geocoder fallback failed: ${e.message}")
            emptyList()
        }
    }

    private suspend fun getFromLocationCompat(lat: Double, lng: Double): String? {
        val geocoder = Geocoder(context, Locale.getDefault())
        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine<List<android.location.Address>> { cont ->
                geocoder.getFromLocation(lat, lng, 1) { list ->
                    if (cont.isActive) cont.resume(list)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            geocoder.getFromLocation(lat, lng, 1) ?: emptyList()
        }
        val first = addresses.firstOrNull() ?: return null
        val compact = listOfNotNull(
            first.subLocality?.takeIf { it.isNotBlank() } ?: first.featureName?.takeIf { it.isNotBlank() },
            first.locality?.takeIf { it.isNotBlank() },
            first.adminArea?.takeIf { it.isNotBlank() }
        ).distinct().joinToString(", ")
        return compact.ifBlank { first.getAddressLine(0) }
    }

    companion object {
        private const val TAG = "GooglePlacesRoute"
        private const val MIN_NOMINATIM_INTERVAL_MS = 1_100L

        private fun readManifestMapsApiKey(context: Context): String? {
            return try {
                val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getApplicationInfo(
                        context.packageName,
                        PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                }
                appInfo.metaData?.getString("com.google.android.geo.API_KEY")?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        private fun readAppSigningSha1Hex(context: Context): String? {
            return try {
                val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val pkgInfo = context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    )
                    pkgInfo.signingInfo?.apkContentsSigners
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNATURES
                    ).signatures
                }
                val certBytes = signatures?.firstOrNull()?.toByteArray() ?: return null
                val digest = MessageDigest.getInstance("SHA-1").digest(certBytes)
                digest.joinToString("") { byte -> "%02X".format(byte) }
            } catch (_: Exception) {
                null
            }
        }

        @VisibleForTesting
        fun parseNominatimResponse(json: String): List<PlaceSuggestion> {
            return try {
                val array = JSONArray(json)
                buildList {
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        val lat = item.optString("lat").toDoubleOrNull() ?: continue
                        val lng = item.optString("lon").toDoubleOrNull() ?: continue
                        val displayName = item.optString("display_name").trim()
                        if (displayName.isBlank()) continue
                        val shortName = item.optString("name").trim()
                        val primary = shortName.ifBlank { displayName.substringBefore(',').trim() }
                        val secondary = displayName.removePrefix(primary).trimStart(',', ' ')
                        val osmId = item.optLong("place_id", i.toLong())
                        add(
                            PlaceSuggestion(
                                placeId = "nominatim:$osmId:$lat,$lng",
                                primaryText = primary,
                                secondaryText = secondary,
                                fullText = displayName,
                                lat = lat,
                                lng = lng
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        @VisibleForTesting
        fun parseOsrmDirectionsResponse(json: String): ComputedDirections? {
            return try {
                val root = JSONObject(json)
                if (!root.optString("code").equals("Ok", ignoreCase = true)) return null
                val route = root.optJSONArray("routes")?.optJSONObject(0) ?: return null
                val poly = route.optString("geometry").trim()
                if (poly.isBlank()) return null
                val distanceMeters = route.optDouble("distance", 0.0).toInt().coerceAtLeast(1)
                val durationSec = route.optDouble("duration", 0.0)
                val durationMinutes = ((durationSec + 59.0) / 60.0).toInt().coerceAtLeast(1)
                val steps = extractOsrmSteps(route.optJSONArray("legs"))
                val nextStep = steps.firstOrNull()?.instruction
                ComputedDirections(
                    encodedPolyline = poly,
                    distanceMeters = distanceMeters,
                    durationMinutes = durationMinutes,
                    nextInstruction = nextStep,
                    steps = steps
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun extractOsrmSteps(legs: JSONArray?): List<RouteStep> {
            if (legs == null) return emptyList()
            val out = mutableListOf<RouteStep>()
            for (legIdx in 0 until legs.length()) {
                val leg = legs.optJSONObject(legIdx) ?: continue
                val steps = leg.optJSONArray("steps") ?: continue
                for (i in 0 until steps.length()) {
                    val step = steps.optJSONObject(i) ?: continue
                    val maneuver = step.optJSONObject("maneuver") ?: continue
                    val type = maneuver.optString("type").trim()
                    if (type.equals("arrive", ignoreCase = true)) continue
                    val modifier = maneuver.optString("modifier").trim()
                    val roadName = step.optString("name").trim()
                    val action = when (type) {
                        "depart" -> "Head"
                        "turn" -> if (modifier.isNotBlank()) "Turn $modifier" else "Turn"
                        "new name" -> "Continue"
                        "roundabout", "rotary" -> "Take roundabout"
                        "fork", "off ramp", "on ramp" -> if (modifier.isNotBlank()) "Keep $modifier" else "Take ramp"
                        else -> type.replace('_', ' ').replaceFirstChar { it.uppercase() }
                    }
                    val formatted = buildString {
                        append(action)
                        if (type == "depart" && modifier.isNotBlank()) {
                            append(' ')
                            append(modifier)
                        }
                        if (roadName.isNotBlank()) {
                            append(" on ")
                            append(roadName)
                        }
                    }.trim()
                    // OSRM maneuver.location is the start of step i; the end of step i is step i+1's maneuver.location
                    val nextStepLoc = if (i + 1 < steps.length()) {
                        steps.optJSONObject(i + 1)?.optJSONObject("maneuver")?.optJSONArray("location")
                    } else null
                    val loc = nextStepLoc ?: maneuver.optJSONArray("location")
                    val endLng = loc?.optDouble(0, Double.NaN) ?: Double.NaN
                    val endLat = loc?.optDouble(1, Double.NaN) ?: Double.NaN
                    if (formatted.isNotBlank()) {
                        out.add(
                            RouteStep(
                                instruction = formatted,
                                distanceMeters = step.optDouble("distance", 0.0).toInt().coerceAtLeast(0),
                                endLat = if (endLat.isNaN()) 0.0 else endLat,
                                endLng = if (endLng.isNaN()) 0.0 else endLng
                            )
                        )
                    }
                }
            }
            return out
        }

        @VisibleForTesting
        fun parseAutocompleteResponse(json: String): List<PlaceSuggestion> {
            return try {
                val root = JSONObject(json)
                if (root.optString("status", "OK") != "OK") return emptyList()
                val predictions = root.optJSONArray("suggestions") ?: root.optJSONArray("predictions") ?: return emptyList()
                buildList {
                    for (i in 0 until predictions.length()) {
                        val suggestion = predictions.optJSONObject(i) ?: continue
                        val item = suggestion.optJSONObject("placePrediction") ?: suggestion
                        val placeId = item.optString("placeId", item.optString("place_id"))
                        val description = item.optJSONObject("text")?.optString("text") ?: item.optString("description")
                        if (placeId.isBlank() || description.isBlank()) continue
                        val structured = item.optJSONObject("structuredFormat")
                        val formatting = item.optJSONObject("structured_formatting")
                        val mainText = structured?.optJSONObject("mainText")?.optString("text")?.takeIf { it.isNotBlank() }
                            ?: formatting?.optString("main_text")?.takeIf { it.isNotBlank() }
                            ?: description.substringBefore(',').trim()
                        val secondaryText = structured?.optJSONObject("secondaryText")?.optString("text")?.takeIf { it.isNotBlank() }
                            ?: formatting?.optString("secondary_text")?.takeIf { it.isNotBlank() }
                            ?: description.substringAfter(',', "").trim()
                        add(
                            PlaceSuggestion(
                                placeId = placeId,
                                primaryText = mainText,
                                secondaryText = secondaryText,
                                fullText = description
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        @VisibleForTesting
        fun parsePlaceDetailsResponse(json: String, fallbackName: String): ResolvedPlace? {
            return try {
                val root = JSONObject(json)
                root.optJSONObject("location")?.let { location ->
                    val lat = location.optDouble("latitude", Double.NaN)
                    val lng = location.optDouble("longitude", Double.NaN)
                    if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
                    return ResolvedPlace(fallbackName.ifBlank { root.optString("formattedAddress") }, lat, lng)
                }
                if (root.optString("status") != "OK") return null
                val result = root.optJSONObject("result") ?: return null
                val loc = result.optJSONObject("geometry")?.optJSONObject("location") ?: return null
                val lat = loc.optDouble("lat", Double.NaN)
                val lng = loc.optDouble("lng", Double.NaN)
                if (lat.isNaN() || lng.isNaN()) return null
                val name = result.optString("name").takeIf { it.isNotBlank() }
                    ?: result.optString("formatted_address").takeIf { it.isNotBlank() }
                    ?: fallbackName
                ResolvedPlace(name = fallbackName.ifBlank { name }, lat = lat, lng = lng)
            } catch (_: Exception) {
                null
            }
        }

        @VisibleForTesting
        fun parseGeocodeResponse(json: String, fallbackName: String): ResolvedPlace? {
            return try {
                val root = JSONObject(json)
                if (root.optString("status") != "OK") return null
                val first = root.optJSONArray("results")?.optJSONObject(0) ?: return null
                val loc = first.optJSONObject("geometry")?.optJSONObject("location") ?: return null
                val lat = loc.optDouble("lat", Double.NaN)
                val lng = loc.optDouble("lng", Double.NaN)
                if (lat.isNaN() || lng.isNaN()) return null
                val formatted = first.optString("formatted_address").takeIf { it.isNotBlank() } ?: fallbackName
                ResolvedPlace(name = fallbackName.ifBlank { formatted }, lat = lat, lng = lng)
            } catch (_: Exception) {
                null
            }
        }

        @VisibleForTesting
        fun parseReverseGeocodeResponse(json: String): String? {
            return try {
                val root = JSONObject(json)
                if (root.optString("status") != "OK") return null
                val first = root.optJSONArray("results")?.optJSONObject(0) ?: return null
                first.optString("formatted_address").takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        @VisibleForTesting
        fun parseDirectionsResponse(json: String): ComputedDirections? {
            return try {
                val root = JSONObject(json)
                if (root.optString("status", "OK") != "OK") return null
                val route = root.optJSONArray("routes")?.optJSONObject(0) ?: return null
                if (route.has("polyline")) return parseComputedRoute(route)
                val poly = route.optJSONObject("overview_polyline")?.optString("points").orEmpty()
                if (poly.isBlank()) return null
                val legs = route.optJSONArray("legs")
                var totalDist = 0
                var totalSec = 0
                val parsedSteps = mutableListOf<RouteStep>()
                if (legs != null) {
                    for (i in 0 until legs.length()) {
                        val leg = legs.optJSONObject(i) ?: continue
                        totalDist += leg.optJSONObject("distance")?.optInt("value", 0) ?: 0
                        totalSec += leg.optJSONObject("duration")?.optInt("value", 0) ?: 0
                        val stepsArr = leg.optJSONArray("steps") ?: continue
                        for (sIdx in 0 until stepsArr.length()) {
                            val sObj = stepsArr.optJSONObject(sIdx) ?: continue
                            val rawHtml = sObj.optString("html_instructions").orEmpty()
                            val cleanText = rawHtml.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()
                            if (cleanText.isBlank()) continue
                            val endLoc = sObj.optJSONObject("end_location")
                            val endLat = endLoc?.optDouble("lat", 0.0) ?: 0.0
                            val endLng = endLoc?.optDouble("lng", 0.0) ?: 0.0
                            val stepDist = sObj.optJSONObject("distance")?.optInt("value", 0) ?: 0
                            parsedSteps.add(
                                RouteStep(
                                    instruction = cleanText,
                                    distanceMeters = stepDist,
                                    endLat = endLat,
                                    endLng = endLng
                                )
                            )
                        }
                    }
                }
                ComputedDirections(
                    encodedPolyline = poly,
                    distanceMeters = totalDist,
                    durationMinutes = ((totalSec + 59) / 60).coerceAtLeast(1),
                    nextInstruction = parsedSteps.firstOrNull()?.instruction,
                    steps = parsedSteps
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun parseComputedRoute(route: JSONObject): ComputedDirections? {
            val polyline = route.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty()
            val seconds = route.optString("duration").removeSuffix("s").toDoubleOrNull() ?: return null
            val meters = route.optInt("distanceMeters", -1)
            if (polyline.isBlank() || !seconds.isFinite() || seconds < 0 || meters < 0) return null
            val steps = mutableListOf<RouteStep>()
            val legs = route.optJSONArray("legs")
            for (i in 0 until (legs?.length() ?: 0)) {
                val items = legs?.optJSONObject(i)?.optJSONArray("steps") ?: continue
                for (j in 0 until items.length()) {
                    val item = items.optJSONObject(j) ?: continue
                    val instruction = item.optJSONObject("navigationInstruction")?.optString("instructions").orEmpty()
                    val end = item.optJSONObject("endLocation")?.optJSONObject("latLng") ?: continue
                    val lat = end.optDouble("latitude", Double.NaN)
                    val lng = end.optDouble("longitude", Double.NaN)
                    if (instruction.isBlank() || lat !in -90.0..90.0 || lng !in -180.0..180.0) continue
                    steps.add(RouteStep(instruction, item.optInt("distanceMeters", 0), lat, lng))
                }
            }
            return ComputedDirections(
                polyline, meters, kotlin.math.ceil(seconds / 60).toInt().coerceAtLeast(1),
                steps.firstOrNull()?.instruction, steps
            )
        }

        /** Decodes a Google Maps encoded polyline string into LatLng points. */
        fun decodePolyline(encoded: String): List<LatLng> {
            if (encoded.isBlank()) return emptyList()
            val poly = ArrayList<LatLng>()
            var index = 0
            val len = encoded.length
            var lat = 0
            var lng = 0

            while (index < len) {
                var b: Int
                var shift = 0
                var result = 0
                do {
                    if (index >= len) return poly
                    b = encoded[index++].code - 63
                    result = result or ((b and 0x1f) shl shift)
                    shift += 5
                } while (b >= 0x20)
                val dLat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
                lat += dLat

                shift = 0
                result = 0
                do {
                    if (index >= len) return poly
                    b = encoded[index++].code - 63
                    result = result or ((b and 0x1f) shl shift)
                    shift += 5
                } while (b >= 0x20)
                val dLng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
                lng += dLng

                poly.add(LatLng(lat / 1E5, lng / 1E5))
            }
            return poly
        }
    }
}
