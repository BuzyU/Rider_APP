package com.ridervoice.mesh.audit

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.ridervoice.mesh.FeatureFlags
import com.ridervoice.state.ActiveRideRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WP-30: Verifies documentation stays synced with code truth (token TTL, FeatureFlags, VOX guards)
 * and that R8/ProGuard keep rules and @SerializedName annotations protect PersistedConvoyMember.
 */
class DocSyncAndProguardWp30Test {

    private fun findRepoRoot(): File {
        val candidates = listOf(File("../../"), File("../"), File("."))
        return candidates.map { it.canonicalFile }
            .firstOrNull { File(it, "docs").isDirectory && File(it, "README.md").isFile }
            ?: throw IllegalStateException("Could not locate repository root")
    }

    @Test
    fun tokenTtlDocs_match30MinuteTokenServiceTruth() {
        val root = findRepoRoot()
        val tokenService = File(root, "backend/src/services/tokenService.js").readText()
        assertTrue("tokenService.js must mint 30m TTL", tokenService.contains("LIVEKIT_TOKEN_TTL = '30m'"))
        assertFalse("tokenService.js header comment must not claim 2 hours", tokenService.contains("Token TTL: 2 hours"))

        val backendDoc = File(root, "docs/BACKEND.md").readText()
        assertTrue("docs/BACKEND.md must document 30-minute TTL", backendDoc.contains("30-minute") || backendDoc.contains("30m"))
        assertFalse("docs/BACKEND.md must not claim stale 2-hour TTL", backendDoc.contains("2-hour LiveKit JWT"))

        val backendReadme = File(root, "backend/README.md").readText()
        assertTrue("backend/README.md must document 30m TTL", backendReadme.contains("30 minutes") && backendReadme.contains("30m"))
        assertFalse("backend/README.md must not claim 2 hours (7200 seconds)", backendReadme.contains("7200 seconds"))

        val archDoc = File(root, "ARCHITECTURE.md").readText()
        assertFalse("ARCHITECTURE.md must not claim stale 2-hour AccessToken", archDoc.contains("2-hour LiveKit"))
    }

    @Test
    fun featureFlagDocs_matchHowlingAutoMuteDefaultFalse() {
        assertFalse(
            "VOX_HOWLING_AUTO_MUTE_ENABLED must remain false by default pending hardware calibration",
            FeatureFlags.VOX_HOWLING_AUTO_MUTE_ENABLED
        )
        val root = findRepoRoot()
        val decisionsDoc = File(root, "docs/implementation/mesh/DECISIONS.md").readText()
        assertFalse(
            "DECISIONS.md must not falsely claim VOX_HOWLING_AUTO_MUTE_ENABLED = true",
            decisionsDoc.contains("VOX_HOWLING_AUTO_MUTE_ENABLED = true")
        )
        assertTrue(
            "DECISIONS.md must document VOX_HOWLING_AUTO_MUTE_ENABLED = false",
            decisionsDoc.contains("VOX_HOWLING_AUTO_MUTE_ENABLED = false")
        )
    }

    @Test
    fun persistedConvoyMember_usesExplicitSerializedNames_andIsKeptInProguard() {
        val member = ActiveRideRepository.PersistedConvoyMember(id = "rider-42", role = "MESH_PARTICIPANT")
        val json = Gson().toJson(member)
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals(setOf("id", "role"), obj.keySet())
        assertEquals("rider-42", obj.get("id").asString)
        assertEquals("MESH_PARTICIPANT", obj.get("role").asString)

        val roundTrip = Gson().fromJson(json, ActiveRideRepository.PersistedConvoyMember::class.java)
        assertEquals(member, roundTrip)

        val root = findRepoRoot()
        val proguard = File(root, "mobile-app/app/proguard-rules.pro").readText()
        assertTrue(
            "proguard-rules.pro must explicitly keep ActiveRideRepository\$PersistedConvoyMember",
            proguard.contains("ActiveRideRepository\$PersistedConvoyMember")
        )
    }
}
