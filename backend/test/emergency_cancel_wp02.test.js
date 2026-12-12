'use strict'

const { describe, it, before, after, beforeEach } = require('node:test')
const assert = require('node:assert/strict')
const express = require('express')
const prisma = require('../src/db')
const notificationService = require('../src/services/notificationService')

describe('WP-02: emergencyRoutes coordinate validation & cancel notification broadcast', () => {
    let server
    let baseUrl
    const originals = {}
    let cancelCalls = []

    before(async () => {
        originals.roomFindFirst = prisma.room.findFirst
        originals.roomFindUnique = prisma.room.findUnique
        originals.emergencyAlertFindUnique = prisma.emergencyAlert.findUnique
        originals.emergencyAlertUpdate = prisma.emergencyAlert.update
        originals.userFindUnique = prisma.user.findUnique
        originals.sendEmergencyCancelled = notificationService.sendEmergencyCancelled

        prisma.user.findUnique = async () => ({ handle: 'rider1', displayName: 'Rider One' })
        prisma.room.findFirst = async () => ({
            id: 'room-1',
            name: 'GhatRide',
            status: 'ACTIVE',
            endedAt: null,
            ownerId: 'u_sender',
            invites: [{ inviteeId: 'u_peer1' }, { inviteeId: 'u_peer2' }]
        })
        prisma.room.findUnique = async () => ({
            id: 'room-1',
            name: 'GhatRide',
            lkRoomName: null,
            ownerId: 'u_sender'
        })
        prisma.emergencyAlert.findUnique = async ({ where }) => {
            if (where.id === 'alert-99') {
                return {
                    id: 'alert-99',
                    senderId: 'u_sender',
                    roomId: 'room-1',
                    roomName: 'GhatRide',
                    recipients: ['u_peer1', 'u_peer2'],
                    status: 'DELIVERED'
                }
            }
            return null
        }
        prisma.emergencyAlert.update = async () => ({ id: 'alert-99', status: 'CANCELLED' })
        notificationService.sendEmergencyCancelled = async (...args) => {
            cancelCalls.push(args)
            return { sent: true, recipientsCount: args[0].length }
        }

        const app = express()
        app.use(express.json())
        app.use((req, _res, next) => {
            req.user = { uid: 'u_sender' }
            next()
        })
        app.use('/api/emergency', require('../src/routes/emergencyRoutes'))

        server = app.listen(0)
        await new Promise(resolve => server.once('listening', resolve))
        baseUrl = `http://127.0.0.1:${server.address().port}`
    })

    beforeEach(() => {
        cancelCalls = []
    })

    after(async () => {
        prisma.room.findFirst = originals.roomFindFirst
        prisma.room.findUnique = originals.roomFindUnique
        prisma.emergencyAlert.findUnique = originals.emergencyAlertFindUnique
        prisma.emergencyAlert.update = originals.emergencyAlertUpdate
        prisma.user.findUnique = originals.userFindUnique
        notificationService.sendEmergencyCancelled = originals.sendEmergencyCancelled
        if (server) await new Promise(resolve => server.close(resolve))
    })

    it('POST /api/emergency/alert rejects non-finite or out-of-range lat/lng with 400', async () => {
        for (const badBody of [
            { roomName: 'GhatRide', lat: 'bad', lng: 73.85 },
            { roomName: 'GhatRide', lat: 18.52, lng: 'NaN' },
            { roomName: 'GhatRide', lat: 95, lng: 73.85 }
        ]) {
            const res = await fetch(`${baseUrl}/api/emergency/alert`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(badBody)
            })
            const data = await res.json()
            assert.equal(res.status, 400, `Expected 400 for ${JSON.stringify(badBody)}, got ${res.status}`)
            assert.equal(data.code, 'INVALID_COORDINATES')
        }
    })

    it('POST /api/emergency/cancel broadcasts EMERGENCY_CANCELLED to alert recipients', async () => {
        const res = await fetch(`${baseUrl}/api/emergency/cancel`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ alertId: 'alert-99', roomName: 'GhatRide', reason: 'SAFE_NOW' })
        })
        const data = await res.json()
        assert.equal(res.status, 200)
        assert.equal(data.cancelled, true)
        assert.equal(data.notifiedCount, 2)
        assert.equal(cancelCalls.length, 1)
        assert.deepEqual(cancelCalls[0][0], ['u_peer1', 'u_peer2'])
        assert.equal(cancelCalls[0][1], 'GhatRide')
        assert.equal(cancelCalls[0][2], 'alert-99')
        assert.equal(cancelCalls[0][4], 'SAFE_NOW')
    })
})
