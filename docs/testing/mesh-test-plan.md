# RiderVoice Offline Mesh Test Plan (Pinned)

> Verified against commit `81d4bf0` (2026-12-02).
> **Version:** 4.0.0
> **Pinned:** `ProtocolConstantsDocSyncTest.kt` reads this file to verify `**Version:** 4.0.0`.
> **Authoritative Testing Reference:** For full test counts, simulation metrics, consolidated real-device checklists, and helmet/wind recording guides, see [`docs/TESTING.md`](../TESTING.md).

---

## 1. Automated Verification Summary

- **Android Unit Test Floor (`.github/test-census-floor`):** **`1144`** passing `@Test` methods (`252` test classes, `0` fail, `0` err, `0` skip).
- **Plan Verification Matrix (`.github/plan-test-matrix.md`):** All **`37 / 37`** mapped offline-mesh requirements enforced by `.github/workflows/build.yml`.
- **Key Mesh Test Suites (`mobile-app/app/src/test/java/com/ridervoice/mesh/`):**
  - **Protocol & Crypto:** `ProtocolSpecVectorTest`, `ProtocolConstantsDocSyncTest`, `PayloadCryptoTest`, `SessionKdfTest`, `AdversarialTest`, `NetworkProtocolHardeningTest`.
  - **Voice & Jitter Pipeline:** `OfflineVoiceSimulationTest`, `MeshAudioCodecTest`, `JitterBufferTest`, `JitterSequenceWrapTest`, `JitterAdaptiveTargetTest`, `JitterGapJumpTest`, `JitterReorderTest`, `VoiceBudgetSimulationTest`.
  - **Routing & Forwarding:** `MeshStage1SimulationTest`, `RelayAmplificationTest` (`SUPPRESS_REDUNDANT_RELAYS = true` cuts 6-clique copies from 18–25 down to 5), `ScheduledDeliveryScenarioTest`, `HonestStateTest`.
  - **Switching & Convoy Coordination:** `Stage3AutomaticSwitchingTest` (`3 s` failure confirmation, `4 s` recovery stability, `20 s` min dwell, `3` transitions per `120 s`), `StateMachineLifecycleTest`, `StateMachineLivenessTest`, `ConvoyVectorsAndCoordinatorTest`.
  - **Isolation & Audio Ownership:** `ImportIsolationTest`, `ArchitectureRulesTest`, `OfflineMeshGateTest`, `AudioOwnershipArbiterTest`, `AudioHandoffRobustnessTest`, `VoiceSessionCoordinatorTest`.

---

## 2. Physical & Hardware-in-the-Loop Testing Policy

- Automated tests execute exclusively inside JVM / Robolectric harnesses.
- Physical multi-device Wi-Fi Aware / BLE L2CAP, Bluetooth helmet SCO, oldest-phone CPU (`< 4 ms/frame`), and cellular blackout tests are tracked in [`docs/TESTING.md`](../TESTING.md) as **`RUNTIME VERIFICATION REQUIRED`**.
