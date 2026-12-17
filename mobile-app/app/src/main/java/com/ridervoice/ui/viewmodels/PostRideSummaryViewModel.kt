package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector
import com.ridervoice.diagnostics.models.SelfMetricSample
import com.ridervoice.models.RideSession
import com.ridervoice.services.RideRecorder
import com.ridervoice.services.RideSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class PostRideSummaryViewModel @Inject constructor(
    private val rideRecorder: RideRecorder,
    private val networkDiagnosticsCollector: NetworkDiagnosticsCollector,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository
) : ViewModel() {

    val summary: StateFlow<RideSummary?> = rideRecorder.lastSummary
    val isFinalizing: StateFlow<Boolean> = rideRecorder.isFinalizing
    val latestMetric: SelfMetricSample? = networkDiagnosticsCollector.latestSelfMetric.value
    val sampleCount: Int = networkDiagnosticsCollector.sampleCount.value
    private val lastEnded = activeRideRepository.lastEnded.value
    val convoyName: String = lastEnded?.convoyName?.takeIf { it.isNotBlank() }
        ?: activeRideRepository.state.value?.displayName?.takeIf { it.isNotBlank() }
        ?: rideRecorder.lastSummary.value?.roomName?.takeIf { it.isNotBlank() }
        ?: "Ride"
    val testNumber: Int = lastEnded?.testNumber ?: activeRideRepository.state.value?.testNumber ?: 1

    fun save(rideTitle: String = "", privacy: String = "SQUAD", notes: String = "") {
        rideRecorder.saveSessionTitle(
            title = rideTitle,
            fallbackRoomName = convoyName,
            notes = notes,
            privacyState = privacy
        )
    }

    fun discard() {
        rideRecorder.discardLastSession()
    }
}
