# RiderVoice Offline Mesh Security Architecture & Threat Model

> Verified against commit `81d4bf0` (2026-12-02).
> **Version:** 4.0.0
> **Pinned:** `ProtocolConstantsDocSyncTest.kt` reads this file to verify PBKDF2 `120,000` iterations and `**Version:** 4.0.0`.
> **Target:** RiderVoice Offline Mesh Intercom (`com.ridervoice.mesh`)
> **Scope:** Peer-to-peer offline voice and control traffic over Wi-Fi Aware, BLE L2CAP CoC, and shared-Wi-Fi UDP port `45454`.

---

## 1. System Assets & Security Objectives

| Asset | Objective | Primary Countermeasure | Source |
|---|---|---|---|
| **Voice & Control Payloads** | Confidentiality against radio eavesdroppers | End-to-end AES-256-GCM encryption with per-source HKDF-SHA256 subkeys and deterministic 12-byte nonces | `PayloadCrypto.kt`, `MeshPacketV4.kt` |
| **Packet Integrity** | Authenticity against tampering/spoofing | 96-bit AES-GCM tag (`TAG_LEN = 12`) with 12-byte AAD binding `vtf`, `srcShort`, `epoch`, `seq` | `MeshPacketV4.kt`, `PayloadCrypto.kt` |
| **Stream Availability** | Resistance to replay, flood, and amplification | 128-bit bitmap replay window (`ReplayWindow`, 24-bit wrap), 60,000-entry dup cache, `120 pkt/s/src` budget, `DEFAULT_TTL = 5`, relay suppression | `ReplayWindow.kt`, `ForwardingEngine.kt`, `MeshConfig.kt` |
| **Pairing Credentials** | Resistance to offline brute force | 16-symbol Crockford Base32 code stretched via PBKDF2WithHmacSHA256 with `120,000` iterations | `SessionKdf.kt`, `OfflineSession.kt` |
| **Local Device Identity** | Non-clonability and backup isolation | Hardware-backed storage, `android:allowBackup="false"`, `ShortIdDirectory` collision detection, display-name sanitization | `AndroidManifest.xml`, `ShortIdDirectory.kt`, `MeshIdentityRepository.kt` |

---

## 2. Threat Model & Mitigations

### A. Passive Radio Eavesdropper (Wi-Fi Aware / BLE / Shared Wi-Fi)
- **Capability:** Captures all local RF frames and UDP port `45454` datagrams.
- **Mitigation:** All `VOICE`, `HELLO`, `BYE`, and `CONTROL` payloads are encrypted with AES-256-GCM under per-source subkeys derived from `payloadKey` (`HKDF-SHA256`, salt `"rvmesh/v4/src"`, info `srcShort(4) || epoch(4)`). Only the 17-byte routing header is cleartext.

### B. Active Packet Injector / Replay / On-Path Tampering
- **Tampering:** Modifying `vtf`, `srcShort`, `epoch`, `seq`, ciphertext, or tag fails GCM authentication and drops the frame before decoding.
- **Replay (Zero Wall-Clock Dependency):** `ReplayWindow` tracks a 128-bit bitmap per `(srcShort, epoch, type)` across 24-bit wrap-around; epochs are pinned per sender.
- **Mutable Hop Fields Residual Risk:** `ttlHop` and `prevShort` are excluded from AAD so relays can decrement TTL and rewrite `prevShort` without re-encrypting. An active on-path attacker can shorten TTL to cause early drop (availability DoS), but cannot forge or alter authenticated payloads.
- **Short-ID Collision:** `ShortIdDirectory` binds 4-byte `srcShort` to the full 16-byte UUID from authenticated `HELLO` packets and flags/drops colliding IDs.

### C. Compromised Convoy Member (Insider with Session Key)
- **Bounds Enforcement:** Oversized Opus frames (`> 120 B`, `MAX_VOICE_DATAGRAM_BYTES = 150 B`), oversized raw PCM frames (`> 700 B`), control frames (`> 400 B`), and total payloads (`> 1_200 B`) are rejected before decoding (`MeshConfig.kt`, `MeshPacketV4.kt`). Sessions cap admission at `MAX_DEVICES = 6`.
- **Accepted Residual Risk:** Because all convoy members share the symmetric group secret, an insider possessing the pairing code could forge another member's `srcShort`. Per-packet asymmetric signatures are intentionally omitted to stay within 20 ms voice latency and CPU budgets for closed motorcycle convoys.

### D. Local Physical / Backup Extraction
- `AndroidManifest.xml` enforces `android:allowBackup="false"`.
- `SecurePreferences` stores credentials in `EncryptedSharedPreferences` (AES-256-SIV keys, AES-256-GCM values) with self-healing corruption recovery.
- Display names are sanitized against control characters and zero-width characters (`MeshIdentityRepository.cleanDisplayName`).

---

## 3. Key Separation Summary

```text
16-char Crockford Base32 Pairing Code
  └─ PBKDF2WithHmacSHA256 (120,000 iterations, SessionKdf.kt)
       ├─ authKey    (session authentication material)
       └─ payloadKey (256-bit group secret)
            └─ HKDF-SHA256(salt="rvmesh/v4/src", info=srcShort || epoch)
                 └─ per-source 256-bit AES-GCM key (PayloadCrypto.kt)
```

*Note: Multi-device RF and physical range testing are tracked in [`docs/TESTING.md`](../TESTING.md) as `RUNTIME VERIFICATION REQUIRED`.*
