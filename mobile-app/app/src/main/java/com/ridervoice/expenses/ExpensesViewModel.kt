package com.ridervoice.expenses

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import com.ridervoice.data.local.RideDao
import com.ridervoice.data.local.entities.RideSessionEntity
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseAuth
import com.google.gson.JsonParser
import com.ridervoice.R
import com.ridervoice.data.repository.SquadRepository
import com.ridervoice.network.privateRecords
import retrofit2.Retrofit
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import com.ridervoice.network.ApiService
import com.ridervoice.invites.InviteEventBus
import com.ridervoice.invites.InviteLiveEvent
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ExpensesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val squad: SquadRepository,
    private val api: ApiService,
    private val updates: SplitUpdates,
    private val events: InviteEventBus,
    retrofit: Retrofit,
    private val rideDao: RideDao,
    private val state: SavedStateHandle
) : ViewModel() {
    private val records by lazy { retrofit.privateRecords() }
    private var ledger = Ledger()
    private val auth = FirebaseAuth.getInstance()
    private var store: TripStore? = null
    private var owner: String? = null
    internal var ride by mutableStateOf<RideSessionEntity?>(null)
        private set

    internal var trips by mutableStateOf<List<Trip>?>(null)
        private set
    var loadingFailed by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var saveFailed by mutableStateOf(false)
        private set
    var syncing by mutableStateOf(false)
        private set
    var syncMessage by mutableIntStateOf(R.string.split_local)
        private set

    internal var shared by mutableStateOf(emptyList<Trip>())
        private set
    var sharedFailed by mutableStateOf(false)
        private set
    var displayName by mutableStateOf(auth.currentUser?.displayName.orEmpty())
        private set
    var friends by mutableStateOf(emptyMap<String, String>())
        private set
    private var sharedRefresh: kotlinx.coroutines.Job? = null

    init {
        load()
        viewModelScope.launch {
            updates.updates.collectLatest { if (it == owner) refreshShared() }
        }
        viewModelScope.launch {
            events.events.collectLatest {
                if (it == InviteLiveEvent.ForceRefresh) {
                    refreshShared()
                    syncPending()
                }
            }
        }
    }

    fun refreshShared() {
        val uid = owner ?: return
        sharedRefresh?.cancel()
        sharedRefresh = viewModelScope.launch {
            try {
                val response = records.sharedExpenses(uid)
                check(response.isSuccessful && auth.currentUser?.uid == uid)
                val json = requireNotNull(response.body()).getAsJsonArray("shared")
                val refreshed = withContext(Dispatchers.Default) { decodeTrips(json.toString(), shared = true) }
                check(auth.currentUser?.uid == uid)
                shared = refreshed
                sharedFailed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                sharedFailed = true
            }
        }
    }

    private fun loadHandles(uid: String) {
        viewModelScope.launch {
            val profile = runCatching { api.getMyProfile().body() }.getOrNull()
            if (auth.currentUser?.uid == uid && !profile?.handle.isNullOrBlank()) {
                displayName = "@" + profile?.handle.orEmpty().removePrefix("@")
            }
        }
        viewModelScope.launch {
            val list = squad.getFriends(uid).getOrNull()
                ?: squad.snapshot.value.takeIf { it.userId == uid }?.friends.orEmpty()
            if (auth.currentUser?.uid == uid) {
                friends = list.filter { it.handle.isNotBlank() && it.id.isNotBlank() && it.id != uid }
                    .associate { "@" + it.handle.removePrefix("@") to it.id }
            }
        }
    }

    fun load() {
        loadingFailed = false
        viewModelScope.launch {
            try {
                val uid = requireNotNull(auth.currentUser?.uid)
                val (storage, data) = withContext(Dispatchers.IO) {
                    val storage = TripStore(context.noBackupFilesDir, uid)
                    storage to storage.readLedger()
                }
                check(uid == auth.currentUser?.uid)
                owner = uid
                store = storage
                ride = state.get<String>("rideId")?.let { rideDao.getSessionById(it) }
                ledger = data
                trips = data.trips
                loadHandles(uid)
                refreshShared()
                syncPending()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                loadingFailed = true
            }
        }
    }

    fun dismissError() { saveFailed = false }

    fun sync() {
        owner?.let { loadHandles(it) }
        refreshShared()
        syncGroups(liveOnly = false)
    }

    private fun syncPending() {
        if (ledger.livePending.isNotEmpty()) syncGroups(liveOnly = true)
    }

    private fun syncGroups(liveOnly: Boolean) {
        val uid = owner ?: return
        if (syncing || saving || trips == null) return
        syncing = true
        viewModelScope.launch {
            try {
                check(uid == auth.currentUser?.uid)
                val updated = withContext(Dispatchers.IO) {
                    val batch = if (liveOnly) ledger.liveBatch() else ledger
                    val response = records.syncExpenses(uid, JsonParser.parseString(batch.request(liveOnly)).asJsonObject)
                    check(response.isSuccessful && auth.currentUser?.uid == uid)
                    val result = batch.merge(requireNotNull(response.body()).toString(),
                        context.getString(R.string.split_copy))
                    if (liveOnly) check(result.known.keys.all { it in batch.livePending })
                    val merged = if (liveOnly) ledger.acceptBatch(result) else result
                    requireNotNull(store).writeLedger(merged)
                    merged
                }
                ledger = updated
                trips = updated.trips
                syncMessage = when {
                    updated.dirty.isEmpty() -> R.string.split_synced
                    liveOnly -> R.string.split_local
                    else -> R.string.split_conflict
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                syncMessage = R.string.split_sync_error
            } finally {
                syncing = false
            }
        }
    }

    internal fun save(next: List<Trip>, onSaved: () -> Unit) {
        if (saving || syncing || trips == null) return
        saving = true
        viewModelScope.launch {
            try {
                check(owner == auth.currentUser?.uid)
                val updated = ledger.edit(next)
                withContext(Dispatchers.IO) { requireNotNull(store).writeLedger(updated) }
                ledger = updated
                syncMessage = R.string.split_local
                trips = next
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                saveFailed = true
                return@launch
            } finally {
                saving = false
            }
            onSaved()
            syncPending()
        }
    }
}
