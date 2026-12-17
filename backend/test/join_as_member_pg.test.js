'use strict'

const { describe, it, before, after } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')
const { execSync } = require('child_process')
const express = require('express')
const EmbeddedPostgresPkg = require('embedded-postgres')
const EmbeddedPostgres = EmbeddedPostgresPkg.default || EmbeddedPostgresPkg

describe('WP-04: joinAsMember real PostgreSQL integration', { timeout: 120000 }, () => {
    const testPort = 5441
    const testDataDir = path.join(__dirname, '../.pg_data_wp04_join_test')
    const dbUrl = `postgresql://postgres:password@localhost:${testPort}/ridervoice_wp04`
    let pg
    let prisma
    let server
    let baseUrl
    let currentUser = { uid: 'rider_accepted', name: 'Accepted Rider', email: 'accepted@test.com' }

    before(async () => {
        if (fs.existsSync(testDataDir)) {
            fs.rmSync(testDataDir, { recursive: true, force: true })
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
        await pg.createDatabase('ridervoice_wp04')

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

        // Fresh Prisma client bound to embedded postgres
        delete require.cache[require.resolve('../src/db')]
        delete require.cache[require.resolve('../src/services/roomResolver')]
        delete require.cache[require.resolve('../src/services/joinService')]
        delete require.cache[require.resolve('../src/routes/lobbyRoutes')]
        delete require.cache[require.resolve('../src/routes/roomRoutes')]

        prisma = require('../src/db')

        await prisma.user.createMany({
            data: [
                { id: 'host_u1', email: 'host@test.com', handle: 'hostrider', displayName: 'Host Rider' },
                { id: 'rider_accepted', email: 'accepted@test.com', handle: 'acceptedrider', displayName: 'Accepted Rider' },
                { id: 'rider_outsider', email: 'outsider@test.com', handle: 'outsiderrider', displayName: 'Outsider' }
            ]
        })

        const room = await prisma.room.create({
            data: {
                id: '22222222-2222-4222-8222-222222222222',
                name: 'GhatConvoy',
                lkRoomName: 'rv_22222222-2222-4222-8222-222222222222',
                ownerId: 'host_u1',
                status: 'ACTIVE',
                joinCode: 'GHAT1234'
            }
        })

        await prisma.rideInvite.create({
            data: {
                roomId: room.id,
                inviterId: 'host_u1',
                inviteeId: 'rider_accepted',
                status: 'ACCEPTED'
            }
        })

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = currentUser
            next()
        })
        app.use('/api/lobby', require('../src/routes/lobbyRoutes'))
        app.use('/api/rooms', require('../src/routes/roomRoutes'))
        app.use((err, _req, res, _next) => {
            res.status(err.status || 500).json({ error: err.message })
        })

        server = app.listen(0)
        await new Promise(resolve => server.once('listening', resolve))
        baseUrl = `http://127.0.0.1:${server.address().port}`
    })

    after(async () => {
        if (server) await new Promise(resolve => server.close(resolve))
        if (prisma) await prisma.$disconnect().catch(() => {})
        if (pg) await pg.stop().catch(() => {})
        if (process.platform === 'win32') {
            try { execSync('taskkill /F /IM postgres.exe /T', { stdio: 'ignore' }) } catch { /* ignore */ }
        }
        if (fs.existsSync(testDataDir)) {
            try { fs.rmSync(testDataDir, { recursive: true, force: true }) } catch { /* ignore windows lock */ }
        }
    })

    it('accepted non-owner succeeds on POST /api/rooms/room/token without HTTP 500', async () => {
        currentUser = { uid: 'rider_accepted', name: 'Accepted Rider', email: 'accepted@test.com' }
        const res = await fetch(`${baseUrl}/api/rooms/room/token`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ roomName: '22222222-2222-4222-8222-222222222222' })
        })
        const body = await res.json()
        assert.equal(res.status, 200, `Expected 200, got ${res.status}: ${JSON.stringify(body)}`)
        assert.ok(body.token, 'Expected LiveKit token in response')
    })

    it('accepted non-owner succeeds on POST /api/lobby/join kind=MEMBER', async () => {
        currentUser = { uid: 'rider_accepted', name: 'Accepted Rider', email: 'accepted@test.com' }
        const res = await fetch(`${baseUrl}/api/lobby/join`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ kind: 'MEMBER', value: '22222222-2222-4222-8222-222222222222' })
        })
        const body = await res.json()
        assert.equal(res.status, 200, `Expected 200, got ${res.status}: ${JSON.stringify(body)}`)
        assert.ok(body.token, 'Expected LiveKit token in response')
    })

    it('rejoins a voluntary departure without a code but never restores a removed rider or outsider', async () => {
        const roomId = '22222222-2222-4222-8222-222222222222'
        const rejoin = () => fetch(baseUrl + '/api/lobby/join', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ kind: 'REJOIN', value: roomId })
        })
        currentUser = { uid: 'rider_accepted', name: 'Accepted Rider' }
        const where = { roomId, inviteeId: currentUser.uid }
        const left = await fetch(baseUrl + '/api/lobby/' + roomId + '/leave', { method: 'POST' })
        assert.equal(left.status, 200)
        assert.equal((await prisma.rideInvite.findFirst({ where })).status, 'LEFT')
        const response = await rejoin()
        assert.equal(response.status, 200)
        assert.ok((await response.json()).token)
        assert.equal((await prisma.rideInvite.findFirst({ where })).status, 'ACCEPTED')
        await prisma.rideInvite.updateMany({ where, data: { status: 'REMOVED' } })
        assert.equal((await rejoin()).status, 403)
        assert.equal((await prisma.rideInvite.findFirst({ where })).status, 'REMOVED')
        currentUser = { uid: 'rider_outsider', name: 'Outsider' }
        assert.equal((await rejoin()).status, 403)
    })

    it('non-member receives 403 NOT_A_MEMBER on POST /api/lobby/join kind=MEMBER', async () => {
        currentUser = { uid: 'rider_outsider', name: 'Outsider', email: 'outsider@test.com' }
        const res = await fetch(`${baseUrl}/api/lobby/join`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ kind: 'MEMBER', value: '22222222-2222-4222-8222-222222222222' })
        })
        const body = await res.json()
        assert.equal(res.status, 403)
        assert.equal(body.code, 'NOT_A_MEMBER')
    })
})
