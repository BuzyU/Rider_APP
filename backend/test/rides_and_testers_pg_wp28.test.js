'use strict'

const { describe, it, before, after } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')
const { execSync } = require('child_process')
const express = require('express')
const EmbeddedPostgresPkg = require('embedded-postgres')
const EmbeddedPostgres = EmbeddedPostgresPkg.default || EmbeddedPostgresPkg

describe('WP-28: Rides & Testers real PostgreSQL integration', { timeout: 120000 }, () => {
    const testPort = 5446
    const testDataDir = path.join(__dirname, '../.pg_data_wp28_rides_testers')
    const dbUrl = `postgresql://postgres:password@localhost:${testPort}/ridervoice_wp28`
    let pg
    let prisma
    let server
    let baseUrl
    let testerRoutes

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
        await pg.createDatabase('ridervoice_wp28')

        process.env.DATABASE_URL = dbUrl
        process.env.DIRECT_URL = dbUrl
        process.env.NODE_ENV = 'test'
        process.env.LIVEKIT_URL = ''

        execSync('npx prisma db push --skip-generate --accept-data-loss', {
            cwd: path.join(__dirname, '..'),
            env: { ...process.env, DATABASE_URL: dbUrl, DIRECT_URL: dbUrl },
            stdio: 'pipe'
        })

        delete require.cache[require.resolve('../src/db')]
        delete require.cache[require.resolve('../src/routes/rideRoutes')]
        delete require.cache[require.resolve('../src/routes/testerRoutes')]

        prisma = require('../src/db')
        // Simulate a deployment with the old schema in this isolated, empty test database.
        const { ensureRecordStorage } = require('../src/services/schemaMigration')
        await prisma.$executeRaw`ALTER TABLE "ExpenseGroup" RENAME TO "LegacyExpenseGroup"`
        await prisma.$executeRaw`ALTER INDEX "ExpenseGroup_pkey" RENAME TO "LegacyExpenseGroup_pkey"`
        assert.equal(await ensureRecordStorage(prisma), true)
        assert.equal(await ensureRecordStorage(prisma), true)
        const [table] = await prisma.$queryRaw`SELECT relrowsecurity FROM pg_class WHERE relname = 'ExpenseGroup'`
        assert.equal(table.relrowsecurity, true)
        const rideRoutes = require('../src/routes/rideRoutes')
        testerRoutes = require('../src/routes/testerRoutes')

        await prisma.user.create({
            data: {
                id: 'rider_wp28',
                email: 'rider_wp28@test.ridervoice.local',
                displayName: 'Rider WP28',
                handle: 'rider_wp28'
            }
        })

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = { uid: req.get('Test-Owner') || 'rider_wp28', email: 'rider_wp28@test.ridervoice.local', name: 'Rider WP28' }
            next()
        })
        app.use('/api/rides', rideRoutes)
        app.use('/api/expenses', require('../src/routes/expenseRoutes'))
        app.use('/api/testers', testerRoutes)

        await new Promise((resolve) => {
            server = app.listen(0, '127.0.0.1', () => {
                baseUrl = `http://127.0.0.1:${server.address().port}`
                resolve()
            })
        })
    })

    after(async () => {
        if (server) await new Promise((r) => server.close(r))
        if (prisma) await prisma.$disconnect().catch(() => {})
        if (pg) await pg.stop().catch(() => {})
        if (process.platform === 'win32') {
            try { execSync('taskkill /F /IM postgres.exe /T', { stdio: 'ignore' }) } catch { /* ignore */ }
        }
        for (let i = 0; i < 5; i++) {
            try {
                if (fs.existsSync(testDataDir)) fs.rmSync(testDataDir, { recursive: true, force: true })
                break
            } catch {
                await new Promise((r) => setTimeout(r, 250))
            }
        }
    })

    it('POST /api/rides/sync is idempotent by clientRideId and GET /api/rides/history returns it', async () => {
        const startIso = '2026-12-10T06:00:00.000Z'
        const endIso = '2026-12-10T07:15:00.000Z'
        const payload = {
            clientRideId: 'client-ride-wp28-001',
            roomName: 'Sahyadri Crest',
            startTime: startIso,
            endTime: endIso,
            distanceKm: 54.2,
            privacyState: 'SQUAD',
            events: [
                { eventType: 'STOP', lat: 18.75, lng: 73.40, timestamp: '2026-12-10T06:30:00.000Z' }
            ]
        }

        const first = await fetch(`${baseUrl}/api/rides/sync`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        })
        assert.strictEqual(first.status, 201)
        const firstBody = await first.json()
        assert.ok(firstBody.rideId)

        // Retry with updated distance must upsert same row, never duplicate
        const retry = await fetch(`${baseUrl}/api/rides/sync`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ ...payload, distanceKm: 56.8 })
        })
        assert.strictEqual(retry.status, 201)
        const retryBody = await retry.json()
        assert.strictEqual(retryBody.rideId, firstBody.rideId)

        const historyRes = await fetch(`${baseUrl}/api/rides/history`)
        assert.strictEqual(historyRes.status, 200)
        const history = await historyRes.json()
        assert.strictEqual(history.length, 1)
        assert.strictEqual(history[0].id, firstBody.rideId)
        assert.strictEqual(history[0].clientRideId, 'client-ride-wp28-001')
        assert.strictEqual(history[0].distanceKm, 56.8)
    })

    it('stores versioned groups per owner, rejects invalid shares and preserves concurrent changes', async () => {
        const owner = 'rider_wp28'
        const sync = (changes, known = {}, remove = [], uid = owner, header = uid) =>
            fetch(baseUrl + '/api/expenses/sync', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', 'Test-Owner': uid, 'X-Rider-Id': header },
                body: JSON.stringify({ changes, known, remove })
            })
        const id = require('crypto').randomUUID()
        const bill = { type: 'bill', mode: 'EXTRAS', title: 'Food', payer: 0, amount: 2600,
            time: Date.now(), shares: { 0: 1000, 1: 1600 }, extras: { 1: 600 } }
        const group = { id, name: 'Day trip', riders: ['A', 'B'], rideId: 'ride-a', entries: [bill] }
        assert.equal((await sync([group], {}, [], 'other', owner)).status, 403)
        for (const broken of [{ amount: 1 }, { payer: 2 }, { extras: { 1: 0 } }, { amount: 0.1 }]) {
            assert.equal((await sync([{ ...group, entries: [{ ...bill, ...broken }] }])).status, 400)
        }
        const initial = await (await sync([group])).json()
        assert.ok(initial.versions[id])
        assert.deepEqual(initial.incoming, [])
        assert.deepEqual((await (await sync([])).json()).incoming, [group])
        assert.deepEqual((await (await sync([], {}, [], 'other')).json()).incoming, [])
        const newer = { ...group, name: 'Day two', entries: [...group.entries,
            { type: 'payment', time: Date.now(), amount: 500, from: 1, to: 0 }] }
        const changed = await (await sync([newer], initial.versions)).json()
        assert.notEqual(changed.versions[id], initial.versions[id])
        const stale = await (await sync([group], initial.versions)).json()
        assert.deepEqual(stale.incoming, [newer])
        assert.deepEqual((await (await sync([], initial.versions, [id])).json()).incoming, [newer])
        assert.deepEqual((await (await sync([], changed.versions, [id])).json()).versions, {})
        assert.deepEqual((await (await sync([group], initial.versions)).json()).versions, {})
    })

    it('shares only selected friend slots, emits a private refresh, and revokes deleted groups', async () => {
        const actor = 'rider_wp28'
        const id = require('crypto').randomUUID()
        const uid = 'split-friend'
        await prisma.user.create({ data: { id: uid, handle: 'piyush' } })
        await prisma.friendship.create({ data: { requesterId: uid, addresseeId: actor, status: 'ACCEPTED' } })
        const shared = async user => (await (await fetch(baseUrl + '/api/expenses/shared', {
            headers: { 'Test-Owner': user, 'X-Rider-Id': user }
        })).json()).shared
        const sync = (changes, known = {}, remove = []) => fetch(baseUrl + '/api/expenses/sync', {
            method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Rider-Id': actor },
            body: JSON.stringify({ changes, known, remove, liveIds: [id] })
        })
        const group = { id, name: 'Pune', rideId: 'private', riders: ['Owner', '@piyush'],
            entries: [], memberIds: ['', uid] }
        assert.equal((await sync([{ ...group, memberIds: ['', 'stranger'] }])).status, 403)
        const events = []
        const filter = require('../src/services/notificationService')
        const original = filter.sendToUser
        filter.sendToUser = async (user, payload) => events.push([user, payload.data])
        try {
            const result = await (await sync([group])).json()
            assert.ok(result.versions[id])
            const [view] = await shared(uid)
            assert.equal(view.viewer, 1)
            assert.equal(view.sender, '@rider_wp28')
            assert.equal(view.rideId, undefined)
            assert.equal(view.memberIds, undefined)
            assert.deepEqual(await shared('stranger'), [])
            assert.equal(events.length, 1)
            assert.equal(events[0][0], uid)
            assert.equal(events[0][1].type, 'SPLIT_UPDATED')
            assert.equal(events[0][1].entries, undefined)
            const edited = { ...group, entries: [{ type: 'payment', time: 100, amount: 120, from: 0, to: 1 }] }
            const updated = await (await sync([edited], result.versions)).json()
            assert.deepEqual((await shared(uid))[0].entries, edited.entries)
            await sync([group], result.versions)
            assert.equal(events.length, 2)
            await sync([], updated.versions, [id])
            assert.deepEqual(await shared(uid), [])
            assert.equal(events.length, 3)
        } finally {
            filter.sendToUser = original
        }
    })

    it('publishes an equal bill to every linked account and no unlinked slots', async () => {
        const actor = 'rider_wp28'
        const id = require('crypto').randomUUID()
        const friends = ['split-friend', 'second-friend']
        await prisma.user.create({ data: { id: friends[1], handle: 'secondfriend' } })
        await prisma.friendship.create({ data: { requesterId: actor, addresseeId: friends[1], status: 'ACCEPTED' } })
        const bill = { type: 'bill', title: 'Lunch', amount: 500000, time: Date.now(),
            payer: 0, mode: 'EQUAL', shares: { 0: 250000, 1: 250000 }, extras: {} }
        const group = { id, name: 'Trip', riders: ['@owner', '@piyush', '@secondfriend', 'Guest'],
            memberIds: ['', ...friends, ''], entries: [bill] }
        const notifications = require('../src/services/notificationService')
        const original = notifications.sendToUser
        const events = []
        notifications.sendToUser = async (uid, message) => events.push([uid, message.data.recipient])
        try {
            const response = await fetch(baseUrl + '/api/expenses/sync', {
                method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Rider-Id': actor },
                body: JSON.stringify({ liveIds: [id], changes: [group], known: {}, remove: [] })
            })
            assert.equal(response.status, 200)
            assert.deepEqual(events, friends.map(uid => [uid, uid]))
            for (const [index, uid] of friends.entries()) {
                const result = await fetch(baseUrl + '/api/expenses/shared', {
                    headers: { 'Test-Owner': uid, 'X-Rider-Id': uid }
                })
                const [view] = (await result.json()).shared
                assert.equal(view.viewer, index + 1)
                assert.deepEqual(view.entries, [bill])
            }
        } finally {
            notifications.sendToUser = original
        }
    })

    it('backs up a private route, preserves it through metadata sync and restricts playback to its rider', async () => {
        const data = { clientRideId: 'private-route', startTime: '2026-12-12T06:00:00Z', endTime: '2026-12-12T07:00:00Z' }
        const headers = { 'Content-Type': 'application/json' }
        const upload = () => fetch(baseUrl + '/api/rides/sync', { method: 'POST', headers, body: JSON.stringify(data) })
        assert.equal((await upload()).status, 201)
        const url = baseUrl + '/api/rides/route/private-route'
        const points = [[1000, 19, 73, 2, 3], [2000, 19.01, 73.01, 1, 25]]
        const put = (track, extra = {}) => fetch(url, {
            method: 'PUT', headers: { ...headers, ...extra }, body: JSON.stringify({ points: track })
        })
        assert.equal((await put(points.slice().reverse())).status, 400)
        assert.equal((await put(points, { 'Test-Owner': 'other' })).status, 404)
        assert.equal((await put([])).status, 400)
        assert.equal((await put([points[0]])).status, 204)
        assert.deepEqual(await (await fetch(url)).json(), { points: [points[0]] })
        assert.equal((await put(points)).status, 204)
        assert.equal((await put([points[0]])).status, 409)
        assert.equal((await upload()).status, 201)
        assert.equal((await fetch(url, { headers: { 'Test-Owner': 'other' } })).status, 404)
        assert.deepEqual(await (await fetch(url)).json(), { points })
        const history = await fetch(baseUrl + '/api/rides/history?limit=1')
        assert.equal((await history.json())[0].routeJson, null)
        const cursor = history.headers.get('x-next-cursor')
        assert.ok(cursor)
        const older = await (await fetch(baseUrl + '/api/rides/history?cursor=' + cursor)).json()
        assert.ok(older.length && !older.some(ride => ride.id === cursor))
    })

    it('POST /api/testers persists application to PostgreSQL and rejects overwrites on duplicate email', async () => {
        testerRoutes._resetRateLimitsForTest()

        const badRes = await fetch(`${baseUrl}/api/testers`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ name: 'Rider', email: 'not-an-email' })
        })
        assert.strictEqual(badRes.status, 400)

        const createRes = await fetch(`${baseUrl}/api/testers`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                name: 'Original Rider',
                email: 'Tester.WP28@example.com',
                deviceModel: 'Pixel 8',
                motorcycleModel: 'Himalayan 450'
            })
        })
        assert.strictEqual(createRes.status, 200)
        const created = await createRes.json()
        assert.strictEqual(created.success, true)
        assert.strictEqual(created.alreadyRegistered, false)
        assert.ok(created.applicationId)

        // Duplicate email must NOT overwrite name/deviceModel
        const dupRes = await fetch(`${baseUrl}/api/testers`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                name: 'Attacker Overwrite',
                email: 'tester.wp28@example.com',
                deviceModel: 'Spoofed'
            })
        })
        assert.strictEqual(dupRes.status, 200)
        const dup = await dupRes.json()
        assert.strictEqual(dup.alreadyRegistered, true)
        assert.strictEqual(dup.applicationId, created.applicationId)

        const row = await prisma.testerApplication.findUnique({ where: { id: created.applicationId } })
        assert.strictEqual(row.name, 'Original Rider')
        assert.strictEqual(row.deviceModel, 'Pixel 8')
    })
})
