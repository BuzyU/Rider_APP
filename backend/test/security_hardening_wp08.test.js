'use strict'

const { describe, it, before, after } = require('node:test')
const assert = require('node:assert/strict')
const express = require('express')
const prisma = require('../src/db')
const authMiddleware = require('../src/middleware/authMiddleware')
const errorMiddleware = require('../src/middleware/errorMiddleware')
const emailService = require('../src/services/emailService')

describe('WP-08: Backend security hardening', () => {
    let server
    let baseUrl
    const originals = {}

    before(async () => {
        originals.userFindFirst = prisma.user.findFirst
        originals.roomFindFirst = prisma.room.findFirst
        originals.roomFindUnique = prisma.room.findUnique
        originals.rideInviteFindFirst = prisma.rideInvite.findFirst
        originals.diagAdminKey = process.env.DIAG_ADMIN_KEY

        process.env.DIAG_ADMIN_KEY = 'super-secret-admin-key-wp08'

        prisma.user.findFirst = async ({ select }) => {
            const full = {
                id: 'u_target',
                handle: 'maverick',
                displayName: 'Maverick',
                bikeModel: 'KTM 390',
                bio: 'Twisties',
                email: 'secret@example.com',
                phone: '+919999999999',
                createdAt: new Date('2026-01-01T00:00:00Z')
            }
            if (!select) return full
            const out = {}
            for (const k of Object.keys(select)) {
                if (select[k]) out[k] = full[k]
            }
            return out
        }

        prisma.room.findFirst = async () => ({
            id: 'room-wp08',
            name: 'ClosedRide',
            ownerId: 'u_host',
            status: 'LOBBY'
        })
        prisma.room.findUnique = async () => ({
            id: 'room-wp08',
            name: 'ClosedRide',
            ownerId: 'u_host',
            status: 'LOBBY',
            invites: []
        })
        prisma.rideInvite.findFirst = async () => null

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = { uid: 'u_outsider' }
            next()
        })
        app.use('/api/users', require('../src/routes/userRoutes'))
        app.use('/api/lobby', require('../src/routes/lobbyRoutes'))
        app.use('/api/diagnostics', require('../src/routes/diagnosticRoutes'))
        app.get('/boom', (_req, _res, next) => next(new Error('SELECT * FROM secret_table failed')))
        app.use(errorMiddleware)

        server = app.listen(0)
        await new Promise(resolve => server.once('listening', resolve))
        baseUrl = `http://127.0.0.1:${server.address().port}`
    })

    after(async () => {
        prisma.user.findFirst = originals.userFindFirst
        prisma.room.findFirst = originals.roomFindFirst
        prisma.room.findUnique = originals.roomFindUnique
        prisma.rideInvite.findFirst = originals.rideInviteFindFirst
        if (originals.diagAdminKey === undefined) delete process.env.DIAG_ADMIN_KEY
        else process.env.DIAG_ADMIN_KEY = originals.diagAdminKey
        if (server) await new Promise(resolve => server.close(resolve))
    })

    it('GET /api/users/search omits email and phone PII', async () => {
        const res = await fetch(`${baseUrl}/api/users/search?handle=maverick`)
        const body = await res.json()
        assert.equal(res.status, 200)
        assert.equal(body.handle, 'maverick')
        assert.equal(body.email, undefined)
        assert.equal(body.phone, undefined)
    })

    it('POST /api/lobby/:roomRef/offline-config rejects non-member with 403', async () => {
        const res = await fetch(`${baseUrl}/api/lobby/ClosedRide/offline-config`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ status: 'READY' })
        })
        const body = await res.json()
        assert.equal(res.status, 403)
        assert.equal(body.code, 'NOT_A_MEMBER')
    })

    it('diagnosticRoutes rejects ?adminKey= query string and requires header', async () => {
        const res = await fetch(`${baseUrl}/api/diagnostics/runs/run-1/export?adminKey=super-secret-admin-key-wp08`)
        assert.equal(res.status, 401)
    })

    it('authMiddleware.isLegacyBlocked blocks missing X-App-Version when LEGACY_CLIENTS_ALLOWED=false', () => {
        const prevAllow = process.env.LEGACY_CLIENTS_ALLOWED
        const prevMin = process.env.MIN_APP_VERSION
        try {
            process.env.LEGACY_CLIENTS_ALLOWED = 'false'
            process.env.MIN_APP_VERSION = '0.0.3.20'
            assert.equal(authMiddleware.isLegacyBlocked(null), true)
            assert.equal(authMiddleware.isLegacyBlocked(''), true)
            assert.equal(authMiddleware.isLegacyBlocked('0.0.3.19'), true)
            assert.equal(authMiddleware.isLegacyBlocked('0.0.3.20'), false)
        } finally {
            if (prevAllow === undefined) delete process.env.LEGACY_CLIENTS_ALLOWED
            else process.env.LEGACY_CLIENTS_ALLOWED = prevAllow
            if (prevMin === undefined) delete process.env.MIN_APP_VERSION
            else process.env.MIN_APP_VERSION = prevMin
        }
    })

    it('errorMiddleware masks 500 internal error messages in production', async () => {
        const prevEnv = process.env.NODE_ENV
        try {
            process.env.NODE_ENV = 'production'
            const res = await fetch(`${baseUrl}/boom`)
            const body = await res.json()
            assert.equal(res.status, 500)
            assert.equal(body.error, 'Internal server error')
        } finally {
            process.env.NODE_ENV = prevEnv
        }
    })

    it('backend emailService escapes HTML injection in layout fields', () => {
        const html = emailService.renderEmailLayout({
            badgeText: 'Test',
            title: 'Hello <script>alert(1)</script>',
            introText: '<a href="https://evil.test">Click</a>'
        })
        assert.ok(!html.includes('<script>alert(1)</script>'))
        assert.ok(!html.includes('<a href="https://evil.test">'))
        assert.ok(html.includes('&lt;script&gt;alert(1)&lt;/script&gt;'))
    })
})
