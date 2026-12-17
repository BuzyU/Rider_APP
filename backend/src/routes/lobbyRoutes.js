/**
 * lobbyRoutes.js - Phase 1 / 1B rewrite
 *
 * All bugs fixed in this file:
 *   A1  - roomCreate:false on every token (delegated to tokenService)
 *   A2  - single issueRoomToken() for all 4 token paths
 *   A3  - /end marks DB ENDED before calling deleteRoom
 *   A4  - /create never revives stale rows; always creates fresh
 *   G1  - join-via-token blocks REMOVED riders
 *   G2  - join-via-token blocks DECLINED? No - DECLINED can self-join
 *   G3  - @@unique([roomId,inviteeId]) in schema; handled by membership service
 *   G4  - join-via-token stores actual link-creator as inviterId (createdById)
 *   G5  - /create: no more stale-room revival
 *   G6  - all membership paths check room.status != ENDED
 *   G8  - accept is atomic (no pre-remove before token call)
 *   G9  - invite errors surfaced per-rider
 *   G10 - "joined" email fires once from membershipService.notifyJoined
 *   G11 - /status only shows owner + ACCEPTED members (not PENDING/DECLINED)
 *   H1  - join-by-name removed; join code or share-link token required
 *   H2  - /create persists origin/destination/meetupPoint/estimatedDurationMin
 *   H3  - 410 returned for ENDED rooms everywhere
 *   H4  - canStart computed from real state: host + >=1 ACCEPTED or allowSolo
 *   H5  - transfer-host: newHostId validated as ACCEPTED member
 *   H6  - share tokens revoked on /end
 *   B6  - grace-close uses persisted closeAt on DB row (not in-memory setTimeout only)
 */

'use strict'

const express = require('express')
const crypto = require('crypto')
const router = express.Router()
const prisma = require('../db')
const { RoomServiceClient } = require('livekit-server-sdk')
const diagnosticService = require('../services/diagnosticService')
const emailService = require('../services/emailService')
const notificationService = require('../services/notificationService')
const cacheService = require('../services/cacheService')
const inviteEventHub = require('../services/inviteEventHub')
const { resolveRoom, markRoomEnded, generateUniqueJoinCode, isReservedName, isMember, ResolverError, invalidateRoom, lkRoomName: _lkRoomName } = require('../services/roomResolver')
const { issueRoomToken, lkRoomName } = require('../services/tokenService')
const { selfJoin, removeRider, leaveRoom, notifyJoined } = require('../services/membershipService')
const { joinLimiter, recordFailedJoinCode } = require('../middleware/rateLimiter')
const { joinWithLinkToken, joinWithCode, joinAsMember, rejoinRide, extractCleanToken } = require('../services/joinService')
const MESH_CAPABLE_STATUSES = new Set([
    'READY', 'CONFIGURING', 'CHECKING', 'PROVISIONING', 'NOT_STARTED', 'NEEDS_PERMISSION'
])

function stableSessionUuidBytes(roomId) {
    const trimmed = String(roomId || '').trim()
    if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(trimmed)) {
        return Buffer.from(trimmed.replace(/-/g, ''), 'hex')
    }
    const md5 = crypto.createHash('md5').update(Buffer.from(trimmed.normalize('NFC'), 'utf8')).digest()
    md5[6] = (md5[6] & 0x0f) | 0x30
    md5[8] = (md5[8] & 0x3f) | 0x80
    return md5
}

function isMeshCapableStatus(status) {
    return status == null || MESH_CAPABLE_STATUSES.has(status)
}

/**
 * Computes canonical 8-byte rosterHash8 hex (16 lowercase hex chars) matching
 * Android ConvoyHash.computeRosterHash(sessionId, sortedCanonicalMembers) byte-for-byte.
 */
function computeCanonicalRosterHash8(roomId, hostId, hostStatus, acceptedInvites, offlineMeshEnabled) {
    if (!roomId) return null
    const seen = new Set()
    const members = []
    const offlineOn = offlineMeshEnabled !== false
    if (hostId && String(hostId).trim()) {
        const norm = String(hostId).trim().normalize('NFC')
        if (!seen.has(norm)) {
            seen.add(norm)
            members.push({
                idBuf: Buffer.from(norm, 'utf8'),
                roleByte: (offlineOn && isMeshCapableStatus(hostStatus)) ? 0x01 : 0x02
            })
        }
    }
    for (const inv of (acceptedInvites || [])) {
        const uid = inv?.invitee?.id || inv?.inviteeId
        if (!uid || !String(uid).trim()) continue
        const norm = String(uid).trim().normalize('NFC')
        if (seen.has(norm)) continue
        seen.add(norm)
        const st = inv?.offlineConfigStatus ?? null
        members.push({
            idBuf: Buffer.from(norm, 'utf8'),
            roleByte: (offlineOn && isMeshCapableStatus(st)) ? 0x01 : 0x02
        })
    }
    if (members.length === 0) return null
    members.sort((a, b) => Buffer.compare(a.idBuf, b.idBuf))
    const sha = crypto.createHash('sha256')
    sha.update(Buffer.from([0x01]))
    sha.update(stableSessionUuidBytes(roomId))
    sha.update(Buffer.from([members.length & 0xff]))
    const lenBuf = Buffer.alloc(2)
    for (const m of members) {
        lenBuf.writeUInt16BE(m.idBuf.length, 0)
        sha.update(lenBuf)
        sha.update(m.idBuf)
        sha.update(Buffer.from([m.roleByte]))
    }
    return sha.digest().subarray(0, 8).toString('hex')
}

const { deleteLiveKitRoom } = require('../services/roomSweeper')
const healthRoute = require('./healthRoute')
const { riderCallsign } = require('../services/identity')

// --- Helpers -----------------------------------------------------------------

const CROCKFORD_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ'
function generateOfflineBackupCode() {
    const bytes = crypto.randomBytes(16)
    let code = ''
    for (let i = 0; i < 16; i++) {
        code += CROCKFORD_ALPHABET[bytes[i] % 32]
    }
    return code
}

function getLiveKitHttpUrl() {
    const raw = process.env.LIVEKIT_URL || ''
    return raw.replace('wss://', 'https://').replace('ws://', 'http://')
}

async function sendLiveKitData(lkName, payload, topic = 'rv') {
    try {
        const httpUrl = getLiveKitHttpUrl()
        if (!httpUrl || !process.env.LIVEKIT_API_KEY || !process.env.LIVEKIT_API_SECRET) return
        const svc = new RoomServiceClient(httpUrl, process.env.LIVEKIT_API_KEY, process.env.LIVEKIT_API_SECRET)
        const data = Buffer.from(JSON.stringify(payload))
        await svc.sendData(lkName, data, 0, { topic })
    } catch (err) {
        console.warn(`[LiveKit] sendData notice for ${lkName}:`, err.message)
    }
}

async function removeLiveKitParticipant(lkRoomName, userId) {
    try {
        const httpUrl = getLiveKitHttpUrl()
        if (!httpUrl || !process.env.LIVEKIT_API_KEY || !process.env.LIVEKIT_API_SECRET) return
        const svc = new RoomServiceClient(httpUrl, process.env.LIVEKIT_API_KEY, process.env.LIVEKIT_API_SECRET)
        await svc.removeParticipant(lkRoomName, userId)
    } catch (err) {
        console.warn(`[LiveKit] removeParticipant notice for ${userId}:`, err.message)
    }
}


function computeCreatePayloadHash(payload) {
    const normalized = {
        allowSolo: payload.allowSolo === true,
        convoyName: (payload.convoyName || '').trim().toLowerCase(),
        destination: payload.destination ? payload.destination.trim() : null,
        diagnosticsEnabled: payload.diagnosticsEnabled === true,
        estimatedDurationMin: payload.estimatedDurationMin ? parseInt(payload.estimatedDurationMin, 10) : null,
        meetupPoint: payload.meetupPoint ? payload.meetupPoint.trim() : null,
        origin: payload.origin ? payload.origin.trim() : null
    }
    return crypto.createHash('sha256').update(JSON.stringify(normalized)).digest('hex')
}

// In-memory fallback only when database model is unavailable in tests (bounded LRU eviction)
const MAX_IN_MEMORY_FALLBACK_REQUESTS = 500
const inMemoryFallbackRequests = new Map()

function rememberFallbackRequest(key, value) {
    if (inMemoryFallbackRequests.has(key)) {
        inMemoryFallbackRequests.delete(key)
    } else if (inMemoryFallbackRequests.size >= MAX_IN_MEMORY_FALLBACK_REQUESTS) {
        const oldestKey = inMemoryFallbackRequests.keys().next().value
        if (oldestKey !== undefined) inMemoryFallbackRequests.delete(oldestKey)
    }
    inMemoryFallbackRequests.set(key, value)
}

// --- POST /lobby/create -------------------------------------------------------

router.post('/create', async (req, res, next) => {
    const hostId = req.user.uid
    const {
        convoyName,
        diagnosticsEnabled,
        origin,
        destination,
        meetupPoint,
        estimatedDurationMin,
        allowSolo,
        clientRequestId
    } = req.body

    if (!convoyName || typeof convoyName !== 'string') {
        return res.status(400).json({ error: 'convoyName is required' })
    }

    const trimmedName = convoyName.trim()
    if (!trimmedName) {
        return res.status(400).json({ error: 'convoyName cannot be blank' })
    }

    // H1 / Phase 1.5 - block reserved names
    if (isReservedName(trimmedName)) {
        return res.status(400).json({ error: `"${trimmedName}" is a reserved convoy name` })
    }

    const payloadHash = computeCreatePayloadHash({
        convoyName,
        diagnosticsEnabled,
        origin,
        destination,
        meetupPoint,
        estimatedDurationMin,
        allowSolo
    })

    // 1. Check durable idempotency if clientRequestId is provided (V3-4)
    if (clientRequestId && typeof clientRequestId === 'string') {
        try {
            if (typeof prisma.rideCreateRequest?.findUnique === 'function') {
                const existingReq = await prisma.rideCreateRequest.findUnique({
                    where: {
                        ownerId_clientRequestId: {
                            ownerId: hostId,
                            clientRequestId
                        }
                    },
                    include: {
                        room: {
                            select: {
                                id: true,
                                name: true,
                                ownerId: true,
                                diagnosticsEnabled: true,
                                joinCode: true,
                                origin: true,
                                destination: true,
                                meetupPoint: true,
                                estimatedDurationMin: true,
                                status: true
                            }
                        }
                    }
                })

                if (existingReq) {
                    if (existingReq.payloadHash !== payloadHash) {
                        return res.status(409).json({
                            error: 'Idempotency key reused with different request payload',
                            code: 'IDEMPOTENCY_KEY_REUSED'
                        })
                    }
                    if (existingReq.room) {
                        return res.status(200).json({
                            roomId: existingReq.room.id,
                            convoyName: existingReq.room.name,
                            lkRoomName: existingReq.room.lkRoomName || `rv_${existingReq.room.id}`,
                            hostId: existingReq.room.ownerId,
                            diagnosticsEnabled: existingReq.room.diagnosticsEnabled,
                            joinCode: existingReq.room.joinCode,
                            origin: existingReq.room.origin,
                            destination: existingReq.room.destination,
                            meetupPoint: existingReq.room.meetupPoint,
                            estimatedDurationMin: existingReq.room.estimatedDurationMin
                        })
                    }
                }
            }
        } catch (err) {
            if (err.code === 'P2021' || err.code === 'P2022' || (err.message && err.message.includes('RideCreateRequest'))) {
                console.error('[LobbyCreate] Structural DB error during idempotency lookup (scoped 503, not poisoning global flag):', err.message)
                if (typeof healthRoute.scheduleRevalidation === 'function') {
                    healthRoute.scheduleRevalidation()
                }
                res.set('Retry-After', '30')
                return res.status(503).json({
                    error: 'Service Unavailable: Database schema structural validation failed or degraded',
                    code: 'SCHEMA_DEGRADED',
                    details: { error: err.message }
                })
            }
            console.warn('[LobbyCreate] Idempotency lookup notice:', err.message)
        }
    }

    try {
        const findRoomByName = async (name) => {
            let found = null
            if (typeof prisma.room.findFirst === 'function') {
                found = await prisma.room.findFirst({
                    where: {
                        name: { equals: name, mode: 'insensitive' },
                        status: { not: 'ENDED' }
                    },
                    select: { id: true, ownerId: true, name: true }
                }).catch(() => null)
            }
            if (!found && typeof prisma.room.findUnique === 'function') {
                found = await prisma.room.findUnique({ where: { name } }).catch(() => null)
            }
            return found
        }

        let finalConvoyName = trimmedName
        const existing = await findRoomByName(trimmedName)
        if (existing) {
            if (existing.ownerId && existing.ownerId !== hostId) {
                return res.status(409).json({
                    error: 'A ride with this name already exists',
                    code: 'ROOM_NAME_TAKEN'
                })
            }
            if (existing.ownerId === hostId && clientRequestId) {
                return res.status(409).json({
                    error: 'You already have an active ride with this name',
                    code: 'ROOM_NAME_TAKEN'
                })
            }
            // Suffixing only for requests without clientRequestId (legacy / backwards compatibility)
            let suffix = 2
            let candidate = `${trimmedName}-${suffix}`
            while (await findRoomByName(candidate)) {
                suffix++
                candidate = `${trimmedName}-${suffix}`
            }
            finalConvoyName = candidate
        }

        const diagBool = diagnosticsEnabled === true
        const joinCode = await generateUniqueJoinCode()
        const offlineBackupCode = generateOfflineBackupCode()
        const offlineMeshEnabled = req.body.offlineMeshEnabled !== false

        const newRoomId = crypto.randomUUID()
        // P0-A (F-01): Canonical, unique, immutable LiveKit room identity for all newly created rooms
        const initialLkRoomName = `rv_${newRoomId}`

        const roomData = {
            id: newRoomId,
            name: finalConvoyName,
            lkRoomName: initialLkRoomName,
            ownerId: hostId,
            diagnosticsEnabled: diagBool,
            joinCode,
            offlineBackupCode,
            offlineMeshEnabled,
            origin: origin ? origin.trim() : null,
            destination: destination ? destination.trim() : null,
            meetupPoint: meetupPoint ? meetupPoint.trim() : null,
            estimatedDurationMin: estimatedDurationMin ? parseInt(estimatedDurationMin, 10) : null
        }
        const roomSelect = {
            id: true,
            name: true,
            ownerId: true,
            diagnosticsEnabled: true,
            joinCode: true,
            offlineBackupCode: true,
            offlineMeshEnabled: true,
            origin: true,
            destination: true,
            meetupPoint: true,
            estimatedDurationMin: true,
            lkRoomName: true
        }

        let room
        try {
            if (clientRequestId && typeof prisma.$transaction === 'function') {
                room = await prisma.$transaction(async (tx) => {
                    const createdRoom = await tx.room.create({
                        data: roomData,
                        select: roomSelect
                    })

                    if (typeof tx.rideCreateRequest?.create === 'function') {
                        await tx.rideCreateRequest.create({
                            data: {
                                ownerId: hostId,
                                clientRequestId,
                                payloadHash,
                                roomId: createdRoom.id
                            }
                        })
                    }

                    return createdRoom
                })
            } else {
                room = await prisma.room.create({
                    data: roomData,
                    select: roomSelect
                })
            }
        } catch (dbErr) {
            if (dbErr.code === 'P2002') {
                const target = Array.isArray(dbErr.meta?.target) ? dbErr.meta.target.join(',') : (dbErr.meta?.target || '')
                if (clientRequestId && (target.includes('clientRequestId') || target.includes('ownerId'))) {
                    // Concurrent winner already inserted
                    if (typeof prisma.rideCreateRequest?.findUnique === 'function') {
                        const winnerReq = await prisma.rideCreateRequest.findUnique({
                            where: {
                                ownerId_clientRequestId: {
                                    ownerId: hostId,
                                    clientRequestId
                                }
                            },
                            include: { room: true }
                        }).catch(() => null)

                        if (winnerReq && winnerReq.payloadHash === payloadHash && winnerReq.room) {
                            return res.status(200).json({
                                roomId: winnerReq.room.id,
                                convoyName: winnerReq.room.name,
                                lkRoomName: winnerReq.room.lkRoomName || `rv_${winnerReq.room.id}`,
                                hostId: winnerReq.room.ownerId,
                                diagnosticsEnabled: winnerReq.room.diagnosticsEnabled,
                                joinCode: winnerReq.room.joinCode,
                                origin: winnerReq.room.origin,
                                destination: winnerReq.room.destination,
                                meetupPoint: winnerReq.room.meetupPoint,
                                estimatedDurationMin: winnerReq.room.estimatedDurationMin
                            })
                        } else if (winnerReq && winnerReq.payloadHash !== payloadHash) {
                            return res.status(409).json({
                                error: 'Idempotency key reused with different request payload',
                                code: 'IDEMPOTENCY_CONFLICT'
                            })
                        }
                    }
                }
                if (target.includes('name') || target.includes('lower')) {
                    return res.status(409).json({
                        error: 'A ride with this name already exists',
                        code: 'ROOM_NAME_TAKEN'
                    })
                }
            }

            if (dbErr.code === 'P2021' || dbErr.code === 'P2022' || (dbErr.message && (dbErr.message.includes('lkRoomName') || dbErr.message.includes('RideCreateRequest')))) {
                console.error('[LobbyCreate] Structural failure on this request (scoped 503, not setting global sticky flag):', dbErr.message)
                if (typeof healthRoute.scheduleRevalidation === 'function') {
                    healthRoute.scheduleRevalidation()
                }
                res.set('Retry-After', '30')
                return res.status(503).json({
                    error: 'Service Unavailable: Database schema structural validation failed or degraded',
                    code: 'SCHEMA_DEGRADED',
                    details: { error: dbErr.message }
                })
            }

            throw dbErr
        }

        if (diagBool) {
            try {
                await diagnosticService.joinDiagnosticRun(room.id, req.user)
            } catch (err) {
                console.warn('[Diagnostic Auto-Start]:', err.message)
            }
        }

        emailService.sendRoomCreatedEmailSafe({
            hostId,
            hostEmail: req.user.email,
            hostName: req.user.name,
            convoyName: room.name,
            roomId: room.id,
            createdAt: new Date()
        })

        cacheService.del('lobby_status:' + room.name)
        cacheService.del('lobby_status:' + room.id)
        const respPayload = {
            roomId: room.id,
            convoyName: room.name,
            lkRoomName: room.lkRoomName || `rv_${room.id}`,
            hostId,
            diagnosticsEnabled: room.diagnosticsEnabled,
            joinCode: room.joinCode,
            offlineBackupCode: room.offlineBackupCode || offlineBackupCode,
            offlineMeshEnabled: room.offlineMeshEnabled !== false,
            origin: room.origin,
            destination: room.destination,
            meetupPoint: room.meetupPoint,
            estimatedDurationMin: room.estimatedDurationMin
        }

        if (clientRequestId) {
            rememberFallbackRequest(`${hostId}:${clientRequestId}`, { response: respPayload, payloadHash })
        }

        res.status(201).json(respPayload)
    } catch (error) {
        next(error)
    }
})

// --- GET /lobby/:roomName/status ----------------------------------------------

router.get('/:roomRef/status', async (req, res, next) => {
    const { roomRef } = req.params
    const requesterId = req.user.uid
    const allowSolo = req.query.allowSolo === 'true' || req.query.allowSolo === true || req.body?.allowSolo === true

    try {
        // Fast pre-DB cache check: avoid running a full Room+Owner+Invites JOIN on every lobby poll
        const normalizedRef = String(roomRef || '').trim().toLowerCase()
        const mappedRoomId = cacheService.get(`lobby_ref_id:${normalizedRef}`)
        if (mappedRoomId) {
            const preCacheKey = `lobby_status:${mappedRoomId}:${requesterId}:${allowSolo ? '1' : '0'}`
            const preCached = cacheService.get(preCacheKey)
            if (preCached) {
                cacheService.set(`lobby_presence:${mappedRoomId}:${requesterId}`, Date.now(), 60_000)
                return res.json(preCached)
            }
        }

        // Resolve room and include owner and non-REMOVED invites
        const room = await resolveRoom(roomRef, {
            select: {
                startedAt: true,
                owner: {
                    select: { id: true, handle: true, displayName: true, bikeModel: true }
                },
                invites: {
                    where: { status: { in: ['PENDING', 'ACCEPTED', 'DECLINED', 'LEFT'] } },
                    select: {
                        id: true,
                        status: true,
                        source: true,
                        createdAt: true,
                        offlineConfigStatus: true,
                        offlineConfigUpdatedAt: true,
                        lastLobbyPollAt: true,
                        invitee: {
                            select: { id: true, handle: true, displayName: true, bikeModel: true }
                        }
                    }
                }
            }
        })

        // Cache ref -> roomId mapping (5 min) and check per-viewer status cache
        cacheService.set(`lobby_ref_id:${normalizedRef}`, room.id, 5 * 60 * 1000)
        const cacheKey = `lobby_status:${room.id}:${requesterId}:${allowSolo ? '1' : '0'}`
        const cached = cacheService.get(cacheKey)
        if (cached) {
            return res.json(cached)
        }

        const serverNow = new Date()
        const serverNowMs = serverNow.getTime()

        // A2: Record lobby presence for requester in memory every poll, and throttle DB write to once / 30s
        cacheService.set(`lobby_presence:${room.id}:${requesterId}`, serverNowMs, 60_000)
        const dbPollThrottleKey = `lobby_poll_db:${room.id}:${requesterId}`
        if (!cacheService.get(dbPollThrottleKey) && typeof prisma.rideInvite?.updateMany === 'function') {
            cacheService.set(dbPollThrottleKey, serverNowMs, 30_000)
            prisma.rideInvite.updateMany({
                where: { roomId: room.id, inviteeId: requesterId },
                data: { lastLobbyPollAt: serverNow }
            }).catch(() => {})
        }

        // A1: Lazy backfill offlineBackupCode if room is active/lobby and code is null
        if (!room.offlineBackupCode && room.status !== 'ENDED') {
            const backfilledCode = generateOfflineBackupCode()
            room.offlineBackupCode = backfilledCode
            if (typeof prisma.room?.updateMany === 'function') {
                prisma.room.updateMany({
                    where: { id: room.id, offlineBackupCode: null },
                    data: { offlineBackupCode: backfilledCode }
                }).catch(() => {})
            }
        }

        // Authorization: owner or ACCEPTED member only
        const isOwner = room.ownerId === requesterId
        const allInvites = Array.isArray(room.invites) ? room.invites : []
        const requesterInvite = allInvites.find(inv => inv.invitee?.id === requesterId)
        const isAccepted = requesterInvite && requesterInvite.status === 'ACCEPTED'

        if (!isOwner && !isAccepted) {
            // Check if requester was explicitly removed
            let removedInvite = null
            if (requesterInvite?.status === 'REMOVED') {
                removedInvite = requesterInvite
            } else if (typeof prisma.rideInvite?.findFirst === 'function') {
                removedInvite = await prisma.rideInvite.findFirst({
                    where: { roomId: room.id, inviteeId: requesterId, status: 'REMOVED' },
                    select: { id: true }
                }).catch(() => null)
            }
            if (removedInvite) {
                return res.status(403).json({ error: 'You were removed from this convoy by the host', code: 'REMOVED_BY_HOST' })
            }
            return res.status(403).json({ error: 'Only convoy members can view lobby status', code: 'NOT_A_MEMBER' })
        }

        // Visibility rule:
        // Owner sees every non-REMOVED invite;
        // Accepted rider sees the host plus all ACCEPTED riders, plus only their own row if not ACCEPTED.
        const visibleInvites = isOwner
            ? allInvites.filter(inv => inv.status !== 'REMOVED')
            : allInvites.filter(inv => inv.status === 'ACCEPTED' || inv.invitee?.id === requesterId)

        // Counts
        const acceptedCount = allInvites.filter(inv => inv.status === 'ACCEPTED').length
        const pendingCount = allInvites.filter(inv => inv.status === 'PENDING').length
        const declinedCount = allInvites.filter(inv => inv.status === 'DECLINED').length
        const leftCount = allInvites.filter(inv => inv.status === 'LEFT').length

        const TERMINAL_CONFIG_STATUSES = new Set(['READY', 'OPTED_OUT', 'UNAVAILABLE', 'UNAVAILABLE_DEVICE', 'FAILED', 'TIMED_OUT'])

        const formatInviteRow = (inv) => {
            const riderId = inv.invitee?.id
            const configCache = riderId ? cacheService.get(`offline_config:${room.id}:${riderId}`) : null
            const rawStatus = configCache?.status || inv.offlineConfigStatus || 'CONFIGURING'
            const updatedAtMs = configCache?.updatedAtMs || (inv.offlineConfigUpdatedAt ? new Date(inv.offlineConfigUpdatedAt).getTime() : null)
            const joinedAtMs = inv.createdAt ? new Date(inv.createdAt).getTime() : serverNowMs
            const lastActivityMs = Math.max(joinedAtMs, updatedAtMs || 0)

            const lastPresence = riderId ? cacheService.get(`lobby_presence:${room.id}:${riderId}`) : null
            const isPresent = lastPresence != null && (serverNowMs - lastPresence) <= 30000

            let effectiveConfigStatus = rawStatus
            // A3: If room-level offline backup is OFF, every rider's status is terminal OPTED_OUT
            if (room.offlineMeshEnabled === false) {
                effectiveConfigStatus = 'OPTED_OUT'
            } else if (!TERMINAL_CONFIG_STATUSES.has(rawStatus)) {
                // A2: Server now minus max(joinedAt, offlineConfigUpdatedAt) > 90s => TIMED_OUT (terminal)
                if (serverNowMs - lastActivityMs > 90000) {
                    effectiveConfigStatus = 'TIMED_OUT'
                }
            }

            return {
                inviteId: inv.id,
                status: inv.status,
                source: inv.source,
                offlineConfigStatus: effectiveConfigStatus,
                offlineConfigUpdatedAt: updatedAtMs ? new Date(updatedAtMs).toISOString() : (inv.createdAt ? new Date(inv.createdAt).toISOString() : serverNow.toISOString()),
                isPresent,
                invitee: {
                    id: inv.invitee?.id,
                    handle: inv.invitee?.handle || null,
                    displayName: inv.invitee?.displayName || null,
                    callsign: riderCallsign(inv.invitee),
                    bikeModel: inv.invitee?.bikeModel || null
                }
            }
        }

        // R16: Separate left riders from active formatted invites
        const leftRiders = visibleInvites
            .filter(inv => inv.status === 'LEFT')
            .map(formatInviteRow)

        const formattedInvites = visibleInvites
            .filter(inv => inv.status !== 'LEFT')
            .map(formatInviteRow)

        // A2 StartRideGate:
        // 1. Must be owner
        // 2. acceptedCount >= 1 || allowSolo
        // 3. For every ACCEPTED rider who has live lobby presence (isPresent === true):
        //    they must have reached a terminal state (effectiveStatus in READY, OPTED_OUT, UNAVAILABLE, TIMED_OUT).
        //    Absent riders (isPresent === false) do NOT block Start.
        const acceptedInvites = formattedInvites.filter(inv => inv.status === 'ACCEPTED' && inv.invitee?.id !== room.ownerId)
        const blockingRiders = room.offlineMeshEnabled === false ? [] : acceptedInvites.filter(inv => {
            return inv.isPresent && !TERMINAL_CONFIG_STATUSES.has(inv.offlineConfigStatus)
        })

        const canStart = isOwner && (acceptedCount >= 1 || allowSolo) && blockingRiders.length === 0
        const isRideStarted = room.status === 'ACTIVE' || Boolean(room.startedAt)

        const hostCallsign = room.owner ? riderCallsign(room.owner) : 'Host'
        const hostId = room.owner?.id || room.ownerId
        const hostConfigCache = hostId ? cacheService.get(`offline_config:${room.id}:${hostId}`) : null
        const host = {
            id: hostId,
            callsign: hostCallsign,
            handle: room.owner?.handle || null,
            displayName: room.owner?.displayName || null,
            bikeModel: room.owner?.bikeModel || null,
            offlineConfigStatus: room.offlineMeshEnabled === false
                ? 'OPTED_OUT'
                : (hostConfigCache?.status || null)
        }

        const rosterHash8 = computeCanonicalRosterHash8(
            room.id,
            host.id,
            host.offlineConfigStatus,
            formattedInvites.filter(inv => inv.status === 'ACCEPTED'),
            room.offlineMeshEnabled !== false
        )

        const payload = {
            roomId: room.id,
            convoyName: room.name,
            lkRoomName: room.lkRoomName || null,
            status: room.status,                       // new: LOBBY | ACTIVE | ENDED
            isHost: isOwner,                           // legacy name, REQUIRED by current app
            isOwner,                                   // new alias
            isRideStarted,                             // legacy name, REQUIRED by current app
            startedAt: room.startedAt ? (room.startedAt instanceof Date ? room.startedAt.toISOString() : new Date(room.startedAt).toISOString()) : null,
            serverTime: serverNow.toISOString(),       // A2: Server time
            diagnosticsEnabled: Boolean(room.diagnosticsEnabled),
            offlineMeshEnabled: room.offlineMeshEnabled !== false,
            origin: room.origin || null,
            destination: room.destination || null,
            meetupPoint: room.meetupPoint || null,
            estimatedDurationMin: room.estimatedDurationMin || null,
            host,
            invites: formattedInvites,
            leftRiders,
            leftCount,
            acceptedCount,
            pendingCount,
            declinedCount,
            blockingRidersCount: blockingRiders.length,
            canStart,
            offlineBackupCode: room.offlineBackupCode || null,
            rosterHash8,
            joinCode: isOwner ? room.joinCode : undefined
        }

        cacheService.set(cacheKey, payload, 2000)
        res.json(payload)
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/:roomName/start ----------------------------------------------

router.post('/:roomRef/start', async (req, res, next) => {
    const { roomRef } = req.params
    const user = req.user

    try {
        // R3: allow ['LOBBY', 'ACTIVE'] so start is idempotent and token failure does not lock host out
        const room = await resolveRoom(roomRef, { requireStatus: ['LOBBY', 'ACTIVE'] })

        if (room.ownerId !== user.uid) {
            return res.status(403).json({ error: 'Only the host can start the ride' })
        }

        if (room.status === 'ACTIVE') {
            // Already ACTIVE: issue fresh token and return
            const tokenResult = await issueRoomToken(user, room)
            return res.json(tokenResult)
        }

        // H4 - verify canStart: need at least one ACCEPTED member (unless allowSolo)
        const acceptedCount = await prisma.rideInvite.count({
            where: { roomId: room.id, status: 'ACCEPTED' }
        })
        const allowSolo = req.body?.allowSolo === true || req.query.allowSolo === 'true'
        if (acceptedCount < 1 && !allowSolo) {
            return res.status(400).json({
                error: 'No riders have accepted yet. Invite at least one rider or pass allowSolo=true.',
                code: 'NO_ACCEPTED_RIDERS'
            })
        }

        // A2: StartRideGate check if not allowSolo and mesh is enabled
        if (!allowSolo && room.offlineMeshEnabled !== false) {
            const serverNowMs = Date.now()
            const TERMINAL = new Set(['READY', 'OPTED_OUT', 'UNAVAILABLE', 'UNAVAILABLE_DEVICE', 'FAILED', 'TIMED_OUT'])
            const allInvites = typeof prisma.rideInvite?.findMany === 'function' ? await prisma.rideInvite.findMany({
                where: { roomId: room.id, status: 'ACCEPTED' },
                select: {
                    id: true,
                    inviteeId: true,
                    createdAt: true,
                    offlineConfigStatus: true,
                    offlineConfigUpdatedAt: true,
                    lastLobbyPollAt: true
                }
            }).catch(() => []) : []

            for (const inv of allInvites) {
                const riderId = inv.inviteeId || inv.invitee?.id
                if (!riderId || riderId === user.uid) continue

                const configCache = cacheService.get(`offline_config:${room.id}:${riderId}`)
                const rawStatus = configCache?.status || inv.offlineConfigStatus || 'CONFIGURING'
                const updatedAtMs = configCache?.updatedAtMs || (inv.offlineConfigUpdatedAt ? new Date(inv.offlineConfigUpdatedAt).getTime() : null)
                const joinedAtMs = inv.createdAt ? new Date(inv.createdAt).getTime() : serverNowMs
                const lastActivityMs = Math.max(joinedAtMs, updatedAtMs || 0)

                const lastPollMs = inv.lastLobbyPollAt ? new Date(inv.lastLobbyPollAt).getTime() : null
                const lastPresenceCache = cacheService.get(`lobby_presence:${room.id}:${riderId}`)
                const lastPresence = Math.max(lastPresenceCache || 0, lastPollMs || 0)
                const isPresent = lastPresence > 0 && (serverNowMs - lastPresence) <= 30000

                let effective = rawStatus
                if (!TERMINAL.has(rawStatus) && (serverNowMs - lastActivityMs > 90000)) {
                    effective = 'TIMED_OUT'
                }

                if (isPresent && !TERMINAL.has(effective)) {
                    return res.status(400).json({
                        error: 'Cannot start ride: riders are still configuring offline backup',
                        code: 'WAITING_ROOM_CONFIGURING',
                        blockingRiderId: riderId
                    })
                }
            }
        }

        // Transition room to ACTIVE atomically (FX-02)
        const offlineBackupCode = room.offlineBackupCode || generateOfflineBackupCode()
        const startedAt = new Date()

        const updateRes = await prisma.room.updateMany({
            where: { id: room.id, status: 'LOBBY' },
            data: { startedAt, status: 'ACTIVE', offlineBackupCode }
        })

        let activeRoom
        if ((updateRes?.count || 0) > 0) {
            activeRoom = { ...room, status: 'ACTIVE', startedAt, offlineBackupCode }
        } else {
            // Count 0: Re-read room to check status for idempotent or conflict paths
            const currentRoom = await prisma.room.findUnique({ where: { id: room.id } })
            if (!currentRoom) {
                return res.status(404).json({ error: 'Room not found', code: 'ROOM_NOT_FOUND' })
            }
            if (currentRoom.status === 'ACTIVE') {
                // Idempotent path: room transitioned concurrently
                activeRoom = currentRoom
            } else if (currentRoom.status === 'ENDED') {
                return res.status(409).json({ error: 'Ride has already ended', code: 'ROOM_ENDED' })
            } else {
                return res.status(409).json({
                    error: `Cannot start ride: room is currently ${currentRoom.status}`,
                    code: 'ROOM_STATUS_CONFLICT'
                })
            }
        }

        invalidateRoom(room.id)

        // Issue token via tokenService (A1 + A2 + F3)
        const tokenResult = await issueRoomToken(user, activeRoom)
        const acceptedForHash = typeof prisma.rideInvite?.findMany === 'function' ? await prisma.rideInvite.findMany({
            where: { roomId: room.id, status: 'ACCEPTED' },
            select: { inviteeId: true, offlineConfigStatus: true }
        }).catch(() => []) : []
        const hostConfigCache = cacheService.get(`offline_config:${room.id}:${activeRoom.ownerId}`)
        const hostStatus = activeRoom.offlineMeshEnabled === false ? 'OPTED_OUT' : (hostConfigCache?.status || null)
        const rosterHash8 = computeCanonicalRosterHash8(
            activeRoom.id,
            activeRoom.ownerId,
            hostStatus,
            acceptedForHash.map(inv => ({
                inviteeId: inv.inviteeId,
                offlineConfigStatus: cacheService.get(`offline_config:${room.id}:${inv.inviteeId}`)?.status || inv.offlineConfigStatus || null
            })),
            activeRoom.offlineMeshEnabled !== false
        )

        res.json({ ...tokenResult, rosterHash8 })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/join-token ---------------------------------------------------

router.post('/join-token', async (req, res, next) => {
    const { roomId, roomName } = req.body
    const user = req.user

    const ref = roomId || roomName
    if (!ref) return res.status(400).json({ error: 'roomId is required' })

    try {
        const room = await resolveRoom(ref)
        invalidateRoom(room.id)
        const tokenResult = await issueRoomToken(user, room)
        res.json(tokenResult)
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        if (error.status) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/:roomName/share-link -----------------------------------------

router.post('/:roomRef/share-link', async (req, res, next) => {
    const { roomRef } = req.params
    const user = req.user

    try {
        const room = await resolveRoom(roomRef)

        // Only owner or ACCEPTED members can create share links
        const isOwner = room.ownerId === user.uid
        if (!isOwner) {
            const invite = typeof prisma.rideInvite?.findUnique === 'function' ? await prisma.rideInvite.findUnique({
                where: { roomId_inviteeId: { roomId: room.id, inviteeId: user.uid } },
                select: { status: true }
            }).catch(() => null) : null
            if (!invite || invite.status !== 'ACCEPTED') {
                return res.status(403).json({ error: 'Only convoy participants can share join links' })
            }
        }

        // C8 - Cap active share links to 5 per room
        const activeLinksCount = typeof prisma.roomJoinToken?.count === 'function' ? await prisma.roomJoinToken.count({
            where: { roomId: room.id, revokedAt: null, expiresAt: { gt: new Date() } }
        }).catch(() => 0) : 0
        if (activeLinksCount >= 5) {
            return res.status(409).json({ error: 'Maximum of 5 active share links reached for this convoy', code: 'TOO_MANY_LINKS' })
        }

        let maxUses = null
        if (req.body.maxUses !== undefined && req.body.maxUses !== null) {
            maxUses = parseInt(req.body.maxUses, 10)
            if (isNaN(maxUses) || maxUses < 1 || maxUses > 50) {
                return res.status(400).json({ error: 'maxUses must be an integer between 1 and 50', code: 'INVALID_MAX_USES' })
            }
        }

                const tokenValue = crypto.randomBytes(8).toString('hex')
        const expiresAt = new Date(Date.now() + 24 * 60 * 60 * 1000)

        // R4: create join token without swallowing database error
        try {
            await prisma.roomJoinToken.create({
                data: {
                    roomId: room.id,
                    token: tokenValue,
                    expiresAt,
                    createdById: user.uid,
                    maxUses
                },
                select: { id: true }
            })
        } catch (dbErr) {
            console.error('[share-link] create token error:', dbErr.message)
            return res.status(503).json({ error: 'Failed to create share link in database', code: 'DATABASE_ERROR' })
        }

        const baseUrl = process.env.APP_BASE_URL || process.env.RENDER_EXTERNAL_URL
        if (!baseUrl) {
            console.warn('[share-link] APP_BASE_URL and RENDER_EXTERNAL_URL are unset. shareUrl omitted.')
        }
        res.json({
            token: tokenValue,
            ...(baseUrl ? { shareUrl: `${baseUrl.replace(/\/+$/, '')}/j/${tokenValue}` } : {}),
            deepLink: `ridervoice://join/${tokenValue}`,
            expiresAt: expiresAt.toISOString()
        })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/join-via-token -----------------------------------------------

router.post('/join-via-token', async (req, res, next) => {
    const rawToken = req.body.token
    if (!rawToken) return res.status(400).json({ error: 'token is required' })

    try {
        const tokenResult = await joinWithLinkToken(rawToken, req.user)
        res.json(tokenResult)
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        if (error.status) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/join-code ----------------------------------------------------

router.post('/join-code', joinLimiter, async (req, res, next) => {
    const { joinCode } = req.body
    if (!joinCode) return res.status(400).json({ error: 'joinCode is required' })

    const ip = req.ip || req.socket?.remoteAddress || 'unknown'
    const uid = req.user?.uid || 'anon'

    try {
        const tokenResult = await joinWithCode(joinCode, req.user)
        res.json(tokenResult)
    } catch (error) {
        if (error instanceof ResolverError) {
            if (error.status >= 400 && error.status < 500) {
                recordFailedJoinCode(ip)
                recordFailedJoinCode(`${ip}:${uid}`)
            }
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        if (error.status) {
            if (error.status >= 400 && error.status < 500) {
                recordFailedJoinCode(ip)
                recordFailedJoinCode(`${ip}:${uid}`)
            }
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/join ---------------------------------------------------------
// Unified join endpoint: kind = "TOKEN" | "CODE" | "MEMBER"
router.post('/join', joinLimiter, async (req, res, next) => {
    const { kind, value } = req.body || {}
    if (!kind || !value) {
        return res.status(400).json({ error: 'kind (TOKEN|CODE|MEMBER) and value are required', code: 'MISSING_FIELDS' })
    }

    const ip = req.ip || req.socket?.remoteAddress || 'unknown'
    const uid = req.user?.uid || 'anon'

    try {
        let result
        switch (kind.toUpperCase()) {
            case 'TOKEN':
                result = await joinWithLinkToken(value, req.user)
                break
            case 'CODE':
                result = await joinWithCode(value, req.user)
                break
            case 'REJOIN':
                result = await rejoinRide(value, req.user)
                break
            case 'MEMBER':
                result = await joinAsMember(value, req.user)
                break
            default:
                return res.status(400).json({ error: 'Invalid join kind. Must be TOKEN, CODE, or MEMBER', code: 'INVALID_KIND' })
        }
        res.json(result)
    } catch (error) {
        if (error instanceof ResolverError) {
            if (error.status >= 400 && error.status < 500) {
                recordFailedJoinCode(ip)
                recordFailedJoinCode(`${ip}:${uid}`)
            }
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        if (error.status) {
            if (error.status >= 400 && error.status < 500) {
                recordFailedJoinCode(ip)
                recordFailedJoinCode(`${ip}:${uid}`)
            }
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/:roomRef/leave -----------------------------------------------

router.post('/:roomRef/leave', async (req, res, next) => {
    const { roomRef } = req.params
    const user = req.user

    try {
        // R10: allowEnded: true so leaving an already ended room is idempotent
        const room = await resolveRoom(roomRef, { allowEnded: true })
        if (room.status === 'ENDED') {
            return res.json({ success: true, alreadyEnded: true, message: 'Convoy already ended' })
        }
        if (room.ownerId === user.uid) {
            return res.status(400).json({ error: 'The host cannot leave the convoy; transfer ownership or end the convoy', code: 'HOST_CANNOT_LEAVE' })
        }

        await leaveRoom({ roomId: room.id, userId: user.uid })
        await removeLiveKitParticipant(lkRoomName(room), user.uid)
        invalidateRoom(room.id)

        res.json({ success: true, message: 'Successfully left the convoy' })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        if (error.status) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- DELETE /lobby/:roomRef/riders/:userId ------------------------------------

router.delete('/:roomRef/riders/:userId', async (req, res, next) => {
    const { roomRef, userId } = req.params
    const hostId = req.user.uid

    try {
        const room = await resolveRoom(roomRef)

        const { invite } = await removeRider({
            roomId: room.id,
            userId,
            hostId,
            room
        })

        // Kick from LiveKit
        await removeLiveKitParticipant(lkRoomName(room), userId)

        // H6 - revoke all share links created by the removed user
        if (typeof prisma.roomJoinToken?.updateMany === 'function') {
            await prisma.roomJoinToken.updateMany({
                where: { roomId: room.id, createdById: userId, revokedAt: null },
                data: { revokedAt: new Date() }
            }).catch(() => { })
        }

        // WP-21: Rotate offlineBackupCode on kick so removed riders cannot derive fresh offline mesh keys
        let rotatedCode = null
        if (room.offlineBackupCode && typeof prisma.room?.update === 'function') {
            rotatedCode = generateOfflineBackupCode()
            await prisma.room.update({
                where: { id: room.id },
                data: { offlineBackupCode: rotatedCode },
                select: { id: true }
            }).catch((err) => {
                console.warn(`[lobbyRoutes] Failed to rotate offlineBackupCode after kick: ${err.message}`)
                rotatedCode = null
            })
        }

        invalidateRoom(room.id)
        res.json({ success: true, removedUserId: userId, offlineBackupCodeRotated: Boolean(rotatedCode) })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        if (error.status) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/:roomRef/end -------------------------------------------------

router.post('/:roomRef/end', async (req, res, next) => {
    const { roomRef } = req.params
    const hostId = req.user.uid

    try {
        // Allow ENDED rooms so ending an already-ended room is idempotent
        const room = await resolveRoom(roomRef, { allowEnded: true })

        if (room.ownerId !== hostId) {
            return res.status(403).json({ error: 'Only the host can end the convoy ride' })
        }

        if (room.status === 'ENDED') {
            return res.json({ alreadyEnded: true, message: 'Convoy already ended', endedAt: room.endedAt?.toISOString() })
        }

        // A3 - mark DB ENDED BEFORE calling deleteRoom in LiveKit
        const endedRoom = await markRoomEnded(room.id)
        if (endedRoom.alreadyEnded) {
            return res.json({ alreadyEnded: true, message: 'Convoy already ended', endedAt: endedRoom.endedAt?.toISOString() })
        }

        // H6 - revoke all share links
        if (typeof prisma.roomJoinToken?.updateMany === 'function') {
            await prisma.roomJoinToken.updateMany({
                where: { roomId: room.id, revokedAt: null },
                data: { revokedAt: new Date() }
            }).catch(() => { })
        }

        // Broadcast CONVOY_ENDED via LiveKit reliable data message, wait 400ms, then delete room
        await sendLiveKitData(lkRoomName(room), { type: 'CONVOY_ENDED', roomId: room.id, endedAt: endedRoom.endedAt })
        await new Promise(r => setTimeout(r, 400))
        await deleteLiveKitRoom(lkRoomName(room), room.id)

        if (typeof prisma.rideInvite?.findMany === 'function') {
            const members = await prisma.rideInvite.findMany({
                where: { roomId: room.id, status: { in: ['ACCEPTED', 'PENDING'] } },
                select: { inviteeId: true, status: true }
            }).catch(() => [])
            const acceptedRecipientIds = (members || [])
                .filter(m => m.status === 'ACCEPTED' || !m.status)
                .map(m => m.inviteeId)
                .filter(uid => uid && uid !== hostId)
            const allInvitees = (members || [])
                .map(m => m.inviteeId)
                .filter(uid => uid && uid !== hostId)
            if (acceptedRecipientIds.length > 0 && typeof notificationService.sendConvoyEnded === 'function') {
                notificationService.sendConvoyEnded(acceptedRecipientIds, room.name, room.id).catch(() => {})
            }
            for (const uid of allInvitees) {
                inviteEventHub.publish(uid, 'ROOM_ENDED', {
                    roomId: room.id,
                    roomName: room.name
                })
            }
        }

        // B6 - Diagnostics: close active run; persist closeAt on DB row
        try {
            const activeRun = typeof prisma.diagnosticRun?.findFirst === 'function' ? await prisma.diagnosticRun.findFirst({
                where: { convoyId: room.id, status: 'ACTIVE' },
                include: { participants: { select: { stoppedAt: true } } }
            }).catch(() => null) : null

            if (activeRun) {
                const allStopped = activeRun.participants?.length > 0 &&
                    activeRun.participants.every(p => p.stoppedAt != null)

                if (allStopped) {
                    diagnosticService.closeAndExportRun(activeRun.id).catch(err => {
                        console.error(`[Diagnostic] Error exporting run ${activeRun.id}:`, err)
                    })
                } else {
                    const graceSec = parseInt(process.env.DIAG_CLOSE_GRACE_SECONDS || '90', 10)
                    const closeAt = new Date(Date.now() + graceSec * 1000)

                    if (typeof prisma.diagnosticRun?.update === 'function') {
                        await prisma.diagnosticRun.update({
                            where: { id: activeRun.id },
                            data: { closeAt }
                        }).catch(() => { })
                    }

                    setTimeout(() => {
                        diagnosticService.closeAndExportRun(activeRun.id, { forceClose: true }).catch(err => {
                            console.error(`[Diagnostic Grace Close] Error closing run ${activeRun.id}:`, err)
                        })
                    }, graceSec * 1000).unref()
                }
            }
        } catch (diagErr) {
            console.warn('[Diagnostic] Could not check active run on ride end:', diagErr.message)
        }

        emailService.sendRoomClosedEmailSafe({
            roomName: room.name,
            hostId,
            hostEmail: req.user.email,
            hostName: req.user.name,
            closedAt: endedRoom.endedAt
        })

        invalidateRoom(room.id)
        res.json({ success: true, message: 'Convoy ended', endedAt: endedRoom.endedAt?.toISOString() })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- POST /lobby/:roomRef/transfer-host ---------------------------------------

router.post('/:roomRef/transfer-host', async (req, res, next) => {
    const { roomRef } = req.params
    const hostId = req.user.uid
    const { newHostId } = req.body

    if (!newHostId) return res.status(400).json({ error: 'newHostId is required' })

    try {
        const room = await resolveRoom(roomRef)

        if (room.ownerId !== hostId) {
            return res.status(403).json({ error: 'Only the current host can transfer convoy ownership' })
        }

        // H5 - validate newHostId is an ACCEPTED member
        const newHostInvite = await prisma.rideInvite.findUnique({
            where: { roomId_inviteeId: { roomId: room.id, inviteeId: newHostId } },
            select: { status: true }
        })
        if (!newHostInvite || newHostInvite.status !== 'ACCEPTED') {
            return res.status(400).json({
                error: 'The new host must be an accepted member of the convoy',
                code: 'NEW_HOST_NOT_MEMBER'
            })
        }

        // WP-21: Wrap ownership transfer atomically in prisma.$transaction and remove new host's
        // ACCEPTED invite so acceptedCount does not double-count the new host.
        const runTransfer = async (tx) => {
            await tx.rideInvite.upsert({
                where: { roomId_inviteeId: { roomId: room.id, inviteeId: hostId } },
                create: {
                    roomId: room.id,
                    inviterId: newHostId,
                    inviteeId: hostId,
                    status: 'ACCEPTED',
                    source: 'HOST_INVITE'
                },
                update: { status: 'ACCEPTED', updatedAt: new Date() }
            })

            if (typeof tx.rideInvite?.deleteMany === 'function') {
                await tx.rideInvite.deleteMany({
                    where: { roomId: room.id, inviteeId: newHostId }
                })
            }

            await tx.room.update({
                where: { id: room.id },
                data: { ownerId: newHostId },
                select: { id: true }
            })

            // H6 - revoke share links created by old host
            if (typeof tx.roomJoinToken?.updateMany === 'function') {
                await tx.roomJoinToken.updateMany({
                    where: { roomId: room.id, createdById: hostId, revokedAt: null },
                    data: { revokedAt: new Date() }
                })
            }
        }

        if (typeof prisma.$transaction === 'function') {
            await prisma.$transaction(runTransfer)
        } else {
            await runTransfer(prisma)
        }
        invalidateRoom(room.id)

        // R12: Send HOST_TRANSFERRED event to LiveKit room data channel
        const newHostUser = await prisma.user.findUnique({
            where: { id: newHostId },
            select: { displayName: true, handle: true }
        }).catch(() => null)
        const newHostCallsign = riderCallsign(newHostUser || { id: newHostId })

        await sendLiveKitData(lkRoomName(room), {
            type: 'HOST_TRANSFERRED',
            roomId: room.id,
            newHostId,
            newHostCallsign
        }).catch(err => console.warn('[transfer-host] LiveKit broadcast warning:', err.message))

        cacheService.del('lobby_status:' + room.name);
        cacheService.del('lobby_status:' + room.id);
        res.json({ success: true, newHostId, newHostCallsign, previousHostId: hostId })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

// --- PATCH /lobby/:roomRef/diagnostics ----------------------------------------

async function updateDiagnosticsHandler(req, res, next) {
    const { roomRef } = req.params
    const user = req.user
    const { diagnosticsEnabled } = req.body

    if (diagnosticsEnabled === undefined) {
        return res.status(400).json({ error: 'diagnosticsEnabled is required' })
    }

    try {
        const room = await resolveRoom(roomRef)

        if (room.ownerId !== user.uid) {
            return res.status(403).json({ error: 'Only the host can modify diagnostics settings' })
        }

        if (room.status !== 'LOBBY' || room.startedAt) {
            return res.status(400).json({ error: 'Cannot change diagnostics setting after ride has started' })
        }

        const updated = await prisma.room.update({
            where: { id: room.id },
            data: { diagnosticsEnabled: Boolean(diagnosticsEnabled) },
            select: { diagnosticsEnabled: true }
        })

        invalidateRoom(room.id)
        res.json({ success: true, diagnosticsEnabled: updated.diagnosticsEnabled })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
}

router.patch('/:roomRef/diagnostics', updateDiagnosticsHandler)
router.put('/:roomRef/diagnostics', updateDiagnosticsHandler)

// --- POST /lobby/:roomRef/offline-config --------------------------------------
// A2: Rider reports their offline backup readiness in waiting room
router.post('/:roomRef/offline-config', async (req, res, next) => {
    const { roomRef } = req.params
    const user = req.user
    const { status } = req.body || {}

    const validStatuses = [
        'CONFIGURING', 'CHECKING', 'NEEDS_PERMISSION', 'PROVISIONING', 'NOT_STARTED',
        'READY', 'OPTED_OUT', 'UNAVAILABLE', 'UNAVAILABLE_DEVICE', 'FAILED', 'TIMED_OUT'
    ]
    if (!status || !validStatuses.includes(status)) {
        return res.status(400).json({
            error: `status must be one of: ${validStatuses.join(', ')}`,
            code: 'INVALID_STATUS'
        })
    }

    try {
        const room = await resolveRoom(roomRef)
        const authorized = room.ownerId === user.uid || await isMember(room.id, user.uid)
        if (!authorized) {
            return res.status(403).json({
                error: 'Only convoy members can report offline configuration status',
                code: 'NOT_A_MEMBER'
            })
        }
        const now = new Date()

        // Refresh presence (60s TTL in ms)
        cacheService.set(`lobby_presence:${room.id}:${user.uid}`, now.getTime(), 60_000)

        // Store config state (24h TTL in ms)
        const configData = {
            status,
            updatedAt: now.toISOString(),
            updatedAtMs: now.getTime()
        }
        cacheService.set(`offline_config:${room.id}:${user.uid}`, configData, 24 * 3600 * 1000)

        if (typeof prisma.rideInvite?.updateMany === 'function') {
            await prisma.rideInvite.updateMany({
                where: { roomId: room.id, inviteeId: user.uid },
                data: {
                    offlineConfigStatus: status,
                    offlineConfigUpdatedAt: now,
                    lastLobbyPollAt: now
                }
            }).catch(() => {})
        }

        invalidateRoom(room.id)
        cacheService.del(`lobby_status:${room.name}`)
        cacheService.del(`lobby_status:${room.id}`)

        res.json({
            success: true,
            status,
            offlineConfigUpdatedAt: now.toISOString(),
            serverTime: now.toISOString()
        })
    } catch (err) {
        if (err instanceof ResolverError) {
            return res.status(err.status).json({ error: err.message, code: err.code })
        }
        next(err)
    }
})

// --- PATCH /lobby/:roomRef/offline-mesh ---------------------------------------
// A3: Host toggles room-level offline backup switch
router.patch('/:roomRef/offline-mesh', async (req, res, next) => {
    const { roomRef } = req.params
    const user = req.user
    const { enabled } = req.body || {}

    if (enabled === undefined) {
        return res.status(400).json({ error: 'enabled is required', code: 'MISSING_FIELD' })
    }

    try {
        const room = await resolveRoom(roomRef)
        if (room.ownerId !== user.uid) {
            return res.status(403).json({ error: 'Only the host can modify offline backup settings' })
        }
        if (room.status !== 'LOBBY' || room.startedAt) {
            return res.status(400).json({ error: 'Cannot change offline backup setting after ride has started' })
        }

        const boolVal = Boolean(enabled)
        if (typeof prisma.room?.update === 'function') {
            await prisma.room.update({
                where: { id: room.id },
                data: { offlineMeshEnabled: boolVal }
            }).catch(() => {})
        }

        invalidateRoom(room.id)
        cacheService.del(`lobby_status:${room.name}`)
        cacheService.del(`lobby_status:${room.id}`)

        res.json({ success: true, offlineMeshEnabled: boolVal })
    } catch (err) {
        if (err instanceof ResolverError) {
            return res.status(err.status).json({ error: err.message, code: err.code })
        }
        next(err)
    }
})

router.computeCanonicalRosterHash8 = computeCanonicalRosterHash8

module.exports = router
