package com.ridervoice.ui.screens.map

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.firebase.auth.FirebaseAuth
import com.google.maps.android.compose.MapType
import com.ridervoice.engine.OfflineRoomEnginePort
import com.ridervoice.models.ConvoyRoute
import com.ridervoice.models.Participant
import com.ridervoice.models.RiderLocation
import com.ridervoice.navigation.GeoPoint
import com.ridervoice.navigation.GooglePlacesRouteService
import com.ridervoice.navigation.RouteLegSnapshot
import com.ridervoice.navigation.RouteLegState
import com.ridervoice.navigation.RouteLegStateMachine
import com.ridervoice.network.ApiService
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.services.LocationService
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.ui.components.ParticipantNameResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class ConvoyMapStyle(val mapType: MapType) {
    STANDARD(MapType.NORMAL),
    TERRAIN(MapType.TERRAIN),
    SATELLITE(MapType.HYBRID);

    fun next(): ConvoyMapStyle = when (this) {
        STANDARD -> TERRAIN
        TERRAIN -> SATELLITE
        SATELLITE -> STANDARD
    }
}

data class RiderMapItem(
    val riderId: String,
    val displayName: String,
    val isSelf: Boolean,
    val isHost: Boolean,
    val isSpeaking: Boolean,
    val isGhost: Boolean,
    val lat: Double?,
    val lng: Double?,
    val speedMps: Float?,
    val headingDeg: Float?,
    val locationTimestampMs: Long?,
    val distanceFromSelfMeters: Double?,
    val isLocationRecent: Boolean
) {
    val hasLocation: Boolean
        get() = lat != null && lng != null && !lat.isNaN() && !lng.isNaN()

    val latLng: LatLng?
        get() = if (hasLocation) LatLng(lat!!, lng!!) else null

    val speedKmh: Int
        get() = ((speedMps ?: 0f).coerceAtLeast(0f) * 3.6f).toInt()
}

data class ConvoyRouteUiState(
    val originName: String? = null,
    val originLatLng: LatLng? = null,
    val destinationName: String? = null,
    val destinationLatLng: LatLng? = null,
    val meetupPoint: String? = null,
    val meetupLatLng: LatLng? = null,
    val polylinePoints: List<LatLng> = emptyList(),
    val leg1PolylinePoints: List<LatLng> = emptyList(),
    val leg1DistanceMeters: Int? = null,
    val leg1EstimatedDurationMin: Int? = null,
    val distanceMeters: Int? = null,
    val distanceToDestinationMeters: Int? = null,
    val distanceToMeetupMeters: Int? = null,
    val estimatedDurationMin: Int? = null,
    val nextInstruction: String? = null,
    val legState: RouteLegState = RouteLegState.NO_ROUTE,
    val preOffRouteState: RouteLegState = RouteLegState.NO_ROUTE,
    val isApproximateLeg1: Boolean = false,
    val isOfflineRoute: Boolean = false,
    val gpsLost: Boolean = false,
    val activeLegTargetMeters: Int? = null,
    val activeLegBearingDeg: Int? = null
) {
    val hasAnyRouteInfo: Boolean
        get() = !originName.isNullOrBlank() ||
            !destinationName.isNullOrBlank() ||
            !meetupPoint.isNullOrBlank() ||
            originLatLng != null ||
            destinationLatLng != null ||
            meetupLatLng != null
}

data class ConvoyMapUiState(
    val rideName: String = "",
    val isOnlineVoiceConnected: Boolean = false,
    val isOfflineMeshActive: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val riders: List<RiderMapItem> = emptyList(),
    val selectedRiderId: String? = null,
    val navigateTargetRiderId: String? = null,
    val mapStyle: ConvoyMapStyle = ConvoyMapStyle.STANDARD,
    val isFollowingSelf: Boolean = false,
    val fitConvoySignal: Int = 0,
    val centerSelfSignal: Int = 0,
    val focusDestinationSignal: Int = 0,
    val focusMeetupSignal: Int = 0,
    val route: ConvoyRouteUiState? = null
) {
    val ridersWithLocation: List<RiderMapItem>
        get() = riders.filter { it.hasLocation }

    val selectedRider: RiderMapItem?
        get() = riders.firstOrNull { it.riderId == selectedRiderId }

    val navigateTargetRider: RiderMapItem?
        get() = riders.firstOrNull { it.riderId == navigateTargetRiderId }

    val selfRider: RiderMapItem?
        get() = riders.firstOrNull { it.isSelf }

    val hasAnyMapCoordinates: Boolean
        get() = ridersWithLocation.isNotEmpty() ||
            route?.originLatLng != null ||
            route?.destinationLatLng != null ||
            route?.meetupLatLng != null
}

private data class MapControlState(
    val selectedRiderId: String? = null,
    val navigateTargetRiderId: String? = null,
    val mapStyle: ConvoyMapStyle = ConvoyMapStyle.STANDARD,
    val isFollowingSelf: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val fitConvoySignal: Int = 0,
    val centerSelfSignal: Int = 0,
    val focusDestinationSignal: Int = 0,
    val focusMeetupSignal: Int = 0
)

private data class LiveFeedSnapshot(
    val participants: List<Participant>,
    val remoteLocations: Map<String, RiderLocation>,
    val selfLocation: Location?,
    val activeSpeaker: String?,
    val connectionState: ConnectionState,
    val ride: ActiveRideRepository.ActiveRide?,
    val liveKitRoute: ConvoyRoute?,
    val resolvedRoute: ConvoyRoute?
)

@HiltViewModel
class ConvoyMapViewModel private constructor(
    @ApplicationContext private val appContext: Context,
    private val liveKitManager: LiveKitManager,
    private val locationService: LocationService,
    private val activeRideRepository: ActiveRideRepository,
    private val apiService: ApiService?,
    private val routePlacesService: GooglePlacesRouteService?,
    private val lazyOfflineEnginePort: dagger.Lazy<OfflineRoomEnginePort>? = null,
    private val voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager? = null,
    private val enableGpsLossTicker: Boolean = false,
    @Suppress("UNUSED_PARAMETER") privateCtorMarker: Boolean
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        liveKitManager: LiveKitManager,
        locationService: LocationService,
        activeRideRepository: ActiveRideRepository,
        apiService: ApiService,
        routePlacesService: GooglePlacesRouteService,
        offlineEnginePort: dagger.Lazy<OfflineRoomEnginePort>,
        voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager
    ) : this(
        appContext = appContext,
        liveKitManager = liveKitManager,
        locationService = locationService,
        activeRideRepository = activeRideRepository,
        apiService = apiService,
        routePlacesService = routePlacesService,
        lazyOfflineEnginePort = offlineEnginePort,
        voiceAnnouncementManager = voiceAnnouncementManager,
        enableGpsLossTicker = true,
        privateCtorMarker = false
    )

    constructor(
        appContext: Context,
        liveKitManager: LiveKitManager,
        locationService: LocationService,
        activeRideRepository: ActiveRideRepository,
        offlineEnginePort: OfflineRoomEnginePort? = null
    ) : this(
        appContext = appContext,
        liveKitManager = liveKitManager,
        locationService = locationService,
        activeRideRepository = activeRideRepository,
        apiService = null,
        routePlacesService = null,
        lazyOfflineEnginePort = offlineEnginePort?.let { p -> dagger.Lazy { p } },
        privateCtorMarker = false
    )

    private val offlinePort: OfflineRoomEnginePort? by lazy { lazyOfflineEnginePort?.get() }
    private val knownDisplayNames = ConcurrentHashMap<String, String>()

    @VisibleForTesting
    internal var currentUserIdProvider: () -> String? = {
        try {
            FirebaseAuth.getInstance().currentUser?.uid
        } catch (_: Exception) {
            null
        }
    }

    @VisibleForTesting
    internal var nowMsProvider: () -> Long = { System.currentTimeMillis() }

    /** Monotonic clock for RouteLegStateMachine dwell/timeout/cooldown math (immune to NTP jumps). */
    @VisibleForTesting
    internal var legClockMsProvider: () -> Long = {
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrNull()?.takeIf { it > 0L }
            ?: nowMsProvider()
    }

    @VisibleForTesting
    internal var locationPermissionChecker: () -> Boolean = {
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private val controls = MutableStateFlow(MapControlState())
    private val resolvedRouteFlow = MutableStateFlow<ConvoyRoute?>(null)
    private val resolvedNextInstructionFlow = MutableStateFlow<String?>(null)
    private val leg1PolylineFlow = MutableStateFlow<List<LatLng>>(emptyList())
    private val leg1MetaFlow = MutableStateFlow<Pair<Int, Int>?>(null)
    private val legStateMachine = RouteLegStateMachine()
    private val legSnapshotFlow = MutableStateFlow(RouteLegSnapshot())
    private val _legTransitionEvents = MutableSharedFlow<RouteLegState>(extraBufferCapacity = 8)
    val legTransitionEvents: SharedFlow<RouteLegState> = _legTransitionEvents.asSharedFlow()
    private var lastRouteRoomRef: String? = null
    private var routeGeneration: Long = 0L
    private var lastRouteEnrichKey: String? = null
    private var leg1AutoFetchKey: String? = null
    private var lastLeg1FetchAttemptMs: Long = -1L
    private var lastStartTargetCoords: Pair<Double, Double>? = null
    private var lastDestTargetCoords: Pair<Double, Double>? = null
    private var refreshRouteJob: kotlinx.coroutines.Job? = null
    private var rerouteJob: kotlinx.coroutines.Job? = null
    @Volatile private var rerouteInFlight = false

    private fun isEffectivelyDeafened(): Boolean {
        val port = offlinePort
        return if (port != null && port.isOfflineEngineActive.value) {
            port.deafened.value
        } else {
            liveKitManager.deafened.value
        }
    }

    private fun buildRouteEnrichKey(roomRef: String, route: ConvoyRoute?): String = listOfNotNull(
        roomRef,
        route?.originName,
        route?.destinationName,
        route?.meetupPoint,
        route?.originLat?.toString(),
        route?.originLng?.toString(),
        route?.meetupLat?.toString(),
        route?.meetupLng?.toString(),
        route?.destinationLat?.toString(),
        route?.destinationLng?.toString(),
        route?.encodedPolyline
    ).joinToString("|")

    @VisibleForTesting
    internal fun mergeRoutesWithLivePrecedence(
        resolved: ConvoyRoute?,
        rideRoute: ConvoyRoute?,
        lkRoute: ConvoyRoute?
    ): ConvoyRoute? = mergeRoutesWithLivePrecedenceInternal(resolved, rideRoute, lkRoute)

    private val routeFeed = combine(
        activeRideRepository.state,
        liveKitManager.convoyRoute,
        resolvedRouteFlow
    ) { ride, lkRoute, enriched ->
        Triple(ride, lkRoute, enriched)
    }

    private val unifiedRemoteLocations: StateFlow<Map<String, RiderLocation>> = run {
        val port = offlinePort
        if (port == null) {
            liveKitManager.remoteLocations
        } else {
            combine(liveKitManager.remoteLocations, port.remoteLocations) { lkLocs, meshLocs ->
                if (meshLocs.isEmpty()) lkLocs
                else if (lkLocs.isEmpty()) meshLocs
                else LinkedHashMap<String, RiderLocation>(lkLocs.size + meshLocs.size).apply {
                    putAll(lkLocs)
                    for ((id, meshLoc) in meshLocs) {
                        val existing = this[id]
                        if (existing == null || meshLoc.timestamp >= existing.timestamp) {
                            this[id] = meshLoc
                        }
                    }
                }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), liveKitManager.remoteLocations.value)
        }
    }

    private val offlineEngineActive: StateFlow<Boolean> =
        offlinePort?.isOfflineEngineActive ?: MutableStateFlow(false)

    private val unifiedParticipants: StateFlow<List<Participant>> = run {
        val port = offlinePort
        if (port == null) {
            liveKitManager.participants
        } else {
            combine(liveKitManager.participants, port.offlinePeers, offlineEngineActive) { lkList, meshPeers, offline ->
                lkList.forEach { p ->
                    val name = p.displayName?.takeIf { it.isNotBlank() }
                    if (name != null) knownDisplayNames[p.identity] = name
                }
                if (!offline) {
                    lkList
                } else {
                    val out = ArrayList<Participant>(meshPeers.size + 1)
                    val seen = HashSet<String>(meshPeers.size + 1)
                    val selfId = currentUserIdProvider()?.takeIf { it.isNotBlank() }
                    if (selfId != null) {
                        val selfName = knownDisplayNames[selfId]
                            ?: lkList.firstOrNull { it.identity == selfId }?.displayName
                        out.add(Participant(identity = selfId, isGhost = false, displayName = selfName))
                        seen.add(selfId)
                    }
                    for (peer in meshPeers) {
                        val resolvedId = port.resolveOnlineMemberId(peer.id) ?: peer.id
                        if (!seen.add(resolvedId)) continue
                        val name = knownDisplayNames[resolvedId]?.takeIf { it.isNotBlank() }
                            ?: peer.name.takeIf { it.isNotBlank() && it != "Rider" }
                        out.add(Participant(identity = resolvedId, isGhost = !peer.isOnline, displayName = name))
                    }
                    out
                }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), liveKitManager.participants.value)
        }
    }

    private val unifiedSpeakerAndConn: StateFlow<Pair<String?, ConnectionState>> = run {
        val port = offlinePort
        if (port == null) {
            combine(liveKitManager.activeSpeaker, liveKitManager.connectionState) { spk, conn -> spk to conn }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null to liveKitManager.connectionState.value)
        } else {
            combine(
                liveKitManager.activeSpeaker,
                liveKitManager.connectionState,
                port.activeSpeakerIds,
                offlineEngineActive
            ) { lkSpk, lkConn, meshSpks, offline ->
                if (offline) {
                    val spk = meshSpks.firstOrNull()?.let { port.resolveOnlineMemberId(it) ?: it }
                    spk to ConnectionState.DISCONNECTED
                } else {
                    lkSpk to lkConn
                }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null to liveKitManager.connectionState.value)
        }
    }

    private val liveFeed = combine(
        combine(
            unifiedParticipants,
            unifiedRemoteLocations.runningFold(emptyMap<String, RiderLocation>()) { last, latest ->
                val now = nowMsProvider()
                latest.mapNotNull { (id, fix) ->
                    val previous = last[id]
                    val selected = when {
                        fix.lat !in -90.0..90.0 || fix.lng !in -180.0..180.0 -> previous
                        previous != null && fix.timestamp < previous.timestamp &&
                            previous.timestamp in (now - RECENT_LOCATION_THRESHOLD_MS)..now -> previous
                        fix.timestamp > now + RECENT_LOCATION_THRESHOLD_MS -> fix.copy(timestamp = now)
                        else -> fix
                    }
                    selected?.let { id to it }
                }.toMap()
            },
            locationService.currentLocation
        ) { participants, remoteLocations, selfLocation ->
            Triple(participants, remoteLocations, selfLocation)
        },
        combine(
            unifiedSpeakerAndConn,
            routeFeed
        ) { (activeSpeaker, connectionState), (ride, lkRoute, enriched) ->
            LiveFeedSnapshot(
                participants = emptyList(),
                remoteLocations = emptyMap(),
                selfLocation = null,
                activeSpeaker = activeSpeaker,
                connectionState = connectionState,
                ride = ride,
                liveKitRoute = lkRoute,
                resolvedRoute = enriched
            )
        }
    ) { (participants, remoteLocations, selfLocation), partial ->
        partial.copy(
            participants = participants,
            remoteLocations = remoteLocations,
            selfLocation = selfLocation
        )
    }

    private data class LegUiBundle(
        val nextInstruction: String?,
        val legSnapshot: RouteLegSnapshot,
        val leg1Polyline: List<LatLng>,
        val leg1Meta: Pair<Int, Int>?,
        val isOfflineActive: Boolean
    )

    private val legUiBundle = combine(
        resolvedNextInstructionFlow,
        legSnapshotFlow,
        leg1PolylineFlow,
        leg1MetaFlow,
        offlineEngineActive
    ) { nextInstr, legSnap, leg1Poly, leg1Meta, offlineActive ->
        LegUiBundle(nextInstr, legSnap, leg1Poly, leg1Meta, offlineActive)
    }

    init {
        viewModelScope.launch {
            offlineEngineActive.collect { offline ->
                legSnapshotFlow.value = legStateMachine.updateOfflineMode(offline)
            }
        }
        viewModelScope.launch {
            locationService.currentLocation.collect { loc ->
                if (loc != null) {
                    val nowLegMs = legClockMsProvider()
                    val prev = legStateMachine.snapshot.state
                    val prevGpsLost = legStateMachine.snapshot.gpsLost
                    val updated = legStateMachine.onLocationUpdate(
                        lat = loc.latitude,
                        lng = loc.longitude,
                        accuracyMeters = loc.accuracy,
                        nowMs = nowLegMs
                    )
                    legSnapshotFlow.value = updated
                    if (prevGpsLost && !updated.gpsLost) {
                        voiceAnnouncementManager?.announce(
                            com.ridervoice.announcements.AnnouncementEvent.GpsRestored,
                            isDeafened = isEffectivelyDeafened()
                        )
                    }
                    if (updated.state != prev) {
                        _legTransitionEvents.tryEmit(updated.state)
                        val annEvent = when (updated.state) {
                            RouteLegState.AT_START -> com.ridervoice.announcements.AnnouncementEvent.RouteAtStart
                            RouteLegState.TO_DEST -> if (prev == RouteLegState.AT_START || prev == RouteLegState.TO_START) {
                                com.ridervoice.announcements.AnnouncementEvent.RouteLeg2Started
                            } else null
                            RouteLegState.OFF_ROUTE -> com.ridervoice.announcements.AnnouncementEvent.RouteOffRoute
                            RouteLegState.ARRIVED -> com.ridervoice.announcements.AnnouncementEvent.RouteArrived
                            else -> null
                        }
                        if (annEvent != null) {
                            voiceAnnouncementManager?.announce(
                                annEvent,
                                isDeafened = isEffectivelyDeafened()
                            )
                        }
                    }
                    if (updated.shouldReroute) {
                        triggerOffRouteReroute(loc)
                    } else if (
                        updated.state == RouteLegState.TO_START &&
                        updated.isApproximateLeg1 &&
                        !offlineEngineActive.value &&
                        leg1AutoFetchKey != lastRouteEnrichKey &&
                        (lastLeg1FetchAttemptMs < 0L || (nowLegMs - lastLeg1FetchAttemptMs) >= 15_000L) &&
                        !rerouteInFlight
                    ) {
                        // First GPS fix arrived (or retrying after transient failure) -> fetch real Leg 1 polyline
                        lastLeg1FetchAttemptMs = nowLegMs
                        triggerOffRouteReroute(loc)
                    }
                }
            }
        }
        if (enableGpsLossTicker) {
            viewModelScope.launch {
                while (true) {
                    kotlinx.coroutines.delay(3_000L)
                    freshnessTick.value = nowMsProvider() / 10_000
                    tickGpsWatchdog()
                }
            }
        }
    }

    @VisibleForTesting
    internal fun tickGpsWatchdog() {
        val prev = legStateMachine.snapshot
        if (prev.state == RouteLegState.NO_ROUTE || prev.state == RouteLegState.ARRIVED) return
        val updated = legStateMachine.onTick(legClockMsProvider())
        if (updated != prev) {
            legSnapshotFlow.value = updated
            if (!prev.gpsLost && updated.gpsLost) {
                voiceAnnouncementManager?.announce(
                    com.ridervoice.announcements.AnnouncementEvent.GpsLost,
                    isDeafened = isEffectivelyDeafened()
                )
            }
        }
    }

    private val freshnessTick = MutableStateFlow(0L)
    val uiState: StateFlow<ConvoyMapUiState> = combine(liveFeed, controls, legUiBundle, freshnessTick) { feed, control, bundle, _ ->
        val mergedRoute = mergeRoutesWithLivePrecedence(
            resolved = feed.resolvedRoute,
            rideRoute = feed.ride?.route,
            lkRoute = feed.liveKitRoute
        )

        val legSnap = bundle.legSnapshot
        val effectiveInstruction = when (legSnap.state) {
            RouteLegState.TO_DEST, RouteLegState.NO_ROUTE -> legSnap.currentInstruction ?: bundle.nextInstruction
            else -> legSnap.currentInstruction
        }

        buildConvoyMapUiState(
            participants = feed.participants,
            remoteLocations = feed.remoteLocations,
            selfLocation = feed.selfLocation,
            activeSpeaker = feed.activeSpeaker,
            connectionState = feed.connectionState,
            isOfflineMeshActive = bundle.isOfflineActive,
            ride = feed.ride,
            selfId = currentUserIdProvider(),
            nowMs = nowMsProvider(),
            selectedRiderId = control.selectedRiderId,
            navigateTargetRiderId = control.navigateTargetRiderId,
            mapStyle = control.mapStyle,
            isFollowingSelf = control.isFollowingSelf,
            hasLocationPermission = control.hasLocationPermission,
            fitConvoySignal = control.fitConvoySignal,
            centerSelfSignal = control.centerSelfSignal,
            focusDestinationSignal = control.focusDestinationSignal,
            focusMeetupSignal = control.focusMeetupSignal,
            route = mergedRoute,
            nextInstruction = effectiveInstruction,
            leg1PolylinePoints = bundle.leg1Polyline,
            leg1DistanceMeters = bundle.leg1Meta?.first,
            leg1EstimatedDurationMin = bundle.leg1Meta?.second,
            legSnapshot = legSnap
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ConvoyMapUiState(hasLocationPermission = safeHasLocationPermission())
    )

    private fun triggerOffRouteReroute(selfLoc: Location) {
        val places = routePlacesService ?: return
        if (offlineEngineActive.value || rerouteInFlight) return
        val capturedRoomRef = lastRouteRoomRef
        val currentRoute = mergeRoutesWithLivePrecedence(
            resolved = resolvedRouteFlow.value,
            rideRoute = activeRideRepository.state.value?.route,
            lkRoute = liveKitManager.convoyRoute.value
        ) ?: return

        val snap = legStateMachine.snapshot
        val targetLeg = if (snap.state == RouteLegState.OFF_ROUTE) snap.preOffRouteState else snap.state
        val targetLat: Double?
        val targetLng: Double?
        if (targetLeg == RouteLegState.TO_START) {
            targetLat = currentRoute.originLat ?: currentRoute.meetupLat
            targetLng = currentRoute.originLng ?: currentRoute.meetupLng
        } else {
            targetLat = currentRoute.destinationLat ?: currentRoute.meetupLat
            targetLng = currentRoute.destinationLng ?: currentRoute.meetupLng
        }
        if (targetLat == null || targetLng == null) return

        // Only include meetupLat/Lng as a mid-route waypoint on Leg 2 reroute when:
        // (a) meetup is distinct from a meet-up-only start (originLat != null), AND
        // (b) meetup is still ahead of the rider toward destination (never route backwards!).
        val includeMeetupWaypoint = targetLeg != RouteLegState.TO_START &&
            currentRoute.originLat != null &&
            currentRoute.meetupLat != null &&
            currentRoute.meetupLng != null &&
            haversineMeters(selfLoc.latitude, selfLoc.longitude, targetLat, targetLng) >
                haversineMeters(currentRoute.meetupLat, currentRoute.meetupLng, targetLat, targetLng) + 150.0

        val capturedGeneration = routeGeneration
        rerouteInFlight = true
        rerouteJob?.cancel()
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val thisJob = coroutineContext[kotlinx.coroutines.Job]
            try {
                val dirs = places.fetchRoute(
                    originLat = selfLoc.latitude,
                    originLng = selfLoc.longitude,
                    destLat = targetLat,
                    destLng = targetLng,
                    waypointLat = if (includeMeetupWaypoint) currentRoute.meetupLat else null,
                    waypointLng = if (includeMeetupWaypoint) currentRoute.meetupLng else null
                )
                if (lastRouteRoomRef != capturedRoomRef || routeGeneration != capturedGeneration) return@launch
                if (dirs != null) {
                    val decoded = GooglePlacesRouteService.decodePolyline(dirs.encodedPolyline)
                    val geoPoints = decoded.map { GeoPoint(it.latitude, it.longitude) }
                    if (targetLeg == RouteLegState.TO_START) {
                        leg1PolylineFlow.value = decoded
                        leg1MetaFlow.value = dirs.distanceMeters to dirs.durationMinutes
                        leg1AutoFetchKey = lastRouteEnrichKey
                        legSnapshotFlow.value = legStateMachine.updateLeg1Directions(geoPoints, dirs.steps)
                    } else {
                        resolvedNextInstructionFlow.value = dirs.nextInstruction
                        val updatedRoute = currentRoute.mergeWith(
                            ConvoyRoute(
                                distanceMeters = dirs.distanceMeters,
                                estimatedDurationMin = dirs.durationMinutes,
                                encodedPolyline = dirs.encodedPolyline
                            )
                        )
                        resolvedRouteFlow.value = updatedRoute
                        if (capturedRoomRef != null) {
                            lastRouteEnrichKey = buildRouteEnrichKey(capturedRoomRef, updatedRoute)
                        }
                        legSnapshotFlow.value = legStateMachine.updateLeg2Directions(geoPoints, dirs.steps)
                    }
                }
            } finally {
                if (rerouteJob === thisJob) {
                    rerouteInFlight = false
                    rerouteJob = null
                }
            }
        }
        rerouteJob = job
        job.start()
    }

    fun refreshRoute(roomNameFallback: String) {
        val ride = activeRideRepository.state.value
        val roomRef = ride?.roomId?.takeIf { it.isNotBlank() } ?: roomNameFallback
        // Clear stale state from any previous room BEFORE merging routes (F-01)
        if (lastRouteRoomRef != roomRef) {
            refreshRouteJob?.cancel()
            rerouteJob?.cancel()
            rerouteJob = null
            rerouteInFlight = false
            routeGeneration++
            lastRouteRoomRef = roomRef
            lastRouteEnrichKey = null
            leg1AutoFetchKey = null
            lastLeg1FetchAttemptMs = -1L
            lastStartTargetCoords = null
            lastDestTargetCoords = null
            resolvedRouteFlow.value = null
            resolvedNextInstructionFlow.value = null
            leg1PolylineFlow.value = emptyList()
            leg1MetaFlow.value = null
            legSnapshotFlow.value = legStateMachine.setRoute(
                start = null,
                destination = null,
                preserveProgressIfSameEndpoints = false
            )
        }
        val existingRoute = mergeRoutesWithLivePrecedence(
            resolved = resolvedRouteFlow.value,
            rideRoute = ride?.route,
            lkRoute = liveKitManager.convoyRoute.value
        )
        val enrichKey = buildRouteEnrichKey(roomRef, existingRoute)
        val needsLeg1Fetch = legStateMachine.snapshot.state == RouteLegState.TO_START &&
            leg1PolylineFlow.value.size < 2 &&
            locationService.currentLocation.value != null &&
            !offlineEngineActive.value
        if (lastRouteEnrichKey == enrichKey && existingRoute?.encodedPolyline != null && !needsLeg1Fetch) return
        lastRouteEnrichKey = enrichKey

        refreshRouteJob?.cancel()
        refreshRouteJob = viewModelScope.launch {
            var workingRoute = existingRoute

            // Hydrate origin/destination from DB via lobby status if joined without lobby hydration
            if ((workingRoute == null || (workingRoute.originName.isNullOrBlank() && workingRoute.destinationName.isNullOrBlank())) &&
                apiService != null && roomRef.isNotBlank()
            ) {
                try {
                    val res = apiService.getLobbyStatus(roomRef)
                    val body = res.body()
                    if (res.isSuccessful && body != null) {
                        val dbRoute = ConvoyRoute(
                            originName = body.origin,
                            destinationName = body.destination,
                            meetupPoint = body.meetupPoint,
                            estimatedDurationMin = body.estimatedDurationMin
                        ).takeIf { it.hasAnyRouteInfo }
                        if (dbRoute != null) {
                            workingRoute = workingRoute?.mergeWith(dbRoute) ?: dbRoute
                            if (lastRouteRoomRef == roomRef) {
                                activeRideRepository.updateRoute(workingRoute)
                            }
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }

            if (lastRouteRoomRef != roomRef) return@launch
            if (workingRoute == null || !workingRoute.hasAnyRouteInfo) return@launch

            val places = routePlacesService
            if (places != null) {
                val needOriginCoords = !workingRoute.originName.isNullOrBlank() && !workingRoute.hasOriginCoords
                val needDestCoords = !workingRoute.destinationName.isNullOrBlank() && !workingRoute.hasDestinationCoords
                val needMeetupCoords = !workingRoute.meetupPoint.isNullOrBlank() && !workingRoute.hasMeetupCoords
                if (needOriginCoords || needDestCoords || needMeetupCoords) {
                    val startDeferred = async {
                        if (needOriginCoords) places.geocodeName(workingRoute!!.originName!!) else null
                    }
                    val destDeferred = async {
                        if (needDestCoords) places.geocodeName(workingRoute!!.destinationName!!) else null
                    }
                    val meetupDeferred = async {
                        if (needMeetupCoords) places.geocodeName(workingRoute!!.meetupPoint!!) else null
                    }
                    val startResolved = startDeferred.await()
                    val destResolved = destDeferred.await()
                    val meetupResolved = meetupDeferred.await()
                    if (lastRouteRoomRef != roomRef) return@launch
                    workingRoute = workingRoute.mergeWith(
                        ConvoyRoute(
                            originName = workingRoute.originName ?: startResolved?.name,
                            originLat = startResolved?.lat,
                            originLng = startResolved?.lng,
                            destinationName = workingRoute.destinationName ?: destResolved?.name,
                            destinationLat = destResolved?.lat,
                            destinationLng = destResolved?.lng,
                            meetupPoint = workingRoute.meetupPoint ?: meetupResolved?.name,
                            meetupLat = meetupResolved?.lat,
                            meetupLng = meetupResolved?.lng
                        )
                    )
                }

                // Never silently substitute selfLoc for a named origin/meetup if geocoding failed —
                // otherwise Leg 2 would route directly Current -> Destination and skip the Starting Point!
                val hasExplicitStartName = !workingRoute.originName.isNullOrBlank() || !workingRoute.meetupPoint.isNullOrBlank()
                val startTargetLat = workingRoute.originLat ?: workingRoute.meetupLat
                val startTargetLng = workingRoute.originLng ?: workingRoute.meetupLng
                val startTargetCoords = if (startTargetLat != null && startTargetLng != null) {
                    startTargetLat to startTargetLng
                } else null
                val legEndLat = workingRoute.destinationLat ?: workingRoute.meetupLat
                val legEndLng = workingRoute.destinationLng ?: workingRoute.meetupLng
                val destTargetCoords = if (legEndLat != null && legEndLng != null) {
                    legEndLat to legEndLng
                } else null
                val hadSeededRoute = lastStartTargetCoords != null ||
                    lastDestTargetCoords != null ||
                    legStateMachine.snapshot.state != RouteLegState.NO_ROUTE
                val startChangedInRoom = hadSeededRoute && lastStartTargetCoords != startTargetCoords
                val destChangedInRoom = hadSeededRoute && lastDestTargetCoords != destTargetCoords
                // If starting point or destination changed within the same room, invalidate in-flight reroutes
                // and stale turn instructions / Leg 1 polylines so fresh directions are fetched for the new endpoints.
                if (startChangedInRoom || destChangedInRoom) {
                    routeGeneration++
                    rerouteJob?.cancel()
                    rerouteJob = null
                    rerouteInFlight = false
                    resolvedNextInstructionFlow.value = null
                }
                if (startChangedInRoom) {
                    leg1PolylineFlow.value = emptyList()
                    leg1MetaFlow.value = null
                    leg1AutoFetchKey = null
                    lastLeg1FetchAttemptMs = -1L
                }
                val initialSelfLoc = locationService.currentLocation.value
                val legStartLat = startTargetLat ?: if (!hasExplicitStartName) initialSelfLoc?.latitude else null
                val legStartLng = startTargetLng ?: if (!hasExplicitStartName) initialSelfLoc?.longitude else null

                var leg2Steps: List<com.ridervoice.navigation.RouteStep> = emptyList()
                var leg1Steps: List<com.ridervoice.navigation.RouteStep> = emptyList()
                var leg1Decoded: List<LatLng> = leg1PolylineFlow.value

                if (legStartLat != null && legStartLng != null && legEndLat != null && legEndLng != null &&
                    (workingRoute.encodedPolyline.isNullOrBlank() || resolvedNextInstructionFlow.value == null)
                ) {
                    val directions = places.fetchRoute(
                        originLat = legStartLat,
                        originLng = legStartLng,
                        destLat = legEndLat,
                        destLng = legEndLng,
                        waypointLat = workingRoute.meetupLat,
                        waypointLng = workingRoute.meetupLng
                    )
                    if (lastRouteRoomRef != roomRef) return@launch
                    if (directions != null) {
                        resolvedNextInstructionFlow.value = directions.nextInstruction
                        leg2Steps = directions.steps
                        workingRoute = workingRoute.mergeWith(
                            ConvoyRoute(
                                estimatedDurationMin = workingRoute.estimatedDurationMin ?: directions.durationMinutes,
                                distanceMeters = directions.distanceMeters,
                                encodedPolyline = directions.encodedPolyline
                            )
                        )
                    }
                }

                // Re-read fresh GPS after async geocoding / Leg 2 directions so GPS arriving mid-fetch is never missed (F-07)
                val freshSelfLoc = locationService.currentLocation.value
                var leg1FetchedNow = false
                if (freshSelfLoc != null && startTargetLat != null && startTargetLng != null && !offlineEngineActive.value) {
                    val distToStart = haversineMeters(freshSelfLoc.latitude, freshSelfLoc.longitude, startTargetLat, startTargetLng)
                    if (distToStart > RouteLegStateMachine.DEFAULT_ARRIVAL_RADIUS_M && leg1Decoded.size < 2) {
                        val leg1Dirs = places.fetchRoute(
                            originLat = freshSelfLoc.latitude,
                            originLng = freshSelfLoc.longitude,
                            destLat = startTargetLat,
                            destLng = startTargetLng
                        )
                        if (lastRouteRoomRef != roomRef) return@launch
                        if (leg1Dirs != null) {
                            leg1Decoded = GooglePlacesRouteService.decodePolyline(leg1Dirs.encodedPolyline)
                            leg1PolylineFlow.value = leg1Decoded
                            leg1MetaFlow.value = leg1Dirs.distanceMeters to leg1Dirs.durationMinutes
                            leg1Steps = leg1Dirs.steps
                            leg1FetchedNow = true
                        }
                    }
                }

                if (hasExplicitStartName && startTargetCoords == null) {
                    // Named Start failed geocoding: do NOT jump state machine straight to TO_DEST (F-06).
                    // If any previous route state was already seeded in this room, clear stale Leg 1,
                    // turn instructions, in-flight reroutes, and state machine so old coordinates never linger.
                    if (lastStartTargetCoords != null || lastDestTargetCoords != null || legStateMachine.snapshot.state != RouteLegState.NO_ROUTE) {
                        routeGeneration++
                        rerouteJob?.cancel()
                        rerouteJob = null
                        rerouteInFlight = false
                        leg1PolylineFlow.value = emptyList()
                        leg1MetaFlow.value = null
                        leg1AutoFetchKey = null
                        lastLeg1FetchAttemptMs = -1L
                        resolvedNextInstructionFlow.value = null
                        lastStartTargetCoords = null
                        lastDestTargetCoords = null
                        legSnapshotFlow.value = legStateMachine.setRoute(
                            start = null,
                            destination = null,
                            preserveProgressIfSameEndpoints = false
                        )
                    }
                    // Allow retry on next refreshRoute().
                    lastRouteEnrichKey = null
                } else {
                    val prevStartCoords = lastStartTargetCoords
                    val prevDestCoords = lastDestTargetCoords
                    lastStartTargetCoords = startTargetCoords
                    lastDestTargetCoords = destTargetCoords
                    val leg2Decoded = workingRoute.encodedPolyline?.takeIf { it.isNotBlank() }?.let {
                        GooglePlacesRouteService.decodePolyline(it)
                    }.orEmpty()
                    val startGeo = if (startTargetLat != null && startTargetLng != null) GeoPoint(startTargetLat, startTargetLng) else null
                    val destGeo = if (legEndLat != null && legEndLng != null) GeoPoint(legEndLat, legEndLng) else null
                    val wasNoRouteOrChangedEndpoints = legStateMachine.snapshot.state == RouteLegState.NO_ROUTE ||
                        prevStartCoords != startTargetCoords ||
                        prevDestCoords != destTargetCoords
                    if (legStateMachine.snapshot.state == RouteLegState.OFF_ROUTE && !wasNoRouteOrChangedEndpoints) {
                        // Never falsely clear OFF_ROUTE when reopening map with unchanged endpoints (F-09)
                        if (leg1FetchedNow) {
                            legSnapshotFlow.value = legStateMachine.updateLeg1Directions(
                                leg1Decoded.map { GeoPoint(it.latitude, it.longitude) },
                                leg1Steps
                            )
                        }
                    } else {
                        legSnapshotFlow.value = legStateMachine.setRoute(
                            start = startGeo,
                            destination = destGeo,
                            leg1Poly = leg1Decoded.map { GeoPoint(it.latitude, it.longitude) },
                            leg1Steps = leg1Steps,
                            leg2Poly = leg2Decoded.map { GeoPoint(it.latitude, it.longitude) },
                            leg2Steps = leg2Steps,
                            offline = offlineEngineActive.value,
                            preserveProgressIfSameEndpoints = true
                        )
                        val seedSelfLoc = locationService.currentLocation.value
                        if (wasNoRouteOrChangedEndpoints && seedSelfLoc != null) {
                            legSnapshotFlow.value = legStateMachine.onLocationUpdate(
                                lat = seedSelfLoc.latitude,
                                lng = seedSelfLoc.longitude,
                                accuracyMeters = seedSelfLoc.accuracy,
                                nowMs = legClockMsProvider()
                            )
                        }
                    }
                }
            } else {
                // Even without a places service (tests or offline), seed the leg state machine from cached coords/polyline
                val hasExplicitStartName = !workingRoute.originName.isNullOrBlank() || !workingRoute.meetupPoint.isNullOrBlank()
                val startLat = workingRoute.originLat ?: workingRoute.meetupLat
                val startLng = workingRoute.originLng ?: workingRoute.meetupLng
                val destLat = workingRoute.destinationLat ?: workingRoute.meetupLat
                val destLng = workingRoute.destinationLng ?: workingRoute.meetupLng
                if (!hasExplicitStartName || (startLat != null && startLng != null)) {
                    val leg2Decoded = workingRoute.encodedPolyline?.takeIf { it.isNotBlank() }?.let {
                        GooglePlacesRouteService.decodePolyline(it)
                    }.orEmpty()
                    legSnapshotFlow.value = legStateMachine.setRoute(
                        start = if (startLat != null && startLng != null) GeoPoint(startLat, startLng) else null,
                        destination = if (destLat != null && destLng != null) GeoPoint(destLat, destLng) else null,
                        leg2Poly = leg2Decoded.map { GeoPoint(it.latitude, it.longitude) },
                        offline = offlineEngineActive.value,
                        preserveProgressIfSameEndpoints = true
                    )
                }
            }

            if (lastRouteRoomRef != roomRef) return@launch
            resolvedRouteFlow.value = workingRoute
            val postEnrichKey = buildRouteEnrichKey(roomRef, workingRoute)
            if (lastRouteEnrichKey != null) {
                lastRouteEnrichKey = postEnrichKey
            }
            if (leg1PolylineFlow.value.size >= 2) {
                leg1AutoFetchKey = postEnrichKey
            }
            activeRideRepository.updateRoute(workingRoute)
        }
    }

    fun refreshTrackingIfPermitted() {
        val granted = safeHasLocationPermission()
        controls.update { it.copy(hasLocationPermission = granted) }
        if (granted) {
            locationService.startTracking()
        }
    }

    fun onLocationPermissionResult(granted: Boolean) {
        val effective = granted || safeHasLocationPermission()
        controls.update { it.copy(hasLocationPermission = effective) }
        if (effective) {
            locationService.startTracking()
        }
    }

    fun selectRider(riderId: String?) {
        controls.update {
            val toggled = if (riderId != null && it.selectedRiderId == riderId) null else riderId
            it.copy(
                selectedRiderId = toggled,
                isFollowingSelf = false
            )
        }
    }

    fun cycleMapStyle() {
        controls.update { it.copy(mapStyle = it.mapStyle.next()) }
    }

    fun requestFitConvoy() {
        controls.update {
            it.copy(
                isFollowingSelf = false,
                fitConvoySignal = it.fitConvoySignal + 1
            )
        }
    }

    fun requestCenterOnSelf() {
        controls.update {
            it.copy(
                isFollowingSelf = true,
                centerSelfSignal = it.centerSelfSignal + 1
            )
        }
    }

    fun requestFocusDestination() {
        controls.update {
            it.copy(
                isFollowingSelf = false,
                selectedRiderId = null,
                focusDestinationSignal = it.focusDestinationSignal + 1
            )
        }
    }

    fun requestFocusMeetup() {
        controls.update {
            it.copy(
                isFollowingSelf = false,
                selectedRiderId = null,
                focusMeetupSignal = it.focusMeetupSignal + 1
            )
        }
    }

    fun requestNavigateToRiderInApp(riderId: String?) {
        controls.update {
            val nextTarget = if (riderId != null && it.navigateTargetRiderId == riderId) null else riderId
            it.copy(
                isFollowingSelf = false,
                selectedRiderId = riderId ?: it.selectedRiderId,
                navigateTargetRiderId = nextTarget
            )
        }
    }

    fun disableAutoFollow() {
        controls.update {
            if (it.isFollowingSelf) it.copy(isFollowingSelf = false) else it
        }
    }

    private fun safeHasLocationPermission(): Boolean {
        return try {
            locationPermissionChecker()
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val RECENT_LOCATION_THRESHOLD_MS = 60_000L
        private const val LOCAL_SELF_FALLBACK_ID = "__self__"

        internal fun buildConvoyMapUiState(
            participants: List<Participant>,
            remoteLocations: Map<String, RiderLocation>,
            selfLocation: Location?,
            activeSpeaker: String?,
            connectionState: ConnectionState,
            ride: ActiveRideRepository.ActiveRide?,
            selfId: String?,
            nowMs: Long,
            selectedRiderId: String?,
            navigateTargetRiderId: String? = null,
            mapStyle: ConvoyMapStyle,
            isFollowingSelf: Boolean,
            hasLocationPermission: Boolean,
            fitConvoySignal: Int,
            centerSelfSignal: Int,
            focusDestinationSignal: Int = 0,
            focusMeetupSignal: Int = 0,
            route: ConvoyRoute? = ride?.route,
            nextInstruction: String? = null,
            leg1PolylinePoints: List<LatLng> = emptyList(),
            leg1DistanceMeters: Int? = null,
            leg1EstimatedDurationMin: Int? = null,
            legSnapshot: RouteLegSnapshot = RouteLegSnapshot(),
            isOfflineMeshActive: Boolean = false
        ): ConvoyMapUiState {
            val resolvedSelfId = selfId?.takeIf { it.isNotBlank() } ?: LOCAL_SELF_FALLBACK_ID
            val rideId = ride?.roomId
            val selfLat = selfLocation?.latitude
            val selfLng = selfLocation?.longitude

            val itemsById = linkedMapOf<String, RiderMapItem>()

            // Always put current rider first so they know their own GPS status on the map
            val selfParticipant = participants.firstOrNull { it.identity == resolvedSelfId }
            val selfRemoteFallback = remoteLocations[resolvedSelfId]
            val effectiveSelfLat = selfLat ?: selfRemoteFallback?.lat
            val effectiveSelfLng = selfLng ?: selfRemoteFallback?.lng
            val selfTimestamp = when {
                selfLocation != null -> selfLocation.time.takeIf { it > 0L }?.coerceAtMost(nowMs) ?: nowMs
                else -> selfRemoteFallback?.timestamp
            }
            itemsById[resolvedSelfId] = RiderMapItem(
                riderId = resolvedSelfId,
                displayName = ParticipantNameResolver.resolve(
                    identity = resolvedSelfId,
                    livekitName = selfParticipant?.displayName,
                    isCurrentUser = true,
                    rideId = rideId
                ),
                isSelf = true,
                isHost = ride?.isHost == true,
                isSpeaking = activeSpeaker == resolvedSelfId,
                isGhost = selfParticipant?.isGhost ?: false,
                lat = effectiveSelfLat,
                lng = effectiveSelfLng,
                speedMps = selfLocation?.speed ?: selfRemoteFallback?.speed,
                headingDeg = selfLocation?.bearing ?: selfRemoteFallback?.heading,
                locationTimestampMs = selfTimestamp,
                distanceFromSelfMeters = if (effectiveSelfLat != null && effectiveSelfLng != null) 0.0 else null,
                isLocationRecent = selfTimestamp != null && (nowMs - selfTimestamp) <= RECENT_LOCATION_THRESHOLD_MS
            )

            // Add every participant in the LiveKit voice room
            for (participant in participants) {
                if (participant.identity == resolvedSelfId) continue
                val loc = remoteLocations[participant.identity]
                val dist = if (effectiveSelfLat != null && effectiveSelfLng != null && loc != null) {
                    haversineMeters(effectiveSelfLat, effectiveSelfLng, loc.lat, loc.lng)
                } else {
                    null
                }
                itemsById[participant.identity] = RiderMapItem(
                    riderId = participant.identity,
                    displayName = ParticipantNameResolver.resolve(
                        identity = participant.identity,
                        livekitName = participant.displayName,
                        isCurrentUser = false,
                        rideId = rideId
                    ),
                    isSelf = false,
                    isHost = false,
                    isSpeaking = activeSpeaker == participant.identity,
                    isGhost = participant.isGhost,
                    lat = loc?.lat,
                    lng = loc?.lng,
                    speedMps = loc?.speed,
                    headingDeg = loc?.heading,
                    locationTimestampMs = loc?.timestamp,
                    distanceFromSelfMeters = dist,
                    isLocationRecent = loc != null && (nowMs - loc.timestamp) <= RECENT_LOCATION_THRESHOLD_MS
                )
            }

            // Include any rider with a recent remote location packet even if participant sync lags
            for ((locRiderId, loc) in remoteLocations) {
                if (locRiderId == resolvedSelfId || itemsById.containsKey(locRiderId)) continue
                val dist = if (effectiveSelfLat != null && effectiveSelfLng != null) {
                    haversineMeters(effectiveSelfLat, effectiveSelfLng, loc.lat, loc.lng)
                } else {
                    null
                }
                itemsById[locRiderId] = RiderMapItem(
                    riderId = locRiderId,
                    displayName = ParticipantNameResolver.resolve(
                        identity = locRiderId,
                        isCurrentUser = false,
                        rideId = rideId
                    ),
                    isSelf = false,
                    isHost = false,
                    isSpeaking = activeSpeaker == locRiderId,
                    isGhost = false,
                    lat = loc.lat,
                    lng = loc.lng,
                    speedMps = loc.speed,
                    headingDeg = loc.heading,
                    locationTimestampMs = loc.timestamp,
                    distanceFromSelfMeters = dist,
                    isLocationRecent = (nowMs - loc.timestamp) <= RECENT_LOCATION_THRESHOLD_MS
                )
            }

            // Keep self first, then live-location riders, then speaking, then alphabetical
            val sortedRiders = itemsById.values.sortedWith(
                compareByDescending<RiderMapItem> { it.isSelf }
                    .thenByDescending { it.isSpeaking }
                    .thenByDescending { it.hasLocation }
                    .thenBy { it.isGhost }
                    .thenBy { it.displayName.lowercase() }
            )

            val uiRoute = route?.takeIf { it.hasAnyRouteInfo }?.let { r ->
                val originLatLng = if (r.hasOriginCoords) LatLng(r.originLat!!, r.originLng!!) else null
                val destLatLng = if (r.hasDestinationCoords) LatLng(r.destinationLat!!, r.destinationLng!!) else null
                val meetupLatLng = if (r.hasMeetupCoords) LatLng(r.meetupLat!!, r.meetupLng!!) else null
                val poly = r.encodedPolyline?.takeIf { it.isNotBlank() }?.let {
                    GooglePlacesRouteService.decodePolyline(it)
                }.orEmpty()
                val liveDestMeters = if (effectiveSelfLat != null && effectiveSelfLng != null && destLatLng != null) {
                    haversineMeters(effectiveSelfLat, effectiveSelfLng, destLatLng.latitude, destLatLng.longitude).roundToInt()
                } else {
                    r.distanceMeters
                }
                val isLeg1Active = legSnapshot.state == RouteLegState.TO_START ||
                    (legSnapshot.state == RouteLegState.OFF_ROUTE && legSnapshot.preOffRouteState == RouteLegState.TO_START)
                val liveMeetupMeters = if (effectiveSelfLat != null && effectiveSelfLng != null) {
                    val target = if (isLeg1Active) (originLatLng ?: meetupLatLng) else (meetupLatLng ?: originLatLng)
                    target?.let {
                        haversineMeters(effectiveSelfLat, effectiveSelfLng, it.latitude, it.longitude).roundToInt()
                    }
                } else {
                    null
                }
                ConvoyRouteUiState(
                    originName = r.originName,
                    originLatLng = originLatLng,
                    destinationName = r.destinationName,
                    destinationLatLng = destLatLng,
                    meetupPoint = r.meetupPoint,
                    meetupLatLng = meetupLatLng,
                    polylinePoints = poly,
                    leg1PolylinePoints = leg1PolylinePoints,
                    leg1DistanceMeters = leg1DistanceMeters,
                    leg1EstimatedDurationMin = leg1EstimatedDurationMin,
                    distanceMeters = r.distanceMeters,
                    distanceToDestinationMeters = liveDestMeters,
                    distanceToMeetupMeters = liveMeetupMeters,
                    estimatedDurationMin = r.estimatedDurationMin,
                    nextInstruction = nextInstruction,
                    legState = legSnapshot.state,
                    preOffRouteState = legSnapshot.preOffRouteState,
                    isApproximateLeg1 = legSnapshot.isApproximateLeg1,
                    isOfflineRoute = isOfflineMeshActive,
                    gpsLost = legSnapshot.gpsLost,
                    activeLegTargetMeters = legSnapshot.distanceToActiveTargetMeters,
                    activeLegBearingDeg = legSnapshot.bearingToActiveTargetDeg
                )
            }

            return ConvoyMapUiState(
                rideName = ride?.displayName.orEmpty(),
                isOnlineVoiceConnected = connectionState == ConnectionState.CONNECTED,
                isOfflineMeshActive = isOfflineMeshActive,
                hasLocationPermission = hasLocationPermission,
                riders = sortedRiders,
                selectedRiderId = selectedRiderId?.takeIf { id -> sortedRiders.any { it.riderId == id } },
                navigateTargetRiderId = navigateTargetRiderId?.takeIf { id -> sortedRiders.any { it.riderId == id } },
                mapStyle = mapStyle,
                isFollowingSelf = isFollowingSelf,
                fitConvoySignal = fitConvoySignal,
                centerSelfSignal = centerSelfSignal,
                focusDestinationSignal = focusDestinationSignal,
                focusMeetupSignal = focusMeetupSignal,
                route = uiRoute
            )
        }

        private fun argb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        private val REMOTE_BLIP_COLORS = intArrayOf(
            argb(230, 81, 0),    // Deep Ember Orange
            argb(0, 121, 107),   // Deep Teal
            argb(106, 27, 154),  // Royal Plum
            argb(173, 20, 87),   // Magenta Berry
            argb(191, 54, 12)    // Burnt Sienna
        )

        val SELF_BLIP_COLOR_ARGB: Int = argb(21, 101, 192)       // Royal Blue (reserved for You)
        val SPEAKING_RING_COLOR_ARGB: Int = argb(46, 125, 50)   // Bright Moss Green speaking halo
        val STALE_BLIP_COLOR_ARGB: Int = argb(122, 86, 0)       // Warm Ochre stale/ghost
        val START_PIN_COLOR_ARGB: Int = argb(46, 125, 50)       // Green Start pin
        val MEETUP_PIN_COLOR_ARGB: Int = argb(217, 119, 6)      // Amber Gold Meet-up pin
        val DEST_PIN_COLOR_ARGB: Int = argb(198, 40, 40)        // Crimson Destination pin

        @VisibleForTesting
        internal fun mergeRoutesWithLivePrecedenceInternal(
            resolved: ConvoyRoute?,
            rideRoute: ConvoyRoute?,
            lkRoute: ConvoyRoute?
        ): ConvoyRoute? {
            val live = listOfNotNull(rideRoute, lkRoute).reduceOrNull { acc, next -> acc.mergeWith(next) }
            if (resolved == null) return live
            if (live == null) return resolved
            val namesChanged = (!live.originName.isNullOrBlank() && !live.originName.equals(resolved.originName, ignoreCase = true)) ||
                (!live.destinationName.isNullOrBlank() && !live.destinationName.equals(resolved.destinationName, ignoreCase = true)) ||
                (!live.meetupPoint.isNullOrBlank() && !live.meetupPoint.equals(resolved.meetupPoint, ignoreCase = true))
            // ConvoyRoute.mergeWith(incoming) gives precedence to incoming; when route names have not
            // changed, keep resolved's geocoded coordinates, Leg 2 reroute polyline, and enrichments on top of live.
            return if (namesChanged) live else live.mergeWith(resolved)
        }

        fun riderBlipColorArgb(rider: RiderMapItem): Int {
            if (rider.isSelf) return SELF_BLIP_COLOR_ARGB
            if (rider.isGhost || (rider.hasLocation && !rider.isLocationRecent)) return STALE_BLIP_COLOR_ARGB
            val idx = abs(rider.riderId.hashCode()) % REMOTE_BLIP_COLORS.size
            return REMOTE_BLIP_COLORS[idx]
        }

        fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val earthRadiusMeters = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLng = Math.toRadians(lng2 - lng1)
            val rLat1 = Math.toRadians(lat1)
            val rLat2 = Math.toRadians(lat2)
            val a = sin(dLat / 2).pow(2) +
                cos(rLat1) * cos(rLat2) * sin(dLng / 2).pow(2)
            val c = 2 * asin(sqrt(a.coerceIn(0.0, 1.0)))
            return earthRadiusMeters * c
        }

        fun buildBoundsForRiders(
            riders: List<RiderMapItem>,
            route: ConvoyRouteUiState? = null
        ): LatLngBounds? {
            val points = buildList {
                addAll(riders.mapNotNull { it.latLng })
                route?.originLatLng?.let { add(it) }
                route?.meetupLatLng?.let { add(it) }
                route?.destinationLatLng?.let { add(it) }
                val includeLeg1Bounds = route?.legState == RouteLegState.TO_START ||
                    route?.legState == RouteLegState.NO_ROUTE ||
                    (route?.legState == RouteLegState.OFF_ROUTE && route.preOffRouteState == RouteLegState.TO_START)
                val leg1Poly = if (includeLeg1Bounds) route?.leg1PolylinePoints.orEmpty() else emptyList()
                if (leg1Poly.isNotEmpty()) {
                    val step1 = (leg1Poly.size / 16).coerceAtLeast(1)
                    for (i in leg1Poly.indices step step1) {
                        add(leg1Poly[i])
                    }
                    add(leg1Poly.last())
                }
                val poly = route?.polylinePoints.orEmpty()
                if (poly.isNotEmpty()) {
                    val step = (poly.size / 16).coerceAtLeast(1)
                    for (i in poly.indices step step) {
                        add(poly[i])
                    }
                    add(poly.last())
                }
            }
            if (points.size < 2) return null
            val builder = LatLngBounds.Builder()
            points.forEach { builder.include(it) }
            return builder.build()
        }
    }
}
