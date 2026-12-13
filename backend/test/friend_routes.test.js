'use strict'

const { describe, it, before, after } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')
const { execSync } = require('child_process')
const express = require('express')
const EmbeddedPostgresPkg = require('embedded-postgres')
const EmbeddedPostgres = EmbeddedPostgresPkg.default || EmbeddedPostgresPkg

describe('WP-05: friendRoutes real PostgreSQL integration', { timeout: 120000 }, () => {
    const testPort = 5442
    const testDataDir = path.join(__dirname, '../.pg_data_wp05_friends_test')
    const dbUrl = `postgresql://postgres:password@localhost:${testPort}/ridervoice_wp05`
    let pg
    let prisma
    let server
    let baseUrl
    let currentUser = { uid: 'u_alice', name: 'Alice' }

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
        await pg.createDatabase('ridervoice_wp05')

        process.env.DATABASE_URL = dbUrl
        process.env.DIRECT_URL = dbUrl
        process.env.NODE_ENV = 'test'

        execSync('npx prisma db push --skip-generate --accept-data-loss', {
            cwd: path.join(__dirname, '..'),
            env: { ...process.env, DATABASE_URL: dbUrl, DIRECT_URL: dbUrl },
            stdio: 'pipe'
        })

        delete require.cache[require.resolve('../src/db')]
        delete require.cache[require.resolve('../src/routes/friendRoutes')]

        prisma = require('../src/db')

        await prisma.user.createMany({
            data: [
                { id: 'u_alice', email: 'alice@test.com', handle: 'alice', displayName: 'Alice' },
                { id: 'u_bob', email: 'bob@test.com', handle: 'bob', displayName: 'Bob' },
                { id: 'u_charlie', email: 'charlie@test.com', handle: 'charlie', displayName: 'Charlie' },
                { id: 'u_blocked', email: 'blocked@test.com', handle: 'blocked', displayName: 'Blocked' }
            ]
        })

        // Seed a BLOCKED relationship between u_bob and u_blocked
        await prisma.friendship.create({
            data: { requesterId: 'u_bob', addresseeId: 'u_blocked', status: 'BLOCKED' }
        })

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = currentUser
            next()
        })
        app.use('/api/friends', require('../src/routes/friendRoutes'))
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

    it('POST /request creates PENDING friendship and GET /sent lists it', async () => {
        currentUser = { uid: 'u_alice' }
        const res = await fetch(`${baseUrl}/api/friends/request`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ handle: '@bob' })
        })
        const created = await res.json()
        assert.equal(res.status, 201)
        assert.equal(created.status, 'PENDING')
        assert.equal(created.requesterId, 'u_alice')
        assert.equal(created.addresseeId, 'u_bob')

        const sentRes = await fetch(`${baseUrl}/api/friends/sent`)
        const sent = await sentRes.json()
        assert.equal(sentRes.status, 200)
        assert.equal(sent.length, 1)
        assert.equal(sent[0].id, created.id)
        assert.equal(sent[0].addressee.handle, 'bob')

        // Duplicate same-direction request is idempotent 200 PENDING
        const dupRes = await fetch(`${baseUrl}/api/friends/request`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ addresseeId: 'u_bob' })
        })
        const dup = await dupRes.json()
        assert.equal(dupRes.status, 200)
        assert.equal(dup.status, 'PENDING')
    })

    it('POST /request returns 403 and NEVER unblocks a BLOCKED user', async () => {
        currentUser = { uid: 'u_blocked' }
        const res = await fetch(`${baseUrl}/api/friends/request`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ addresseeId: 'u_bob' })
        })
        assert.equal(res.status, 403)

        const row = await prisma.friendship.findUnique({
            where: { requesterId_addresseeId: { requesterId: 'u_bob', addresseeId: 'u_blocked' } }
        })
        assert.equal(row.status, 'BLOCKED', 'BLOCKED status must remain unchanged')
    })

    it('POST /accept transitions PENDING to ACCEPTED', async () => {
        currentUser = { uid: 'u_bob' }
        const res = await fetch(`${baseUrl}/api/friends/accept`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ requesterId: 'u_alice' })
        })
        const updated = await res.json()
        assert.equal(res.status, 200)
        assert.equal(updated.status, 'ACCEPTED')
    })

    it('POST /decline and DELETE /request/:requestId enforce ownership (no IDOR)', async () => {
        // Alice sends request to Charlie
        currentUser = { uid: 'u_alice' }
        const reqRes = await fetch(`${baseUrl}/api/friends/request`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ addresseeId: 'u_charlie' })
        })
        const req1 = await reqRes.json()
        assert.equal(reqRes.status, 201)

        // Bob (unrelated user) attempts IDOR decline -> 403
        currentUser = { uid: 'u_bob' }
        const idorDecline = await fetch(`${baseUrl}/api/friends/decline`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ requestId: req1.id })
        })
        assert.equal(idorDecline.status, 403)

        // Bob attempts IDOR DELETE /request/:id -> 403
        const idorDel = await fetch(`${baseUrl}/api/friends/request/${req1.id}`, { method: 'DELETE' })
        assert.equal(idorDel.status, 403)

        // Charlie declines -> 200
        currentUser = { uid: 'u_charlie' }
        const declineRes = await fetch(`${baseUrl}/api/friends/decline`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ requestId: req1.id, requesterId: 'u_alice' })
        })
        assert.equal(declineRes.status, 200)

        // Alice sends another request to Charlie, then cancels it via DELETE /request/:id
        currentUser = { uid: 'u_alice' }
        const reqRes2 = await fetch(`${baseUrl}/api/friends/request`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ addresseeId: 'u_charlie' })
        })
        const req2 = await reqRes2.json()
        assert.equal(reqRes2.status, 201)

        const cancelRes = await fetch(`${baseUrl}/api/friends/request/${req2.id}`, { method: 'DELETE' })
        assert.equal(cancelRes.status, 200)

        // Verify deleted
        const afterCancel = await prisma.friendship.findUnique({ where: { id: req2.id } })
        assert.equal(afterCancel, null)
    })
})
