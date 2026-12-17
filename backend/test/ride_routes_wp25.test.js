'use strict'

const { describe, it } = require('node:test')
const assert = require('node:assert/strict')
const express = require('express')
const prisma = require('../src/db')
const rideRoutes = require('../src/routes/rideRoutes')

describe('WP-25: GET /api/rides/history includes clientRideId for Android deduplication', () => {
    it('returns clientRideId alongside server id in ride history payload', async () => {
        const origFindMany = prisma.rideSession.findMany
        prisma.rideSession.findMany = async (args) => {
            assert.strictEqual(args.select.clientRideId, true, 'Prisma query must select clientRideId')
            return [
                {
                    id: 'server-ride-uuid-1',
                    clientRideId: 'local-device-ride-1',
                    riderId: 'rider-25',
                    startTime: new Date('2026-12-01T10:00:00Z'),
                    endTime: new Date('2026-12-01T11:00:00Z'),
                    distanceKm: 42.5,
                    privacyState: 'SQUAD',
                    routeJson: null,
                    roomName: 'Mountain Pass'
                }
            ]
        }

        const app = express()
        app.use((req, _res, next) => {
            req.user = { uid: 'rider-25', email: 'r25@test.com', name: 'Rider 25' }
            next()
        })
        app.use('/api/rides', rideRoutes)
        const server = app.listen(0)
        await new Promise(r => server.once('listening', r))

        try {
            const res = await fetch(`http://127.0.0.1:${server.address().port}/api/rides/history`)
            assert.strictEqual(res.status, 200)
            const body = await res.json()
            assert.strictEqual(body.length, 1)
            assert.strictEqual(body[0].id, 'server-ride-uuid-1')
            assert.strictEqual(body[0].clientRideId, 'local-device-ride-1')
            assert.strictEqual(body[0].privacyState, 'SQUAD')
        } finally {
            prisma.rideSession.findMany = origFindMany
            await new Promise(r => server.close(r))
        }
    })
})
