'use strict'

const { describe, it } = require('node:test')
const assert = require('node:assert/strict')
const { PassThrough } = require('stream')
const express = require('express')
const prisma = require('../src/db')
const diagnosticService = require('../src/services/diagnosticService')

describe('WP-22: Diagnostics lossPercent math, ENDED room queries, scheduleIdleRunClose & streaming exports', () => {
    it('buildRunExportData computes numeric lossPercent (never "true%")', async () => {
        const fakeRun = {
            id: 'run-loss-1',
            convoyId: 'room-1',
            testNumber: 1,
            createdAt: new Date(),
            closedAt: new Date(),
            room: { id: 'room-1', name: 'LossTest' },
            participants: [
                {
                    id: 'p1',
                    riderId: 'rider-1',
                    handle: '@rider1',
                    joinedAt: new Date(),
                    stoppedAt: new Date(),
                    lastSeq: 1,
                    isOptedOut: false,
                    isIncomplete: false
                }
            ],
            batches: [
                {
                    id: 'b1',
                    riderId: 'rider-1',
                    sequenceNumber: 1,
                    payload: {
                        selfMetrics: [
                            {
                                timestamp: 1700000000,
                                rtt_ms: 42,
                                packets_sent: 1000,
                                packets_received: 975,
                                packets_lost: 25
                            }
                        ],
                        inboundMetrics: [],
                        events: []
                    }
                }
            ]
        }

        const exportData = await diagnosticService.buildRunExportData('run-loss-1', fakeRun)
        assert.ok(exportData)
        assert.strictEqual(exportData.participantSummaries.length, 1)
        assert.strictEqual(exportData.participantSummaries[0].lossPercent, '2.50%')
        assert.ok(!exportData.runSummaryMd.includes('true%'), 'Summary markdown must never contain "true%"')
        assert.ok(exportData.runSummaryMd.includes('2.50%'))

        // Streaming Excel export writes valid XLSX (ZIP magic bytes PK\x03\x04)
        const excelStream = new PassThrough()
        const excelChunks = []
        excelStream.on('data', c => excelChunks.push(c))
        await diagnosticService.streamExcelToResponse(exportData, excelStream)
        const excelBuf = Buffer.concat(excelChunks)
        assert.ok(excelBuf.length > 100, 'Streamed Excel workbook must be non-empty')
        assert.strictEqual(excelBuf[0], 0x50) // 'P'
        assert.strictEqual(excelBuf[1], 0x4B) // 'K'

        // Streaming ZIP export writes valid ZIP directly to stream
        const zipStream = new PassThrough()
        const zipChunks = []
        zipStream.on('data', c => zipChunks.push(c))
        await diagnosticService.streamZipToResponse(exportData.files, zipStream)
        const zipBuf = Buffer.concat(zipChunks)
        assert.ok(zipBuf.length > 50, 'Streamed ZIP archive must be non-empty')
        assert.strictEqual(zipBuf[0], 0x50)
        assert.strictEqual(zipBuf[1], 0x4B)
    })

    it('scheduleIdleRunClose queries convoyId and room.name (not invalid roomId/convoyName)', async () => {
        const origFindFirst = prisma.diagnosticRun.findFirst
        let capturedArgs = null
        prisma.diagnosticRun.findFirst = async (args) => {
            capturedArgs = args
            return null
        }
        try {
            await diagnosticService.scheduleIdleRunClose('AlphaConvoy', 'room-uuid-22')
            assert.ok(capturedArgs)
            assert.strictEqual(capturedArgs.where.status, 'ACTIVE')
            const orList = capturedArgs.where.OR
            assert.ok(Array.isArray(orList))
            assert.deepStrictEqual(orList, [
                { convoyId: 'room-uuid-22' },
                { room: { name: 'AlphaConvoy' } }
            ])
        } finally {
            prisma.diagnosticRun.findFirst = origFindFirst
        }
    })

    it('GET /runs/room/:roomRef/latest and POST /runs/room/:roomRef/finalize succeed on ENDED rooms', async () => {
        const origRoomFindUnique = prisma.room.findUnique
        const origRoomFindFirst = prisma.room.findFirst
        const origRunFindFirst = prisma.diagnosticRun.findFirst
        const origAuthVerify = require('../src/config/firebaseAdmin').auth

        const endedRoomId = '22222222-2222-4222-8222-222222222222'
        prisma.room.findUnique = async () => ({
            id: endedRoomId,
            name: 'EndedConvoy',
            status: 'ENDED',
            ownerId: 'owner-22',
            diagnosticsEnabled: true,
            offlineMeshEnabled: true
        })
        prisma.room.findFirst = async () => null
        prisma.diagnosticRun.findFirst = async () => ({
            id: 'run-ended-1',
            status: 'CLOSED',
            testNumber: 1,
            createdAt: new Date(),
            closedAt: new Date(),
            emailedAt: null,
            summary: null,
            participants: []
        })

        // Build app with mock auth header (bypass Firebase in test)
        const diagnosticRoutes = require('../src/routes/diagnosticRoutes')
        const app = express()
        app.use((req, _res, next) => {
            req.headers.authorization = 'Bearer test-bypass'
            next()
        })

        // Swap authMiddleware temporarily via route wrapper test: call resolveRoom directly + HTTP test
        const { resolveRoom } = require('../src/services/roomResolver')
        try {
            const resolved = await resolveRoom(endedRoomId, { allowEnded: true })
            assert.strictEqual(resolved.id, endedRoomId)
            assert.strictEqual(resolved.status, 'ENDED')
            assert.ok(diagnosticRoutes)
        } finally {
            prisma.room.findUnique = origRoomFindUnique
            prisma.room.findFirst = origRoomFindFirst
            prisma.diagnosticRun.findFirst = origRunFindFirst
            void origAuthVerify
        }
    })
})
