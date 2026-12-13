'use strict'

const { describe, it, before, after } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')
const { execSync } = require('child_process')
const express = require('express')
const EmbeddedPostgresPkg = require('embedded-postgres')
const EmbeddedPostgres = EmbeddedPostgresPkg.default || EmbeddedPostgresPkg

describe('WP-21: Lobby offlineMeshEnabled, PENDING SELF_JOIN, transfer-host, kick rotation & roomSweeper', { timeout: 120000 }, () => {
    const testPort = 5444
    const testDataDir = path.join(__dirname, '../.pg_data_wp21_lobby_test')
    const dbUrl = `postgresql://postgres:password@localhost:${testPort}/ridervoice_wp21`
    let pg
    let prisma
    let server
    let baseUrl
    let cacheService
    let roomSweeper
    let membershipService
    let joinService
    let currentUser = { uid: 'host_21', name: 'Host 21', email: 'host21@test.com' }

    before(async () => {
        if (fs.existsSync(testDataDir)) {
            try { fs.rmSync(testDataDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }) } catch (_) {}
        }
        pg = new EmbeddedPostgres({
            databaseDir: testDataDir,
            user: 'postgres',
            password: 'password',
            port: testPort,
            persistent: false
        })
        await pg.initialise()
        await pg.start()
        await pg.createDatabase('ridervoice_wp21')

        process.env.DATABASE_URL = dbUrl
        process.env.DIRECT_URL = dbUrl
        process.env.NODE_ENV = 'test'
        process.env.LIVEKIT_API_KEY = 'test_livekit_key'
        process.env.LIVEKIT_API_SECRET = 'test_livekit_secret_1234567890123456'
        process.env.LIVEKIT_URL = ''

        execSync('npx prisma db push --skip-generate --accept-data-loss', {
            cwd: path.join(__dirname, '..'),
            env: { ...process.env, DATABASE_URL: dbUrl, DIRECT_URL: dbUrl },
            stdio: 'pipe'
        })

        for (const mod of [
            '../src/db',
            '../src/services/cacheService',
            '../src/services/roomResolver',
            '../src/services/membershipService',
            '../src/services/joinService',
            '../src/services/roomSweeper',
            '../src/routes/lobbyRoutes'
        ]) {
            delete require.cache[require.resolve(mod)]
        }

        prisma = require('../src/db')
        cacheService = require('../src/services/cacheService')
        roomSweeper = require('../src/services/roomSweeper')
        membershipService = require('../src/services/membershipService')
        joinService = require('../src/services/joinService')
        const lobbyRoutes = require('../src/routes/lobbyRoutes')

        await prisma.user.createMany({
            data: [
                { id: 'host_21', email: 'host21@test.com', handle: 'host21', displayName: 'Host 21' },
                { id: 'rider_a', email: 'ridera@test.com', handle: 'ridera', displayName: 'Rider A' },
                { id: 'rider_b', email: 'riderb@test.com', handle: 'riderb', displayName: 'Rider B' },
                { id: 'rider_declined', email: 'declined@test.com', handle: 'riderdec', displayName: 'Declined' },
                { id: 'rider_uninvited', email: 'uninv@test.com', handle: 'rideruninv', displayName: 'Uninvited' }
            ]
        })

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = currentUser
            next()
        })
        app.use('/api/lobby', lobbyRoutes)

        server = app.listen(0)
        await new Promise(resolve => server.once('listening', resolve))
        baseUrl = `http://127.0.0.1:${server.address().port}`
    })

    after(async () => {
        if (server) await new Promise(resolve => server.close(resolve))
        if (prisma) await prisma.$disconnect().catch(() => {})
        if (pg) await pg.stop().catch(() => {})
        if (process.platform === 'win32') {
            try { execSync('taskkill /F /IM postgres.exe /T', { stdio: 'ignore' }) } catch (_) {}
        }
        if (fs.existsSync(testDataDir)) {
            try { fs.rmSync(testDataDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }) } catch (_) {}
        }
    })

    it('PATCH /offline-mesh { enabled: false } reflects false in /status and does not block /start', async () => {
        currentUser = { uid: 'host_21', name: 'Host 21', email: 'host21@test.com' }
        const createRes = await fetch(`${baseUrl}/api/lobby/create`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ convoyName: 'WP21-MeshToggle' })
        })
        assert.strictEqual(createRes.status, 201)
        const created = await createRes.json()

        await prisma.rideInvite.create({
            data: {
                roomId: created.roomId,
                inviterId: 'host_21',
                inviteeId: 'rider_a',
                status: 'ACCEPTED',
                offlineConfigStatus: 'CONFIGURING',
                lastLobbyPollAt: new Date()
            }
        })

        // Disable offline mesh as host
        const patchRes = await fetch(`${baseUrl}/api/lobby/${created.roomId}/offline-mesh`, {
            method: 'PATCH',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled: false })
        })
        assert.strictEqual(patchRes.status, 200)
        cacheService.clear()

        // /status must reflect offlineMeshEnabled === false
        const statusRes = await fetch(`${baseUrl}/api/lobby/${created.roomId}/status`)
        assert.strictEqual(statusRes.status, 200)
        const statusJson = await statusRes.json()
        assert.strictEqual(statusJson.offlineMeshEnabled, false)

        // /start must NOT be blocked by WAITING_ROOM_CONFIGURING when offlineMeshEnabled === false
        const startRes = await fetch(`${baseUrl}/api/lobby/${created.roomId}/start`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({})
        })
        assert.strictEqual(startRes.status, 200, 'Start must succeed when host disabled offlineMeshEnabled')
    })

    it('PENDING invitee succeeds on SELF_JOIN via join code', async () => {
        currentUser = { uid: 'host_21', name: 'Host 21', email: 'host21@test.com' }
        const createRes = await fetch(`${baseUrl}/api/lobby/create`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ convoyName: 'WP21-PendingJoin' })
        })
        const created = await createRes.json()

        await prisma.rideInvite.create({
            data: {
                roomId: created.roomId,
                inviterId: 'host_21',
                inviteeId: 'rider_b',
                status: 'PENDING',
                source: 'HOST_INVITE'
            }
        })

        const result = await joinService.joinWithCode(
            created.joinCode,
            { uid: 'rider_b', name: 'Rider B', email: 'riderb@test.com' }
        )
        assert.strictEqual(result.roomId, created.roomId)

        const inv = await prisma.rideInvite.findUnique({
            where: { roomId_inviteeId: { roomId: created.roomId, inviteeId: 'rider_b' } }
        })
        assert.strictEqual(inv.status, 'ACCEPTED')
    })

    it('transfer-host atomically transfers ownership without double-counting acceptedCount', async () => {
        currentUser = { uid: 'host_21', name: 'Host 21', email: 'host21@test.com' }
        const createRes = await fetch(`${baseUrl}/api/lobby/create`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ convoyName: 'WP21-TransferHost' })
        })
        const created = await createRes.json()

        await prisma.rideInvite.create({
            data: {
                roomId: created.roomId,
                inviterId: 'host_21',
                inviteeId: 'rider_a',
                status: 'ACCEPTED'
            }
        })

        const xferRes = await fetch(`${baseUrl}/api/lobby/${created.roomId}/transfer-host`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ newHostId: 'rider_a' })
        })
        assert.strictEqual(xferRes.status, 200)

        const updatedRoom = await prisma.room.findUnique({ where: { id: created.roomId } })
        assert.strictEqual(updatedRoom.ownerId, 'rider_a')

        const acceptedInvites = await prisma.rideInvite.findMany({
            where: { roomId: created.roomId, status: 'ACCEPTED' }
        })
        assert.strictEqual(acceptedInvites.length, 1, 'Only old host should hold ACCEPTED invite; new host invite must be removed')
        assert.strictEqual(acceptedInvites[0].inviteeId, 'host_21')
    })

    it('kicking a rider rotates offlineBackupCode and removeRider works on uninvited/DECLINED', async () => {
        currentUser = { uid: 'host_21', name: 'Host 21', email: 'host21@test.com' }
        const createRes = await fetch(`${baseUrl}/api/lobby/create`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ convoyName: 'WP21-KickRotate' })
        })
        const created = await createRes.json()
        const oldCode = created.offlineBackupCode
        assert.ok(oldCode)

        await prisma.rideInvite.createMany({
            data: [
                { roomId: created.roomId, inviterId: 'host_21', inviteeId: 'rider_a', status: 'ACCEPTED' },
                { roomId: created.roomId, inviterId: 'host_21', inviteeId: 'rider_declined', status: 'DECLINED' }
            ]
        })

        const kickRes = await fetch(`${baseUrl}/api/lobby/${created.roomId}/riders/rider_a`, {
            method: 'DELETE'
        })
        assert.strictEqual(kickRes.status, 200)
        const roomAfterKick = await prisma.room.findUnique({ where: { id: created.roomId } })
        assert.notStrictEqual(roomAfterKick.offlineBackupCode, oldCode, 'offlineBackupCode must rotate on kick')

        // removeRider must allow removing DECLINED and uninvited riders
        await membershipService.removeRider({
            roomId: created.roomId,
            userId: 'rider_declined',
            hostId: 'host_21',
            room: roomAfterKick
        })
        await membershipService.removeRider({
            roomId: created.roomId,
            userId: 'rider_uninvited',
            hostId: 'host_21',
            room: roomAfterKick
        })
        const removedRows = await prisma.rideInvite.findMany({
            where: { roomId: created.roomId, status: 'REMOVED' }
        })
        assert.strictEqual(removedRows.length, 3)
    })

    it('roomSweeper skips ancient active room on LiveKit error and does not grant offline lease when offlineMeshEnabled=false', async () => {
        const thirteenHoursAgo = new Date(Date.now() - 13 * 60 * 60 * 1000)
        const twentyMinAgo = new Date(Date.now() - 20 * 60 * 1000)

        const ancientRoom = await prisma.room.create({
            data: {
                name: 'WP21-AncientLive',
                lkRoomName: 'rv_ancient_21',
                ownerId: 'host_21',
                status: 'ACTIVE',
                startedAt: thirteenHoursAgo,
                createdAt: thirteenHoursAgo,
                offlineMeshEnabled: true,
                offlineBackupCode: 'AAAA-BBBB-CCCC-DDDD'
            }
        })

        const onlineOnlyEmptyRoom = await prisma.room.create({
            data: {
                name: 'WP21-OnlineOnlyEmpty',
                lkRoomName: 'rv_online_empty_21',
                ownerId: 'host_21',
                status: 'ACTIVE',
                startedAt: twentyMinAgo,
                createdAt: twentyMinAgo,
                lastEmptyAt: twentyMinAgo,
                offlineMeshEnabled: false,
                offlineBackupCode: 'EEEE-FFFF-GGGG-HHHH'
            }
        })

        const fakeLkClient = {
            listParticipants: async (roomName) => {
                if (roomName === 'rv_ancient_21') {
                    throw new Error('LiveKit transient 503 outage')
                }
                return []
            },
            deleteRoom: async () => {}
        }

        const swept = await roomSweeper.sweepStaleRooms({ roomServiceClient: fakeLkClient })
        assert.ok(!swept.some(s => s.id === ancientRoom.id), 'Must NOT sweep ancient active room when LiveKit throws')
        assert.ok(swept.some(s => s.id === onlineOnlyEmptyRoom.id), 'Online-only empty room (offlineMeshEnabled=false) must be swept after 15m despite backup code')
    })
})
