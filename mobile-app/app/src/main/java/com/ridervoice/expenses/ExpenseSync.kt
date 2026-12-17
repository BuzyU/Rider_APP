package com.ridervoice.expenses

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.*
import com.google.firebase.auth.FirebaseAuth
import com.google.gson.JsonParser
import com.ridervoice.R
import com.ridervoice.network.PrivateRecords
import com.ridervoice.network.privateRecords
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import retrofit2.Retrofit
import java.util.concurrent.TimeUnit

// All writers read the latest revisions under the same lock, including delayed WorkManager retries.
internal object ExpenseSync {
    private val lock = Mutex()

    suspend fun save(store: TripStore, previous: Ledger, next: List<Trip>): Ledger = lock.withLock {
        val latest = store.readLedger()
        // Never replace another screen's or a conflict resolution's changes with a stale form.
        check(latest.trips.associateBy { it.id } == previous.trips.associateBy { it.id })
        latest.edit(next).also(store::writeLedger)
    }

    suspend fun send(store: TripStore, uid: String, api: PrivateRecords, label: String,
                     liveOnly: Boolean, currentUid: () -> String?): Ledger = lock.withLock {
        check(uid == currentUid())
        var ledger = store.readLedger()
        suspend fun sync(batch: Ledger) {
            check(uid == currentUid())
            val body = JsonParser.parseString(batch.request(liveOnly)).asJsonObject
            val response = api.syncExpenses(uid, body)
            if (!response.isSuccessful) throw HttpException(response)
            check(uid == currentUid())
            val result = batch.merge(requireNotNull(response.body()).toString(), label)
            if (liveOnly) check(result.known.keys.all { it in batch.livePending })
            ledger = if (liveOnly) ledger.acceptBatch(result, batch.livePending) else result
            store.writeLedger(ledger)
        }
        if (!liveOnly) sync(ledger) else {
            // One removed friend or oversized group must not block all the other riders.
            var rejected: HttpException? = null
            for (id in ledger.livePending) {
                try {
                    sync(ledger.copy(livePending = setOf(id)).liveBatch())
                } catch (e: HttpException) {
                    if (e.code() !in listOf(400, 403, 413)) throw e
                    rejected = e
                }
            }
            rejected?.let { throw it }
        }
        ledger
    }

    fun schedule(context: Context, uid: String) {
        val work = OneTimeWorkRequestBuilder<ExpenseSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(30, TimeUnit.SECONDS)
            .setInputData(workDataOf("account" to uid))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("expense-sync-$uid", ExistingWorkPolicy.REPLACE, work)
    }
}

@HiltWorker
class ExpenseSyncWorker @AssistedInject constructor(
    @Assisted context: Context, @Assisted params: WorkerParameters, private val retrofit: Retrofit
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val uid = inputData.getString("account") ?: return@withContext Result.failure()
        val auth = FirebaseAuth.getInstance()
        if (uid != auth.currentUser?.uid) return@withContext Result.success()
        try {
            ExpenseSync.send(TripStore(applicationContext.noBackupFilesDir, uid), uid,
                retrofit.privateRecords(), applicationContext.getString(R.string.split_copy), true) {
                auth.currentUser?.uid
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is HttpException && e.code() in listOf(400, 403, 413)) Result.failure()
            else Result.retry()
        }
    }
}
