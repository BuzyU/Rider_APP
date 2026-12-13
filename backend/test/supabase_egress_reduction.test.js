'use strict'

const { describe, it } = require('node:test')
const assert = require('node:assert/strict')
const express = require('express')
const prisma = require('../src/db')
const diagnosticService = require('../src/services/diagnosticService')
const rideRoutes = require('../src/routes/rideRoutes')

describe('Supabase Egress Reduction Safeguards', () => {
    it('retryPendingDiagnosticEmails applies exponential backoff and stops retrying after MAX_EMAIL_RETRIES', async () => {
        diagnosticService.clearEmailRetryState()
        const origFindMany = prisma.diagnosticRun.findMany
        const origFindUnique = prisma.diagnosticRun.findUnique
        const origUpdateMany = prisma.diagnosticRun.updateMany
        const origUpdate = prisma.diagnosticRun.update
        const origUserFindMany = prisma.user.findMany

        let fetchRunCalls = 0
        let finalStatus = 'CLOSED_PENDING_EMAIL'
        const failingMailer = {
            sendMail: async () => {
                throw new Error('SMTP 421 temporary failure')
            }
        }

        prisma.diagnosticRun.findMany = async (args) => {
            assert.deepStrictEqual(args.select, { id: true }, 'pending run scan must select only id')
            return finalStatus === 'CLOSED_PENDING_EMAIL' ? [{ id: 'run-egress-1' }] : []
        }
        prisma.diagnosticRun.findUnique = async () => {
            fetchRunCalls++
            return {
                id: 'run-egress-1',
                convoyId: 'room-1',
                testNumber: 1,
                status: 'CLOSED_PENDING_EMAIL',
                emailedAt: null,
                createdAt: new Date(),
                room: { id: 'room-1', name: 'TestConvoy' },
                participants: [],
                batches: [{ id: 'b1', participantId: 'p1', seq: 1, samplesJson: '[]', createdAt: new Date() }]
            }
        }
        prisma.diagnosticRun.updateMany = async () => ({ count: 1 })
        prisma.diagnosticRun.update = async ({ data }) => {
            if (data.status) finalStatus = data.status
            return { id: 'run-egress-1', status: finalStatus }
        }
        prisma.user.findMany = async () => []

        try {
            let fakeNow = 1_000_000
            // First attempt fails -> backoff 5 min
            await diagnosticService.retryPendingDiagnosticEmails({ mailer: failingMailer, nowMs: fakeNow })
            assert.strictEqual(fetchRunCalls, 1)

            // 60 seconds later: MUST be skipped by backoff (0 DB batch fetches!)
            fakeNow += 60 * 1000
            await diagnosticService.retryPendingDiagnosticEmails({ mailer: failingMailer, nowMs: fakeNow })
            assert.strictEqual(fetchRunCalls, 1, 'Retry within backoff window must NOT re-download DiagnosticBatch blobs')

            // Advance through remaining retries up to MAX_EMAIL_RETRIES
            for (let i = 1; i < diagnosticService.MAX_EMAIL_RETRIES; i++) {
                fakeNow += 13 * 60 * 60 * 1000
                await diagnosticService.retryPendingDiagnosticEmails({ mailer: failingMailer, nowMs: fakeNow })
            }
            assert.strictEqual(fetchRunCalls, diagnosticService.MAX_EMAIL_RETRIES)
            assert.strictEqual(finalStatus, 'CLOSED', 'Run must transition to CLOSED after MAX_EMAIL_RETRIES')
        } finally {
            diagnosticService.clearEmailRetryState()
            prisma.diagnosticRun.findMany = origFindMany
            prisma.diagnosticRun.findUnique = origFindUnique
            prisma.diagnosticRun.updateMany = origUpdateMany
            prisma.diagnosticRun.update = origUpdate
            prisma.user.findMany = origUserFindMany
        }
    })

    it('GET /api/rides/history omits routeJson by default and supports cursor pagination with X-Next-Cursor', async () => {
        const origFindMany = prisma.rideSession.findMany
        const capturedArgs = []
        prisma.rideSession.findMany = async (args) => {
            capturedArgs.push(args)
            return [
                { id: 'r1', clientRideId: 'c1', riderId: 'u1', startTime: new Date('2026-12-03T10:00:00Z'), endTime: null, distanceKm: 10, privacyState: 'PRIVATE', roomName: 'R1' },
                { id: 'r2', clientRideId: 'c2', riderId: 'u1', startTime: new Date('2026-12-02T10:00:00Z'), endTime: null, distanceKm: 20, privacyState: 'PRIVATE', roomName: 'R2' },
                { id: 'r3', clientRideId: 'c3', riderId: 'u1', startTime: new Date('2026-12-01T10:00:00Z'), endTime: null, distanceKm: 30, privacyState: 'PRIVATE', roomName: 'R3' }
            ]
        }

        const app = express()
        app.use((req, _res, next) => {
            req.user = { uid: 'u1', email: 'u1@test.com', name: 'U1' }
            next()
        })
        app.use('/api/rides', rideRoutes)
        const server = app.listen(0)
        await new Promise(r => server.once('listening', r))

        try {
            const res = await fetch(`http://127.0.0.1:${server.address().port}/api/rides/history?limit=2`)
            assert.strictEqual(res.status, 200)
            assert.strictEqual(res.headers.get('x-next-cursor'), 'r2')
            const body = await res.json()
            assert.strictEqual(body.length, 2)
            assert.strictEqual(body[0].routeJson, null)
            assert.strictEqual(capturedArgs[0].select.routeJson, undefined, 'routeJson must NOT be selected by default')
            assert.strictEqual(capturedArgs[0].take, 3)

            // Cursor page 2
            await fetch(`http://127.0.0.1:${server.address().port}/api/rides/history?limit=2&cursor=r2&includeRoute=true`)
            assert.deepStrictEqual(capturedArgs[1].cursor, { id: 'r2' })
            assert.strictEqual(capturedArgs[1].skip, 1)
            assert.strictEqual(capturedArgs[1].select.routeJson, true)
        } finally {
            prisma.rideSession.findMany = origFindMany
            await new Promise(r => server.close(r))
        }
    })
})
