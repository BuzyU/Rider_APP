# RiderVoice Offline Mesh Protocol Specification (Protocol v4)

> Verified against commit `9da1094` (2026-12-01).
> **Version:** 4.0.0 (`MeshPacketCodec.VERSION = 4`, `0x04`)
> **Path note:** Retained at `docs/protocol/mesh-v2.md` because `ProtocolConstantsDocSyncTest.kt` pins this file path.

---

## 1. Packet v4 Wire Layout (17 Bytes Total Header + Ciphertext + 12-Byte Tag)

All multi-byte integer fields are big-endian (network byte order). Source: `MeshPacketV4.kt`, `MeshPacketCodec.kt`, `MeshConfig.kt`.

| Offset | Width | Field | Mutability | Meaning |
|---|---|---|---|---|
| `0` | `1 B` | `vtf` | Immutable (AAD) | `version(3 bits) = 4 (0x04)` \| `type(2 bits)` \| `fmt(3 bits)` |
| `1` | `1 B` | `ttlHop` | **Mutable on relay** | `ttl(4 bits)` \| `hopCount(4 bits)` |
| `2` | `4 B` | `srcShort` | Immutable (AAD) | Upper 32 bits of origin `deviceId` UUID (`msb >>> 32`) |
| `6` | `4 B` | `prevShort` | **Mutable on relay** | Upper 32 bits of transmitting hop `deviceId` UUID (excluded from AAD) |
| `10` | `4 B` | `epoch` | Immutable (AAD) | 32-bit random transport epoch (nonce/subkey isolation) |
| `14` | `3 B` | `seq` | Immutable (AAD) | 24-bit unsigned sequence counter (`mod 2^24`, wraps `0xFFFFFF → 0x000000`) |
| `17` | `N B` | `ciphertext` | Encrypted | AES-256-GCM ciphertext (`N = datagram.size - 17 - 12`) |
| `17 + N` | `12 B` | `tag` | Auth Tag | 96-bit AES-256-GCM authentication tag (`MeshPacketV4.TAG_LEN = 12`) |

### Packet Size Bounds (`MeshPacketV4.kt`, `MeshConfig.kt`)
- `HEADER_LEN = 17` (`17 (Header)` bytes)
- `TAG_LEN = 12` (`MeshConfig.GCM_TAG_BYTES = 12`)
- `MIN_PACKET_LEN = 29` bytes (`17 + 12`, e.g., empty-payload `BYE`)
- `MAX_OPUS_PAYLOAD_BYTES = 120` bytes
- `MAX_VOICE_DATAGRAM_BYTES = 150` bytes (`17 + 120 + 12 = 149 B`, capped at `150 B`)
- `MAX_VOICE_PAYLOAD_BYTES = 700` bytes (allows legacy 640 B raw PCM16 fallback)
- `MAX_CONTROL_PAYLOAD_BYTES = 400` bytes
- `MAX_PAYLOAD_BYTES = 1_200` bytes (maximum datagram `17 + 1200 + 12 = 1229 B`)

---

## 2. Packet Types, Audio Formats & Hop Rules

### Packet Type Codes (`vtf` bits `4..3`, `MeshPacketType` in `MeshPacket.kt`)

| Type | `codeV4` | `vtf` Base (`fmt=0`) | Payload |
|---|---|---|---|
| `VOICE` | `0` (`0b00`) | `0x80` (`+ fmt`) | Encoded 20 ms audio frame (`fmt = 1` PCM16 or `2` Opus) |
| `HELLO` | `1` (`0b01`) | `0x88` | `HelloPayload` (UUID, display name, graph version, neighbors, TLVs) |
| `BYE` | `2` (`0b10`) | `0x90` | 0-byte clean leave notification (`29 B` total datagram) |
| `CONTROL` | `3` (`0b11`) | `0x98` | Encrypted `ConvoyStatePayload` (see [`convoy-switching-v1.md`](convoy-switching-v1.md)) |

### Audio Format IDs (`vtf` bits `2..0`, `AudioFormatId` in `MeshPacket.kt`)
- `0` (`NONE`): Used by `HELLO`, `BYE`, `CONTROL`.
- `1` (`PCM16_16K_MONO`): Raw 16 kHz mono 16-bit PCM (`640 B` payload, `669 B` datagram; fallback for legacy peers).
- `2` (`OPUS_16K_MONO_20MS`): Opus 16 kHz mono 20 ms frame (default negotiated format; `vtf = 0x82`).

### TTL, Hop Forwarding, Replay & 24-Bit Wrap (`MeshConfig.kt`, `ForwardingEngine.kt`, `ReplayWindow.kt`)
- **TTL & Hops:** Initial `DEFAULT_TTL = 5`, `HELLO_TTL = 5`, `MAX_HOPS = 5` (reaches all `MAX_DEVICES = 6` riders across a 5-hop linear chain). Relays call `MeshPacketV4.rewriteMutableFieldsForForward()` to decrement `ttl`, increment `hopCount`, and overwrite `prevShort = selfShort` without re-encrypting.
- **Deduplication & Rate Budget:** Duplicate cache holds up to `DUP_CACHE_MAX_ENTRIES = 60_000` entries; per-source forwarding budget is `FORWARD_BUDGET_PER_SEC = 120` packets/sec (`MeshConfig.kt`). Redundant relay suppression (`SUPPRESS_REDUNDANT_RELAYS = true`) skips forwarding to neighbors that already directly hear the source or previous hop.
- **Replay Window & 24-Bit Wrap:** `ReplayWindow` tracks a 128-bit bitmap per `(srcShort, epoch, type)` (`REPLAY_WINDOW_MAX_ENTRIES = 16`) with modular 24-bit signed sequence difference across `0xFFFFFF → 0x000000` (zero wall-clock dependency).

---

## 3. Cryptographic Derivation & AEAD Construction

Source: `SessionKdf.kt`, `PayloadCrypto.kt`, `MeshPacketV4.kt`.

1. **Session Key Derivation (`SessionKdf.kt`):**
   - 16-symbol Crockford Base32 pairing code (`OfflineSession.CODE_LENGTH = 16`) is normalized and stretched via **PBKDF2WithHmacSHA256** with **`120,000` iterations** (`SessionKdf.DEFAULT_ITERATIONS = 120_000`) into a 256-bit master key, then split into distinct session keys (`payloadKey`, `authKey`).
2. **Per-Source HKDF Subkey (`PayloadCrypto.sourceKeyV4`):**
   ```text
   PRK       = HMAC-SHA256(key = "rvmesh/v4/src", msg = payloadKey)
   sourceKey = HMAC-SHA256(key = PRK, msg = srcShort(4 B BE) || epoch(4 B BE) || 0x01)[0..31]
   ```
   Cached in an LRU map (`max 16` entries).
3. **Deterministic 12-Byte GCM Nonce (`PayloadCrypto.nonceV4`):**
   ```text
   nonce(12 B) = typeCode(1 B) || seq(3 B BE) || 0x00000000(4 B) || epoch(4 B BE)
   ```
4. **12-Byte AAD (`PayloadCrypto.aadV4`):**
   ```text
   aad(12 B)   = vtf(1 B) || srcShort(4 B BE) || epoch(4 B BE) || seq(3 B BE)
   ```
   `ttlHop` and `prevShort` are intentionally excluded from AAD so intermediate relays can decrement TTL and update `prevShort` in-place while preserving end-to-end authentication of origin, sequence, epoch, type, format, and ciphertext.

---

## 4. HELLO Payload, TLVs & Format Bitmask Negotiation

Source: `HelloCodec.kt`, `MeshConfig.kt`, `OfflineMeshVoiceTransport.kt`.

| Field | Width | Description |
|---|---|---|
| `deviceId` | `16 B` | Origin full UUID (`msb \|\| lsb`, mapped to `srcShort` in `ShortIdDirectory`) |
| `nameLen` + `name` | `1 B + <= 96 B` | Sanitized UTF-8 display name |
| `graphVersion` | `4 B` | Monotonic local topology version |
| `neighborCount` + `neighborIds` | `1 B + (N * 16 B)` | Up to `MAX_NEIGHBORS_IN_HELLO = 5` direct neighbor UUIDs |
| TLV `0xA1` (optional) | `2 B + 8 B` | `[0xA1][0x08][onlineIdTag]` — 8-byte online identity correlation tag |
| TLV `0x02` (optional) | `2 B + 4 B` | `[0x02][0x04][supportedFormatsMask]` — bit `0` = PCM16 (`1`), bit `1` = Opus (`2`), `BITMASK_ALL = 3` |

- **Format Negotiation:** Nodes advertise `supportedFormats = 3` (PCM16 + Opus). If all known members advertise Opus, the transmitter sends `OPUS_16K_MONO_20MS`. Peers with unknown/missing format TLVs trigger a 4.5 s (3 × `HELLO_INTERVAL_MS = 1_500L`) legacy wait before falling back to PCM16; mid-stream format switches preserve other speakers' jitter buffers (`FeatureFlags.OFFLINE_FORMAT_SWITCH_PRESERVE_OTHER_SOURCES = true`).

---

## 5. Shipped Codec Parameters & Measured Frame Sizes

Source: `MeshConfig.kt`, `FeatureFlags.kt`, `OpusVoiceCodec.kt`, Iteration 1 JVM simulation (`OfflineVoiceSimulationTest`).

| Parameter | Shipped Value | Source / Flag |
|---|---|---|
| Sample rate / channels / frame | `16,000 Hz`, mono, `20 ms` (`320` samples) | `MeshConfig.SAMPLE_RATE`, `FRAME_MS`, `SAMPLES_PER_FRAME` |
| Target bitrate | **`20,000 bps` (20 kbps) VBR** | `MeshConfig.OPUS_BITRATE_BPS` / `FeatureFlags.OFFLINE_OPUS_BITRATE_BPS` |
| Encoder complexity | **`4`** (Concentus 1.0.2; ~2.57× lower JVM encode CPU than `c=6+DTX`) | `MeshConfig.OPUS_COMPLEXITY` / `FeatureFlags.OFFLINE_OPUS_COMPLEXITY` |
| In-band FEC | **Enabled** (`OPUS_SET_INBAND_FEC = true`) | `OpusVoiceCodec.kt` |
| Concentus internal DTX | **Disabled (`false`)** — VOX owns silence suppression | `FeatureFlags.OFFLINE_OPUS_DTX_ENABLED = false` |
| Measured silence payload (DTX=OFF, VBR) | Zero input: avg `8.8 B` (min `7`, max `40`); ambient noise: avg `49.7 B` (min `45`, max `57`) | JVM measurement (Iter 1); on-device helmet silence `unverified` |
| Typical speech datagram (20 kbps) | ~`79 B` (`17 + ~50 + 12`), bounded `<= 150 B` | `MeshConfig.MAX_VOICE_DATAGRAM_BYTES = 150` |

---

## 6. Link Layer Transports & BLE Priority Queue

RiderVoice uses a hybrid multi-transport link layer (Wi-Fi Direct is **not** used):

1. **Wi-Fi Aware (`AndroidWifiAwareLinkController.kt`, `AwareChainLinkPlanner.kt`):** Peer-to-peer NAN discovery + L2 data-path IPv6/UDP transport (`MAX_CHAIN_HOPS = 4`, `AWARE_CONNECT_TIMEOUT_MS = 12_000L`, `AWARE_ZOMBIE_GRACE_MS = 6_000L`, `AWARE_BEACON_TTL_MS = 12_000L`). Primary transport where hardware supports Aware.
2. **BLE L2CAP CoC (`AndroidBleChainLinkController.kt`, `BleChainProtocol.kt`):** Connection-oriented channel chain fallback (`BLE_AWARE_HEADSTART_GRACE_MS = 4_000L`, `BLE_CONNECT_TIMEOUT_MS = 10_000L`, `BLE_MAX_FRAME_BYTES = 1_400`, `BLE_MAX_LINKS = 2`, `BLE_MAX_LINKS_MAKE_BEFORE_BREAK = 3`).
   - **BLE Priority Queue:** Gated behind `FeatureFlags.OFFLINE_BLE_PRIORITY_QUEUE_ENABLED` (default `false`, flip after device test). When enabled, `HELLO` and `CONTROL` frames drain ahead of a bounded voice queue so peer discovery never starves under voice load.
3. **Shared-Wi-Fi / Hotspot UDP (`UdpMeshLink.kt`):** Broadcast/unicast UDP on port `45454` (`MeshConfig.MESH_PORT = 45454`) with `WifiManager.MulticastLock` when peers share a LAN/hotspot.
4. **Endpoint Failover:** Gated behind `FeatureFlags.OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED` (default `false`, flip after device test) to fail over originated voice to a secondary neighbor endpoint if primary send returns `false`.

---

## 7. Normative Hex Test Vectors (`ProtocolSpecVectorTest.kt`)

Verified by `mobile-app/app/src/test/java/com/ridervoice/mesh/audit/ProtocolSpecVectorTest.kt` (`payloadKey = 0102...20`, `devA = 11111111-1111-4111-8111-111111111111`, `epoch = 1`, `seq = 1`, `ttl = 5`, `hop = 0`):

- **VOICE (Opus 16k, 40 B payload of `0x55`, 69 B wire):**
  ```text
  8250111111111111111100000001000001fd1eab64dcd0c2490875ea8fb3ffc59284c325110d750f0cb032114907e9d5ad0328ac0db646c6937501d53308b213b05cdd5298
  ```
- **HELLO (`name = "Alice"`, `graphVersion = 1`, `neighborIds = []`, `supportedFormats = 3`):**
  ```text
  8850111111111111111100000001000001e35d3186fa192364b2f517c95ac4a6c9d2056296e12a707d1e9dc2dc588febe4aba0dfa967f9eb734974323657
  ```
- **BYE (0 B payload, 29 B wire):**
  ```text
  90501111111111111111000000010000017f49d34882e571ae898a49d6
  ```

### Statements Pinned by Automated Tests
- `ProtocolConstantsDocSyncTest.kt` reads this file directly and asserts: PBKDF2 `120,000` iterations, protocol version `4` (`0x04` / `Version: 4.0.0`), header length `17` bytes (`17 Bytes Total` / `17 (Header)`), and absence of forbidden legacy phrases.
- `ProtocolSpecVectorTest.kt` pins `MESH_PORT = 45454`, `VERSION = 4`, `HEADER_LEN = 17`, `TAG_LEN = 12`, `BYTES_PER_FRAME = 640`, `DEFAULT_ITERATIONS = 120_000`, `CODE_LENGTH = 16`, and the 3 hex vectors above.
