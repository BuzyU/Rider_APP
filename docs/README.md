# RiderVoice Documentation Index

Single source of truth for active RiderVoice documentation on `main`. Historical and superseded plans live under [`docs/archive/`](./archive/).

## Core System & Architecture
- [README.md](../README.md) — Project overview, tech stack, repository layout, and screen map.
- [ARCHITECTURE.md](../ARCHITECTURE.md) — High-level mobile, backend, audio, navigation, and live-invite architecture.
- [CODE_DEPTH_STRUCTURE.md](../CODE_DEPTH_STRUCTURE.md) — File-level code navigation guide.
- [backend/README.md](../backend/README.md) — Express + Prisma + PostgreSQL backend API setup and endpoints.

## Contracts & Operations
- [docs/SETTINGS_CONTRACT.md](./SETTINGS_CONTRACT.md) — Authoritative settings matrix (keys, defaults, consumers, logout rules, verification tests).
- [docs/UX_COPY.md](./UX_COPY.md) — UI copy guidelines and localized string conventions.
- [docs/diagnostics-payload.md](./diagnostics-payload.md) — Network diagnostics telemetry payload schema.
- [docs/OEM_BATTERY_GUIDANCE.md](./OEM_BATTERY_GUIDANCE.md) — OEM background/Doze battery optimization guidance.
- [docs/OPERATOR_DATA_RECONCILIATION_RUNBOOK.md](./OPERATOR_DATA_RECONCILIATION_RUNBOOK.md) — Production data reconciliation runbook.

## Offline Mesh Intercom & Convoy Switching
- [docs/implementation/mesh/README.md](./implementation/mesh/README.md) — Offline mesh subsystem entrypoint.
- [docs/implementation/mesh/DECISIONS.md](./implementation/mesh/DECISIONS.md) — Architecture decision records (ADRs) for codec, transport, crypto, and audio.
- [docs/implementation/mesh/PLAN_DEVIATIONS.md](./implementation/mesh/PLAN_DEVIATIONS.md) — Verified deviations from the immutable frozen `docs/plan/OFFLINE_MESH_PLAN.md`.
- [docs/implementation/mesh/state-machine.md](./implementation/mesh/state-machine.md) — Automatic online ↔ offline switching state machine.
- [docs/protocol/mesh-v2.md](./protocol/mesh-v2.md) — Wire v4 packet layout, HKDF/AES-256-GCM crypto, test vectors, and hybrid transport.
- [docs/protocol/convoy-switching-v1.md](./protocol/convoy-switching-v1.md) — Convoy-wide switching protocol v1.
- [docs/security/mesh-threat-model.md](./security/mesh-threat-model.md) — Offline mesh threat model (v4.0.0).
- [docs/testing/mesh-test-plan.md](./testing/mesh-test-plan.md) — Offline mesh verification plan (v4.0.0).
- [docs/testing/PHYSICAL_TEST_CHECKLIST.md](./testing/PHYSICAL_TEST_CHECKLIST.md) — Real-device physical convoy test checklist.
- [docs/plan/OFFLINE_MESH_PLAN.md](./plan/OFFLINE_MESH_PLAN.md) — Immutable historical master plan (CI-locked; see `PLAN_DEVIATIONS.md` for current reality).
