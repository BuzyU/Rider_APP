# RiderVoice Documentation Index

> Verified against commit `81d4bf0` (2026-12-02).

## Owner-of-Truth & Maintenance Rules

1. **Single Owner per Fact:** Every architectural constant, wire format, preference key, API route, or operational runbook lives in **one** document below. Other documents link to it instead of duplicating numbers.
2. **Code Is Source of Truth:** Every numerical claim must cite its source file and symbol (e.g., `MeshConfig.kt`, `FeatureFlags.kt`, `AudioProfile.kt`). Unverified claims are marked **unverified** or omitted.
3. **Update in the Same Commit:** Whenever a commit changes behavior, constants, feature flags, settings, routes, or test floors, update the owning doc in that same commit.
4. **Locked / Pinned Files:** Never edit `docs/plan/OFFLINE_MESH_PLAN.md` (CI-locked bit-identical to `4c6aa85`), `.github/plan-test-matrix.md`, `.github/scripts/*`, or frozen `backend/README.md`.

---

## Core Documentation Set

| Document | Owner of Truth For |
|---|---|
| [`README.md`](../README.md) | Project entry point: active features, off-by-default flags, stack versions, repo layout, local setup, how to run tests. |
| [`ARCHITECTURE.md`](../ARCHITECTURE.md) | Authoritative system overview, mobile package map, route table, online/offline/switching architecture, threading, CI guardrails, Prisma summary. |
| [`docs/protocol/mesh-v2.md`](protocol/mesh-v2.md) | Offline Mesh Protocol v4 wire layout, nonce/AAD/HKDF crypto, HELLO TLVs, Opus parameters, BLE/Aware/UDP links, test vectors. *(Pinned by `ProtocolConstantsDocSyncTest`)* |
| [`docs/protocol/convoy-switching-v1.md`](protocol/convoy-switching-v1.md) | Byte-level `CONTROL(STATE)` convoy-wide voice switching protocol appendix and normative test vectors. *(Referenced by `ConvoyStateCodec.kt`)* |
| [`docs/implementation/mesh/DECISIONS.md`](implementation/mesh/DECISIONS.md) | Engineering decisions log (D-series + Iterations 1–5 & Mapbox removal), including active and superseded decisions. *(Pinned by `ProtocolConstantsDocSyncTest`)* |
| [`docs/implementation/mesh/PLAN_DEVIATIONS.md`](implementation/mesh/PLAN_DEVIATIONS.md) | Evidence-based table of every intentional deviation between shipped code and CI-locked `docs/plan/OFFLINE_MESH_PLAN.md`. |
| [`docs/SETTINGS_CONTRACT.md`](SETTINGS_CONTRACT.md) | Complete table of every preference key: type, default, readers, UI location, and logout-survival behavior. |
| [`docs/BACKEND.md`](BACKEND.md) | REST endpoints, `/api/invites/stream` SSE spec, data-only FCM payloads, LiveKit webhook, cache ms TTLs, schema guard, rate limits, diagnostics batches, reconciliation SQL, Render deployment. |
| [`docs/VOICE_AND_AUDIO.md`](VOICE_AND_AUDIO.md) | Online `AudioProfile` presets, offline Opus/jitter/FEC/PLC pipeline, VOX/spectral/howling/echo/watchdog, on-device `en`/`hi`/`mr` announcements, audio flags. |
| [`docs/NAVIGATION_AND_MAPS.md`](NAVIGATION_AND_MAPS.md) | Google Maps Compose + Places/Directions REST stack, `RouteLegStateMachine` rules & constants, offline behavior, shared vs per-rider state, API key & cost notes. |
| [`docs/OPERATIONS.md`](OPERATIONS.md) | Build variants, signing, release workflow & `versionCode` bounds, OTA updater, CI jobs, `MAPS_API_KEY` rotation runbook, Mapbox token cleanup, OEM battery guidance. |
| [`docs/TESTING.md`](TESTING.md) | Test layers, census floor (`1144`), plan matrix (`37`), simulation harnesses, consolidated real-device checklist, helmet/wind WAV recording guide. |
| [`docs/KNOWN_LIMITATIONS.md`](KNOWN_LIMITATIONS.md) | Off-by-default flags, `RUNTIME VERIFICATION REQUIRED` items, parked items with recommendations, unverified claims, platform limits. |

---

## Pinned, Locked & Archived Documents

| Path | Status & Reason |
|---|---|
| [`docs/plan/OFFLINE_MESH_PLAN.md`](plan/OFFLINE_MESH_PLAN.md) | **CI-LOCKED** — Must stay bit-identical to commit `4c6aa85` (`mesh-commit-guard.sh`). See `PLAN_DEVIATIONS.md` for current reality. |
| [`.github/plan-test-matrix.md`](../.github/plan-test-matrix.md) | **CI-LOCKED** — 37 plan-to-unit-test mappings enforced by `.github/workflows/build.yml`. |
| [`RELEASE_NOTES.md`](../RELEASE_NOTES.md) | **CI-PINNED** — Parsed by `.github/workflows/release.yml` to build GitHub Release notes. |
| [`CODE_DEPTH_STRUCTURE.md`](../CODE_DEPTH_STRUCTURE.md) | **CI/TEST-PINNED** — Scanned by `mesh-invariants.sh` and `ProtocolConstantsDocSyncTest`. Slimmed to a verified structural pointer. |
| [`docs/security/mesh-threat-model.md`](security/mesh-threat-model.md) | **TEST-PINNED** — Checked by `ProtocolConstantsDocSyncTest` (`120,000` PBKDF2, `**Version:** 4.0.0`). |
| [`docs/testing/mesh-test-plan.md`](testing/mesh-test-plan.md) | **TEST-PINNED** — Checked by `ProtocolConstantsDocSyncTest` (`**Version:** 4.0.0`). Delegates live details to `docs/TESTING.md`. |
| [`backend/README.md`](../backend/README.md) | **FROZEN-PATH PINNED** — Located under frozen `backend/` (`mesh-commit-guard.sh`); see [`docs/BACKEND.md`](BACKEND.md) for the current authoritative backend spec. |
| [`docs/archive/RiderVoice_Convoy_Wide_Voice_Switching_Engineering_Plan_v7_FINAL.md`](archive/RiderVoice_Convoy_Wide_Voice_Switching_Engineering_Plan_v7_FINAL.md) | **ARCHIVED** — Historical design specification; superseded by `ARCHITECTURE.md` and `docs/protocol/convoy-switching-v1.md`. |
| [`docs/archive/UX_COPY.md`](archive/UX_COPY.md) | **ARCHIVED** — Historical UX copy dictionary; superseded by live `res/values*/strings.xml` and `CopySlopGuardTest.kt`. |
