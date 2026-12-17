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
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ExpensesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val squad: SquadRepository,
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

    val displayName get() = auth.currentUser?.displayName.orEmpty()
    val suggestions get() = squad.snapshot.value.takeIf { it.userId == owner }?.friends
        ?.map { it.displayName?.takeIf(String::isNotBlank) ?: it.handle }.orEmpty()

    init { load() }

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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                loadingFailed = true
            }
        }
    }

    fun dismissError() { saveFailed = false }

    fun sync() {
        val uid = owner ?: return
        if (syncing || saving || trips == null) return
        syncing = true
        viewModelScope.launch {
            try {
                check(uid == auth.currentUser?.uid)
                val updated = withContext(Dispatchers.IO) {
                    val response = records.syncExpenses(uid, JsonParser.parseString(ledger.request()).asJsonObject)
                    check(response.isSuccessful && auth.currentUser?.uid == uid)
                    val merged = ledger.merge(requireNotNull(response.body()).toString(),
                        context.getString(R.string.split_copy))
                    requireNotNull(store).writeLedger(merged)
                    merged
                }
                ledger = updated
                trips = updated.trips
                syncMessage = if (updated.dirty.isEmpty()) R.string.split_synced else R.string.split_conflict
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
        }
    }
}
