package com.ridervoice.diagnostics

import android.content.Context
import androidx.work.ListenableWorker
import com.google.gson.Gson
import com.ridervoice.diagnostics.data.DiagnosticsDatabase
import com.ridervoice.diagnostics.data.dao.DiagOutboxDao
import com.ridervoice.diagnostics.data.dao.DiagSessionDao
import com.ridervoice.diagnostics.data.entities.DiagOutboxEntity
import com.ridervoice.diagnostics.data.entities.DiagSessionEntity
import com.ridervoice.diagnostics.models.DiagnosticBatchPayload
import com.ridervoice.diagnostics.models.DiagnosticJoinResponse
import com.ridervoice.diagnostics.upload.DiagnosticApiService
import com.ridervoice.diagnostics.upload.DiagnosticUploadManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.Response

class DiagnosticsWp22Test {

    @Test
    fun processOutbox_404OnEnsureRunId_dropsPoisonSessionWithoutBlockingNextSession() = runBlocking {
        val context = mockk<Context>(relaxed = true)
        val outboxDao = mockk<DiagOutboxDao>(relaxed = true)
        val sessionDao = mockk<DiagSessionDao>(relaxed = true)
        val db = mockk<DiagnosticsDatabase>(relaxed = true) {
            every { outboxDao() } returns outboxDao
            every { sessionDao() } returns sessionDao
        }
        val api = mockk<DiagnosticApiService>(relaxed = true)
        val gson = Gson()

        val poisonSession = DiagSessionEntity(
            localSessionId = "sess-poison",
            convoyId = "deleted-room",
            runId = null,
            startedAt = 1_000L,
            state = "STOPPED"
        )
        val goodSession = DiagSessionEntity(
            localSessionId = "sess-good",
            convoyId = "good-room",
            runId = null,
            startedAt = 2_000L,
            state = "ACTIVE"
        )
        val validPayloadJson = gson.toJson(
            DiagnosticBatchPayload(
                selfMetrics = emptyList(),
                inboundMetrics = emptyList(),
                events = emptyList()
            )
        )
        val queue = ArrayDeque(
            listOf(
                DiagOutboxEntity(id = 1L, localSessionId = "sess-poison", seq = 1, type = "BATCH", payloadJson = validPayloadJson),
                DiagOutboxEntity(id = 2L, localSessionId = "sess-good", seq = 1, type = "BATCH", payloadJson = validPayloadJson)
            )
        )

        every { outboxDao.getPendingCountFlow() } returns MutableStateFlow(2)
        coEvery { outboxDao.deleteOld(any()) } returns 0
        coEvery { outboxDao.getNextPending() } answers { queue.firstOrNull() }
        coEvery { outboxDao.deleteForSession(any()) } answers {
            val sid = firstArg<String>()
            queue.removeAll { it.localSessionId == sid }
        }
        coEvery { outboxDao.delete(any()) } answers {
            val id = firstArg<Long>()
            queue.removeAll { it.id == id }
        }

        var goodRunId: String? = null
        coEvery { sessionDao.getSession("sess-poison") } returns poisonSession
        coEvery { sessionDao.getSession("sess-good") } answers { goodSession.copy(runId = goodRunId) }
        coEvery { sessionDao.updateRunId("sess-good", "run-good-1") } answers { goodRunId = "run-good-1" }

        coEvery { api.joinDiagnosticRun(match { it.convoyId == "deleted-room" }) } returns
            Response.error(404, """{"error":"Room not found"}""".toResponseBody("application/json".toMediaType()))
        coEvery { api.joinDiagnosticRun(match { it.convoyId == "good-room" }) } returns
            Response.success(
                DiagnosticJoinResponse(
                    runId = "run-good-1",
                    convoyId = "good-room",
                    convoyName = "Good Room",
                    testNumber = 1,
                    participantId = "p-1",
                    handle = "@rider"
                )
            )
        coEvery { api.postDiagnosticBatch(any()) } returns Response.success(mockk(relaxed = true))

        val manager = DiagnosticUploadManager(context, db, api, gson)
        val result = manager.processOutbox()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { outboxDao.deleteForSession("sess-poison") }
        coVerify(exactly = 1) { api.postDiagnosticBatch(match { it.runId == "run-good-1" }) }
        assertEquals(0, queue.size)
    }

    @Test
    fun processOutbox_corruptBatchJson_dropsPoisonRowAndContinues() = runBlocking {
        val context = mockk<Context>(relaxed = true)
        val outboxDao = mockk<DiagOutboxDao>(relaxed = true)
        val sessionDao = mockk<DiagSessionDao>(relaxed = true)
        val db = mockk<DiagnosticsDatabase>(relaxed = true) {
            every { outboxDao() } returns outboxDao
            every { sessionDao() } returns sessionDao
        }
        val api = mockk<DiagnosticApiService>(relaxed = true)
        val gson = Gson()

        val sess = DiagSessionEntity(
            localSessionId = "sess-corrupt",
            convoyId = "room-c",
            runId = "run-c",
            startedAt = 1_000L,
            state = "ACTIVE"
        )
        val queue = ArrayDeque(
            listOf(
                DiagOutboxEntity(id = 10L, localSessionId = "sess-corrupt", seq = 1, type = "BATCH", payloadJson = "{not valid json!!!")
            )
        )
        every { outboxDao.getPendingCountFlow() } returns MutableStateFlow(1)
        coEvery { outboxDao.deleteOld(any()) } returns 0
        coEvery { outboxDao.getNextPending() } answers { queue.firstOrNull() }
        coEvery { outboxDao.delete(any()) } answers {
            val id = firstArg<Long>()
            queue.removeAll { it.id == id }
        }
        coEvery { sessionDao.getSession("sess-corrupt") } returns sess

        val manager = DiagnosticUploadManager(context, db, api, gson)
        val result = manager.processOutbox()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { outboxDao.delete(10L) }
        assertEquals(0, queue.size)
    }
}
