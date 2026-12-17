'use strict'

const { describe, it, beforeEach } = require('node:test')
const assert = require('node:assert/strict')
const http = require('node:http')
const express = require('express')

const inviteEventHub = require('../src/services/inviteEventHub')
const notificationService = require('../src/services/notificationService')
const inviteRoutes = require('../src/routes/inviteRoutes')

function buildAuthedApp(uid = 'user_a') {
    const app = express()
    app.use(express.json())
    app.use((req, res, next) => {
        const hdr = req.headers['x-test-uid']
        if (hdr === 'UNAUTH') {
            return res.status(401).json({ error: 'Unauthorized' })
        }
        req.user = { uid: hdr || uid, email: `${hdr || uid}@test.com`, name: 'Rider' }
        next()
    })
    app.use('/api/invites', inviteRoutes)
    return app
}

describe('Iteration 4: Live Invites SSE Stream & Data-Only FCM', () => {
    beforeEach(() => {
        inviteEventHub.resetForTest()
    })

    it('streams INVITE_CREATED, INVITE_ACCEPTED, INVITE_DECLINED, ROOM_ENDED with strict user isolation', async () => {
        const app = buildAuthedApp('user_a')
        const server = http.createServer(app)
        await new Promise(r => server.listen(0, r))
        const { port } = server.address()

        const chunksA = []
        const chunksB = []

        const reqA = http.get({
            hostname: '127.0.0.1',
            port,
            path: '/api/invites/stream',
            headers: { 'x-test-uid': 'user_a' }
        })
        const reqB = http.get({
            hostname: '127.0.0.1',
            port,
            path: '/api/invites/stream',
            headers: { 'x-test-uid': 'user_b' }
        })

        try {
            const [resA, resB] = await Promise.all([
                new Promise(resolve => reqA.on('response', resolve)),
                new Promise(resolve => reqB.on('response', resolve))
            ])
            assert.strictEqual(resA.statusCode, 200)
            assert.match(resA.headers['content-type'], /text\/event-stream/)

            resA.on('data', buf => chunksA.push(buf.toString('utf8')))
            resB.on('data', buf => chunksB.push(buf.toString('utf8')))

            // Wait briefly for initial connected comment
            await new Promise(r => setTimeout(r, 30))

            inviteEventHub.publish('user_a', 'INVITE_CREATED', { inviteId: 'inv-1', roomId: 'room-1', roomName: 'Dawn Ride' })
            inviteEventHub.publish('user_b', 'INVITE_CREATED', { inviteId: 'inv-secret', roomId: 'room-2', roomName: 'Secret Ride' })
            inviteEventHub.publish('user_a', 'INVITE_DECLINED', { inviteId: 'inv-1', roomId: 'room-1' })
            inviteEventHub.publish('user_a', 'ROOM_ENDED', { roomId: 'room-1', roomName: 'Dawn Ride' })

            await new Promise(r => setTimeout(r, 50))

            const textA = chunksA.join('')
            const textB = chunksB.join('')

            assert.ok(textA.includes('event: INVITE_CREATED'), 'User A must receive INVITE_CREATED')
            assert.ok(textA.includes('inv-1'), 'User A must receive inv-1 payload')
            assert.ok(textA.includes('event: INVITE_DECLINED'), 'User A must receive INVITE_DECLINED')
            assert.ok(textA.includes('event: ROOM_ENDED'), 'User A must receive ROOM_ENDED')
            assert.ok(!textA.includes('inv-secret'), 'Strict auth isolation: User A must NEVER receive User B events')

            assert.ok(textB.includes('inv-secret'), 'User B must receive own event')
            assert.ok(!textB.includes('inv-1'), 'Strict auth isolation: User B must NEVER receive User A events')

            resA.destroy()
            resB.destroy()
        } finally {
            reqA.destroy()
            reqB.destroy()
            await new Promise(r => server.close(r))
        }
    })

    it('replays missed events when reconnecting with Last-Event-ID and rejects unauthenticated stream requests', async () => {
        const app = buildAuthedApp('user_replay')
        const server = http.createServer(app)
        await new Promise(r => server.listen(0, r))
        const { port } = server.address()

        try {
            // Unauthenticated returns 401
            const unauthRes = await fetch(`http://127.0.0.1:${port}/api/invites/stream`, {
                headers: { 'x-test-uid': 'UNAUTH' }
            })
            assert.strictEqual(unauthRes.status, 401)

            // Publish 3 events while client is disconnected
            const e1 = inviteEventHub.publish('user_replay', 'INVITE_CREATED', { inviteId: 'inv-10' })
            inviteEventHub.publish('user_replay', 'INVITE_CREATED', { inviteId: 'inv-11' })
            inviteEventHub.publish('user_replay', 'ROOM_ENDED', { roomId: 'room-99' })

            // Reconnect with Last-Event-ID = e1.id -> must replay inv-11 and room-99, NOT inv-10
            const chunks = []
            const req = http.get({
                hostname: '127.0.0.1',
                port,
                path: '/api/invites/stream',
                headers: {
                    'x-test-uid': 'user_replay',
                    'Last-Event-ID': String(e1.id)
                }
            })
            const res = await new Promise(resolve => req.on('response', resolve))
            res.on('data', buf => chunks.push(buf.toString('utf8')))
            await new Promise(r => setTimeout(r, 50))
            res.destroy()
            req.destroy()

            const body = chunks.join('')
            assert.ok(!body.includes('inv-10'), 'Event <= Last-Event-ID must not be replayed')
            assert.ok(body.includes('inv-11'), 'Missed event inv-11 must be replayed')
            assert.ok(body.includes('room-99'), 'Missed ROOM_ENDED event must be replayed')
        } finally {
            await new Promise(r => server.close(r))
        }
    })

    it('sendRideInvite sends a data-only high-priority FCM payload without top-level notification block', async () => {
        const origSendToUser = notificationService.sendToUser
        let capturedUserId = null
        let capturedPayload = null
        notificationService.sendToUser = async (uid, payload) => {
            capturedUserId = uid
            capturedPayload = payload
            return { sentCount: 1, failureCount: 0, tokenCount: 1 }
        }
        try {
            await notificationService.sendRideInvite('umer_handle', 'target_u1', 'Lonavala Ride', 'Umer', 'inv-42', 'room-42')
            assert.strictEqual(capturedUserId, 'target_u1')
            assert.strictEqual(capturedPayload.notification, undefined, 'Ride invite FCM must be data-only (no top-level notification block)')
            assert.strictEqual(capturedPayload.android?.priority, 'high')
            assert.strictEqual(capturedPayload.data?.type, 'RIDE_INVITE')
            assert.strictEqual(capturedPayload.data?.inviteId, 'inv-42')
            assert.strictEqual(capturedPayload.data?.roomId, 'room-42')
            assert.strictEqual(capturedPayload.data?.roomName, 'Lonavala Ride')
        } finally {
            notificationService.sendToUser = origSendToUser
        }
    })

    it('caps concurrent SSE connections per user and sweeps expired history entries', async () => {
        const app = buildAuthedApp('user_cap')
        const server = http.createServer(app)
        await new Promise(r => server.listen(0, r))
        const { port } = server.address()
        const reqs = []
        const responses = []
        try {
            // Open 6 concurrent SSE streams for the same user (cap is 5 -> oldest evicted)
            let oldestClosed = false
            for (let i = 0; i < 6; i++) {
                const req = http.get({
                    hostname: '127.0.0.1',
                    port,
                    path: '/api/invites/stream',
                    headers: { 'x-test-uid': 'user_cap' }
                })
                reqs.push(req)
                const res = await new Promise(resolve => req.on('response', resolve))
                assert.strictEqual(res.statusCode, 200)
                if (i === 0) {
                    res.on('end', () => { oldestClosed = true })
                    res.on('close', () => { oldestClosed = true })
                    res.resume()
                }
                responses.push(res)
            }
            await new Promise(r => setTimeout(r, 60))
            assert.strictEqual(inviteEventHub.activeClientCount('user_cap'), 5, 'Per-user SSE connections must stay capped at exactly 5')
            assert.strictEqual(oldestClosed, true, 'Oldest SSE stream must be closed upon eviction')

            // Publish an event and verify sweepExpiredHistory removes it once older than TTL
            inviteEventHub.publish('user_idle', 'INVITE_CREATED', { inviteId: 'inv-old' })
            assert.strictEqual(inviteEventHub._historyByUser.has('user_idle'), true)
            inviteEventHub.sweepExpiredHistory(Date.now() + 11 * 60 * 1000)
            assert.strictEqual(inviteEventHub._historyByUser.has('user_idle'), false)
        } finally {
            for (const res of responses) res.destroy()
            for (const req of reqs) req.destroy()
            await new Promise(r => server.close(r))
        }
    })

    it('sendConvoyEnded and sendEmergencyAlert emit data-only high-priority FCM payloads', async () => {
        const notificationService = require('../src/services/notificationService')
        const captured = []
        const origSendToUser = notificationService.sendToUser
        notificationService.sendToUser = async (uid, payload) => {
            captured.push({ uid, payload })
            return { sentCount: 1, failureCount: 0, tokenCount: 1 }
        }
        try {
            await notificationService.sendConvoyEnded(['u-guest'], 'DawnRide', 'room-77')
            await notificationService.sendEmergencyAlert(['u-guest'], 'CRASH', 18.52, 73.85, 'u-host', 'Host', 'DawnRide', 'alert-9')
            assert.strictEqual(captured.length, 2)
            assert.strictEqual(captured[0].payload.notification, undefined)
            assert.strictEqual(captured[0].payload.data.type, 'CONVOY_ENDED')
            assert.strictEqual(captured[0].payload.android.priority, 'high')
            assert.strictEqual(captured[1].payload.notification, undefined)
            assert.strictEqual(captured[1].payload.data.type, 'EMERGENCY')
            assert.strictEqual(captured[1].payload.android.priority, 'high')
        } finally {
            notificationService.sendToUser = origSendToUser
        }
    })
})
