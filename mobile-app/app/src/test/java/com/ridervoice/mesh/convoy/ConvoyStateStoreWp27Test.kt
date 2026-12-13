package com.ridervoice.mesh.convoy

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class ConvoyStateStoreWp27Test {

    @Test
    fun encryptedPrefsConvoyBackend_failsClosedOnKeystoreWipe() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = EncryptedPrefsConvoyBackend(context) {
            throw GeneralSecurityException("KeyStore wiped")
        }
        assertTrue(backend.isUnavailable)

        val store = EncryptedConvoyStateStore(backend, nowMs = { 10_000L })
        val sid = UUID.randomUUID()
        val loaded = store.load(sid)
        assertNotNull("Unavailable backend must fail closed with PersistedConvoyState", loaded)
        assertTrue("generationUnknown must be true when KeyStore is unavailable", loaded!!.generationUnknown)
        assertFalse(store.saveGenerationHighWaterWriteAhead(sid, 4L))
    }

    @Test
    fun saveSnapshot_writesMembershipAndStateAtomicallyInSingleBatchCall() {
        var batchCalls = 0
        var lastKeys = emptySet<String>()
        val backing = mutableMapOf<String, String>()
        val backend = object : ConvoyKeyValueBackend {
            override fun getString(key: String): String? = backing[key]
            override fun putStringSync(key: String, value: String): Boolean {
                backing[key] = value
                return true
            }
            override fun putStringsSync(entries: Map<String, String>): Boolean {
                batchCalls++
                lastKeys = entries.keys.toSet()
                backing.putAll(entries)
                return true
            }
            override fun removeSync(key: String): Boolean {
                backing.remove(key)
                return true
            }
            override fun clearSync(): Boolean {
                backing.clear()
                return true
            }
        }

        val sid = UUID.randomUUID()
        val membership = ConvoyMembershipSnapshot.create(
            sessionId = sid,
            rawMembers = listOf(
                ConvoyMember("host-1", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("rider-2", MemberRole.NON_MESH_PARTICIPANT)
            ),
            localRevision = 1L
        )
        val snapshot = PersistedConvoyState(
            sessionId = sid,
            membership = membership,
            acceptedDecision = null,
            generationHighWater = 7L,
            generationUnknown = false,
            transitionTimestampsMs = listOf(1000L, 2000L),
            expiresAtMs = 999_999L,
            lastLocalExecutionState = LocalTransportState.ONLINE_ACTIVE
        )

        val store = EncryptedConvoyStateStore(backend, nowMs = { 5_000L })
        assertTrue(store.saveSnapshot(snapshot))
        assertEquals("saveSnapshot must use a single atomic putStringsSync commit", 1, batchCalls)
        assertEquals(2, lastKeys.size)

        val reloaded = store.load(sid)
        assertNotNull(reloaded)
        assertEquals(7L, reloaded!!.generationHighWater)
        assertEquals(2, reloaded.membership?.members?.size)
        assertFalse(reloaded.generationUnknown)
    }
}
