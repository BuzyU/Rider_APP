# RiderVoice Backend API & Operations Reference

> Verified against commit `f2a169e` (2026-12-02).
> **Stack:** Node.js `>=20.0.0`, Express `^4.18.2`, Prisma `^5.14.0`, PostgreSQL (Supabase), `firebase-admin ^13.10.0`, `livekit-server-sdk ^2.8.0` (`backend/package.json`).
> *Note: `backend/README.md` sits inside a CI-frozen path (`mesh-commit-guard.sh`); this document is the authoritative, up-to-date backend specification.*

---

## 1. HTTP Route Groups (`backend/src/server.js` & `backend/src/routes/`)

All authenticated routes run `authMiddleware` (Firebase ID token verification, setting `req.user.uid`) and `userLimiter` (`120 req/min` default). Global `ipLimiter` (`1800 req/min` default) applies to all routes except `/health`, `/api/health`, `/`, `/j/*`, and `/api/app/config`. Standard JSON body cap is `100kb` (`5mb` for `/api/diagnostics/batches` and `/api/rides/sync`).

| Prefix | Method & Path | Auth | Purpose & Key Notes |
|---|---|---|---|
| Public | `GET /`, `GET /health`, `GET /api/health` | Public | Liveness, DB/schema guard health, `dataWarnings` (if duplicate index repair deferred). |
| Public | `GET /api/app/config` | Public | Returns `{ roomIdMode, minAppVersion, latestVersion, apkUrl, maintenance }`. |
| Public | `GET /j/:token` | Public | Landing page / deep-link redirect (`landingRoutes.js`). |
| Public | `POST /api/livekit/webhook` | LiveKit HMAC signature | Handles LiveKit `room_finished` / participant events (`livekitWebhook.js`). |
| `/api/tester-application`, `/api/testers` | `POST /`, `GET /health` | Public | Beta tester intake (`testerRoutes.js`). |
| `/api/users` | `POST /profile`, `GET /search`, `GET /me`, `POST /fcm-token`, `DELETE /fcm-token`, `DELETE /account` | Firebase JWT | Profile CRUD, handle search, FCM token registration/cleanup, account deletion (`userRoutes.js`). |
| `/api/friends` | `POST /request`, `POST /accept`, `DELETE /:friendId`, `GET /list/:userId`, `GET /pending` | Firebase JWT | Squad/friend requests and roster (`friendRoutes.js`). |
| `/api/invites` | `GET /stream`, `POST /invite`, `POST /:id/accept`, `POST /respond`, `GET /invites/:userId` | Firebase JWT | Real-time SSE invite stream + invite create/accept/decline/list (`inviteRoutes.js`). |
| `/api/lobby` | `POST /create`, `GET /:roomRef/status`, `POST /:roomRef/start`, `POST /join-token`, `POST /:roomRef/share-link`, `POST /join-via-token`, `POST /join-code`, `POST /join`, `POST /:roomRef/leave`, `DELETE /:roomRef/riders/:userId`, `POST /:roomRef/end`, `POST /:roomRef/transfer-host`, `PATCH/PUT /:roomRef/diagnostics`, `POST /:roomRef/offline-config`, `PATCH /:roomRef/offline-mesh` | Firebase JWT (+ `joinLimiter` on join endpoints) | Full convoy lobby lifecycle (`LOBBY → ACTIVE → ENDED`), share links, join codes, moderation, host transfer, offline mesh room config (`lobbyRoutes.js`). |
| `/api/rooms` | `POST /room/token`, `POST /token/refresh` | Firebase JWT | Mints 30-minute (`30m` / 1800 s) LiveKit JWT bound to canonical room `rv_<roomId>` (`roomRoutes.js`, `tokenService.js`). |
| `/api/rides` | `POST /sync`, `GET /history` | Firebase JWT | Syncs recorded GPS rides (`<= 5mb`) and returns rider history (`rideRoutes.js`). |
| `/api/emergency` | `POST /alert`, `POST /cancel` | Firebase JWT | Broadcasts/cancels convoy SOS emergency alerts (`emergencyRoutes.js`). |
| `/api/diagnostics` | `POST /join`, `POST /batches`, `POST /stop`, `GET /runs/:runId/export`, `GET /runs/room/:roomRef/latest`, `GET /runs/:runId/excel`, `POST /runs/:runId/finalize`, `POST /runs/room/:roomRef/finalize`, `POST /runs/:runId/close` | Firebase JWT / `DIAG_ADMIN_KEY` | Network telemetry batch upload (`<= 5mb`, `<= 200` rows/batch, idempotent on `(runId, riderId, sequenceNumber)`) and multi-rider CSV/Excel/email export (`diagnosticRoutes.js`). |

Common error responses use JSON `{ error, code }` with HTTP `400` (validation), `401`/`403` (auth/membership), `404` (not found / ended room), `409` (conflict/duplicate), `413` (payload too large), `429` (`IP_RATE_LIMIT`, `USER_RATE_LIMIT`, `JOIN_RATE_LIMIT` with `Retry-After` header), and `503` (schema guard write block in production).

---

## 2. Live Invite SSE Stream (`GET /api/invites/stream`)

```mermaid
sequenceDiagram
    participant Host as Host Phone
    participant API as Backend (Express + InviteEventHub)
    participant FCM as Firebase Cloud Messaging
    participant Rider as Invited Rider Phone

    Host->>API: POST /api/invites/invite
    API->>API: Save RideInvite in PostgreSQL
    par Foreground Instant Delivery (SSE)
        API-->>Rider: SSE event: INVITE_CREATED (id=N)\n(strict req.user.uid isolation, 25 s heartbeat)
        Rider->>Rider: InviteStreamClient → InviteEventBus → Home badge + Inbox update
    and Background / Force-Killed Delivery (Data-Only FCM)
        API->>FCM: Data-only high-priority push\n(type=RIDE_INVITE, NO notification block)
        FCM->>Rider: FcmService.onMessageReceived() ALWAYS runs
        Rider->>Rider: Update InviteEventBus + show local deep-link notification
    end
    Note over Rider: If SSE disconnects, InvitesInboxViewModel runs\nautomatic polling fallback until SSE reconnects\nwith Last-Event-ID (50-event / 10-min replay)
```

Source: `backend/src/services/inviteEventHub.js`, `backend/src/routes/inviteRoutes.js`, `backend/src/routes/lobbyRoutes.js`.

- **Authentication & Isolation:** Authenticated via Firebase JWT; subscribes strictly to `req.user.uid` (`InviteEventHub` never fans out across users).
- **Response Headers:** `Content-Type: text/event-stream; charset=utf-8`, `Cache-Control: no-cache, no-transform`, `Connection: keep-alive`, `X-Accel-Buffering: no`.
- **Keepalive & Replay:**
  - Heartbeat comment every **`25,000 ms`** (`HEARTBEAT_INTERVAL_MS = 25 * 1000`).
  - Bounded per-user ring buffer of **`50` events** / **`10 min`** (`MAX_HISTORY_PER_USER = 50`, `HISTORY_TTL_MS = 10 * 60 * 1000`, swept periodically) supporting `Last-Event-ID` resume on reconnect, with a per-user cap of **`5` concurrent SSE streams** (`MAX_CLIENTS_PER_USER = 5`, evicting oldest on overflow).
- **Event Types Emitted:** `INVITE_CREATED`, `INVITE_ACCEPTED`, `INVITE_DECLINED`, `ROOM_ENDED`.
- **Single-Instance Limitation & Scaling Note:** `InviteEventHub` stores client streams and history in Node process memory (matching the single-instance free-tier Render deployment in `render.yaml`). Scaling past 1 replica requires replacing the in-process map with Redis Pub/Sub or Supabase Realtime / Postgres `LISTEN/NOTIFY` (parked; see [`docs/KNOWN_LIMITATIONS.md`](KNOWN_LIMITATIONS.md)).

---

## 3. FCM Push Payloads (`backend/src/services/notificationService.js`)

- **Ride Invites (`sendRideInvite`):** Sent as **data-only, high-priority** Android FCM (`android: { priority: 'high' }`, **no** top-level `notification` block) so Android `FcmService.onMessageReceived()` always executes in foreground, background, and force-killed states to update `InviteEventBus` and display a localized notification with a deep-link `PendingIntent`.
  - Data fields: `type: 'RIDE_INVITE'`, `title`, `body`, `inviterHandle`, `senderCallsign`, `senderName`, `callsign`, `roomName`, `convoyName`, `roomId`, `inviteId`, `channelId: 'CHANNEL_CONVOY'`.
- **Other Events:** `CONVOY_ENDED` (`sendConvoyEnded`), `INVITE_ACCEPTED` (`sendInviteAccepted`), emergency SOS push, and automatic stale-token pruning on `messaging/registration-token-not-registered` or `messaging/invalid-registration-token`.

---

## 4. Cache Service (`backend/src/services/cacheService.js`)

- In-memory LRU-like `Map` (`maxSize = 5000`, `60_000 ms` background sweep interval).
- **TTL Units Are Strictly Milliseconds (`ttlMs`, default `60000`):** `cacheService.set(key, value, ttlMs)` computes `Date.now() + ttlMs`.
- **Historical Bug Note:** Earlier code passed seconds (e.g., `60`, `1.5`, `86400`) instead of milliseconds, causing cache entries to expire almost immediately. All 4 production call sites in `lobbyRoutes.js` and 24 test sites were fixed in commit `13d13b7`.

---

## 5. Rate Limits, Schema Guard, Sweeper & Data Reconciliation

- **Rate Limits (`backend/src/middleware/rateLimiter.js`):**
  - `ipLimiter`: `RATE_LIMIT_IP_PER_MIN` (default `1800`/min, `Retry-After: 60`).
  - `userLimiter`: `RATE_LIMIT_USER_PER_MIN` (default `120`/min, `Retry-After: 60`).
  - `joinLimiter`: blocks `${ip}:${uid}` after `10` failed join-code attempts within `10 min` (`Retry-After: 600`).
- **Schema Guard & Zero-Deletion Reconciliation (`server.js`, `schemaMigration.js`):**
  - On boot, self-healing migrations verify required tables/indexes. In `production`, missing critical schema blocks write requests (`503`).
  - Duplicate active room names (`Room_name_active_unique`) or active join codes (`Room_joinCode_active_unique`) are **never auto-deleted**; index creation is deferred and surfaced in `/api/health` under `dataWarnings`.
  - **Operator SQL to inspect & resolve duplicate active rooms/join codes:**
    ```sql
    -- Duplicate active room names
    SELECT lower("name") AS normalized_name, count(*)::int, array_agg("id")
    FROM "Room" WHERE "status" != 'ENDED' GROUP BY lower("name") HAVING count(*) > 1;

    -- Transition obsolete duplicate room to ENDED
    UPDATE "Room" SET "status" = 'ENDED', "endedAt" = NOW()
    WHERE "id" = '<stale_room_id>' AND "status" != 'ENDED';

    -- Clear duplicate joinCode on an inactive room
    UPDATE "Room" SET "joinCode" = NULL WHERE "id" = '<stale_room_id>';
    ```
- **Stale-Room & Diagnostics Sweepers (`server.js`):** Periodically expire idle lobbies (`LOBBY_IDLE_HOURS` / `LOBBY_MAX_HOURS`), abandoned active rooms (`ROOM_CEILING_HOURS` / `STANDARD_EMPTY_TIMEOUT_MINUTES`), and past-grace `DiagnosticRun` records.

---

## 6. Environment Variables & Deployment (`render.yaml`)

Names only (never commit values):
- **Core / Database / Voice / Auth:** `NODE_ENV`, `PORT`, `DATABASE_URL`, `DIRECT_URL`, `LIVEKIT_URL`, `LIVEKIT_API_KEY`, `LIVEKIT_API_SECRET`, `LIVEKIT_WEBHOOK_ENABLED`, `ALLOW_WEBHOOK_DISABLED`, `FIREBASE_SERVICE_ACCOUNT`.
- **App Config & URLs:** `APP_BASE_URL`, `API_URL`, `APK_DOWNLOAD_URL`, `MIN_APP_VERSION`, `LATEST_APP_VERSION`, `ROOM_ID_MODE`, `LEGACY_CLIENTS_ALLOWED`, `MAINTENANCE_MODE`, `SINGLE_INSTANCE`.
- **Rate Limits & Room TTLs:** `RATE_LIMIT_IP_PER_MIN`, `RATE_LIMIT_USER_PER_MIN`, `LOBBY_IDLE_HOURS`, `LOBBY_MAX_HOURS`, `ROOM_CEILING_HOURS`, `STANDARD_EMPTY_TIMEOUT_MINUTES`, `OFFLINE_BUDGET_HOURS`.
- **Diagnostics & Email:** `DIAG_ADMIN_KEY`, `DIAG_EMAIL_TO`, `DIAG_CLOSE_GRACE_SECONDS`, `DIAG_IDLE_TIMEOUT_MS`, `DIAG_RETENTION_DAYS`, `EMAIL_ENABLED`, `EMAIL_NOTIFICATIONS_ENABLED`, `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`, `SMTP_PASS`, `SMTP_FROM`, `SMTP_FROM_NAME`, `DEBUG_EMAIL`, `DEBUG_HTTP_LOGGING`, `AUTO_SCHEMA_REPAIR`.
- **Render Deployment (`render.yaml`):** Free-tier Node web service (`rootDir: backend`, `buildCommand: npm ci && npx prisma generate`, `startCommand: npx prisma migrate deploy && node scripts/preflight.js && node src/server.js`, `healthCheckPath: /api/health`, `PORT: 10000`).

---

## 7. Running Backend Tests

```bash
cd backend
npm ci
npx prisma generate
npx prisma validate
npm run lint
npm test
```

Current verified status: `eslint` `0` errors (`19` pre-existing warnings), **`188 / 188` tests passing** (`0` fail, `0` skip).
