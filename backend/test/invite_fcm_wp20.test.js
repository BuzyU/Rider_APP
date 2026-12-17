'use strict'

const { describe, it, beforeEach } = require('node:test')
const assert = require('node:assert/strict')
const http = require('node:http')
const express = require('express')

const prisma = require('../src/db')
const notificationService = require('../src/services/notificationService')
const inviteEventHub = require('../src/services/inviteEventHub')
const inviteRoutes = require('../src/routes/inviteRoutes')

describe('WP-20: Data-only INVITE_ACCEPTED FCM & Host INVITE_DECLINED SSE', () => {
    beforeEach(() => {
        inviteEventHub.resetForTest()
    })

    it('sendInviteAccepted emits data-only payload with inviteId and roomId (no notification block)', async () => {
        const captured = []
        const origSendToUser = notificationService.sendToUser
        notificationService.sendToUser = async (uid, payload) => {
            captured.push({ uid, payload })
        }
        try {
            await notificationService.sendInviteAccepted('Aarav', 'host-1', 'Dawn Ride', '@aarav', {
                inviteId: 'inv-42',
                roomId: 'room-99'
            })
            assert.strictEqual(captured.length, 1)
            const { uid, payload } = captured[0]
            assert.strictEqual(uid, 'host-1')
            assert.strictEqual(payload.notification, undefined, 'INVITE_ACCEPTED must be data-only (no notification block)')
            assert.strictEqual(payload.data.type, 'INVITE_ACCEPTED')
            assert.strictEqual(payload.data.inviteId, 'inv-42')
            assert.strictEqual(payload.data.roomId, 'room-99')
            assert.strictEqual(payload.data.roomName, 'Dawn Ride')
            assert.strictEqual(payload.data.callsign, '@aarav')
        } finally {
            notificationService.sendToUser = origSendToUser
        }
    })

    it('POST /api/invites/respond DECLINED publishes INVITE_DECLINED SSE to host as well as invitee', async () => {
        const origFindUnique = prisma.rideInvite.findUnique
        const origUpdate = prisma.rideInvite.update
        const published = []
        const origPublish = inviteEventHub.publish.bind(inviteEventHub)

        prisma.rideInvite.findUnique = async () => ({
            id: 'inv-decline-1',
            inviterId: 'host-uid',
            inviteeId: 'rider-uid',
            status: 'PENDING',
            roomId: 'room-dec-1',
            room: { name: 'Sunset Ride', status: 'LOBBY' }
        })
        prisma.rideInvite.update = async () => ({
            id: 'inv-decline-1',
            status: 'DECLINED',
            roomId: 'room-dec-1'
        })
        inviteEventHub.publish = (uid, event, payload) => {
            published.push({ uid, event, payload })
            return origPublish(uid, event, payload)
        }

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = { uid: 'rider-uid', email: 'rider@test.com', name: 'Rider' }
            next()
        })
        app.use('/api/invites', inviteRoutes)
        const server = http.createServer(app)
        await new Promise(r => server.listen(0, r))
        const { port } = server.address()

        try {
            const res = await fetch(`http://127.0.0.1:${port}/api/invites/respond`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ inviteId: 'inv-decline-1', response: 'DECLINED' })
            })
            assert.strictEqual(res.status, 200)
            const hostEvt = published.find(p => p.uid === 'host-uid' && p.event === 'INVITE_DECLINED')
            const inviteeEvt = published.find(p => p.uid === 'rider-uid' && p.event === 'INVITE_DECLINED')
            assert.ok(hostEvt, 'Host must receive INVITE_DECLINED SSE event')
            assert.strictEqual(hostEvt.payload.inviteId, 'inv-decline-1')
            assert.strictEqual(hostEvt.payload.inviteeId, 'rider-uid')
            assert.ok(inviteeEvt, 'Invitee must also receive INVITE_DECLINED SSE event')
        } finally {
            prisma.rideInvite.findUnique = origFindUnique
            prisma.rideInvite.update = origUpdate
            inviteEventHub.publish = origPublish
            await new Promise(r => server.close(r))
        }
    })
})
