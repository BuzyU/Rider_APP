/**
 * rideRoutes.js – Phase 8 H10 fix
 *
 * H10 – /rides/sync was non-idempotent: every retry created a new row + sent email.
 * Fix: clientRideId is used as an upsert key (riderId, clientRideId unique).
 *   - First call with endTime → creates + sends email once
 *   - Retry with same clientRideId → updates only, email NOT resent
 * Legacy clients (no clientRideId) continue to use the create path.
 */

'use strict'

const express = require('express')
const prisma = require('../db')
const emailService = require('../services/emailService')

const router = express.Router()

router.post('/sync', async (req, res) => {
    try {
        const riderId = req.user.uid
        const {
            roomName, startTime, endTime, distanceKm,
            privacyState, routeJson, events,
            clientRideId   // H10 – idempotency key; device-generated UUID per ride session
        } = req.body

        if (!startTime) {
            return res.status(400).json({ error: 'Missing required fields: startTime' })
        }

        const parsedStartTime = new Date(startTime)
        const parsedEndTime = endTime ? new Date(endTime) : null
        const parsedDistance = typeof distanceKm === 'number' ? distanceKm : (distanceKm ? parseFloat(distanceKm) : 0)

        let ride
        let isFirstEndTime = false

        if (clientRideId) {
            // H10 – upsert by (riderId, clientRideId)
            const existing = await prisma.rideSession.findUnique({
                where: { riderId_clientRideId: { riderId, clientRideId } },
                select: { id: true, endTime: true }
            })

            if (existing) {
                const hadEndTime = !!existing.endTime
                isFirstEndTime = parsedEndTime != null && !hadEndTime
                await prisma.rideSession.update({
                    where: { id: existing.id },
                    data: {
                        endTime: parsedEndTime ?? existing.endTime,
                        distanceKm: parsedDistance,
                        ...(routeJson != null ? { routeJson } : {}),
                        privacyState: privacyState || 'PRIVATE'
                    }
                })
                ride = existing
            } else {
                isFirstEndTime = parsedEndTime != null
                ride = await prisma.$transaction(async (tx) => {
                    const created = await tx.rideSession.create({
                        data: {
                            riderId,
                            clientRideId,
                            roomName: roomName || null,
                            startTime: parsedStartTime,
                            endTime: parsedEndTime,
                            distanceKm: parsedDistance,
                            privacyState: privacyState || 'PRIVATE',
                            routeJson: routeJson || null
                        },
                        select: { id: true }
                    })
                    if (events && Array.isArray(events) && events.length > 0) {
                        await tx.convoyEvent.createMany({
                            data: events.map(e => ({
                                rideId: created.id,
                                type: e.eventType || 'STOP',
                                lat: typeof e.lat === 'number' ? e.lat : parseFloat(e.lat || 0),
                                lng: typeof e.lng === 'number' ? e.lng : parseFloat(e.lng || 0),
                                timestamp: e.timestamp ? new Date(e.timestamp) : new Date()
                            }))
                        })
                    }
                    return created
                })
            }
        } else {
            // No clientRideId: legacy path; always creates (pre-v0.0.3.15 clients)
            isFirstEndTime = parsedEndTime != null
            ride = await prisma.$transaction(async (tx) => {
                const created = await tx.rideSession.create({
                    data: {
                        riderId,
                        roomName: roomName || null,
                        startTime: parsedStartTime,
                        endTime: parsedEndTime,
                        distanceKm: parsedDistance,
                        privacyState: privacyState || 'PRIVATE',
                        routeJson: routeJson || null
                    },
                    select: { id: true }
                })
                if (events && Array.isArray(events) && events.length > 0) {
                    await tx.convoyEvent.createMany({
                        data: events.map(e => ({
                            rideId: created.id,
                            type: e.eventType || 'STOP',
                            lat: typeof e.lat === 'number' ? e.lat : parseFloat(e.lat || 0),
                            lng: typeof e.lng === 'number' ? e.lng : parseFloat(e.lng || 0),
                            timestamp: e.timestamp ? new Date(e.timestamp) : new Date()
                        }))
                    })
                }
                return created
            })
        }

        // H10 – send email only on first endTime (not on subsequent syncs)
        if (parsedEndTime && isFirstEndTime) {
            emailService.sendRideEndedEmailSafe({
                riderId,
                riderEmail: req.user.email,
                riderName: req.user.name,
                roomName,
                startTime: parsedStartTime,
                endTime: parsedEndTime,
                distanceKm: parsedDistance,
                privacyState,
                rideId: ride.id
            })
        }

        res.status(201).json({ success: true, rideId: ride.id })
    } catch (error) {
        console.error('Ride Sync Error:', error)
        res.status(500).json({ error: 'Internal server error during ride sync' })
    }
})

router.get('/history', async (req, res) => {
    try {
        const userId = req.user.uid
        const rawLimit = parseInt(String(req.query?.limit || '20'), 10)
        const limit = Number.isFinite(rawLimit) ? Math.min(Math.max(rawLimit, 1), 100) : 20
        const cursor = typeof req.query?.cursor === 'string' && req.query.cursor.trim()
            ? req.query.cursor.trim()
            : null
        const includeRoute = req.query?.includeRoute === 'true'

        const select = {
            id: true,
            clientRideId: true,
            riderId: true,
            startTime: true,
            endTime: true,
            distanceKm: true,
            privacyState: true,
            roomName: true
        }
        if (includeRoute) {
            select.routeJson = true
        }

        const queryArgs = {
            where: { riderId: userId },
            select,
            orderBy: [{ startTime: 'desc' }, { id: 'desc' }],
            take: limit + 1
        }
        if (cursor) {
            queryArgs.cursor = { id: cursor }
            queryArgs.skip = 1
        }

        const fetched = await prisma.rideSession.findMany(queryArgs)
        const hasMore = fetched.length > limit
        const rides = hasMore ? fetched.slice(0, limit) : fetched
        if (hasMore && rides.length > 0) {
            res.set('X-Next-Cursor', rides[rides.length - 1].id)
        }

        res.json(rides.map(r => ({
            id: r.id,
            clientRideId: r.clientRideId || null,
            riderId: r.riderId,
            startTime: r.startTime.toISOString(),
            endTime: r.endTime ? r.endTime.toISOString() : null,
            distanceKm: r.distanceKm,
            privacyState: r.privacyState,
            routeJson: includeRoute ? (r.routeJson ?? null) : null,
            roomName: r.roomName
        })))
    } catch (error) {
        console.error('Ride History Error:', error)
        res.status(500).json({ error: 'Internal server error fetching history' })
    }
})

// Tracks stay separate from lightweight history pages. Only the recording rider has access.
function ownedRide(req) {
    const id = req.params.id
    return {
        riderId: req.user.uid,
        OR: [{ clientRideId: id }, { id }]
    }
}

function validTrack(points) {
    return Array.isArray(points) && points.length >= 1 && points.length <= 12000 &&
        points.every((p, i) => Array.isArray(p) && p.length === 5 && p.every(Number.isFinite) &&
            Number.isSafeInteger(p[0]) && p[0] > 0 && (!i || points[i - 1][0] <= p[0]) &&
            Math.abs(p[1]) <= 90 && Math.abs(p[2]) <= 180 && p[3] >= 0 && p[3] <= 500 &&
            Math.abs(p[4]) <= 360)
}

router.put('/route/:id', async (req, res) => {
    const points = req.body?.points
    if (!validTrack(points)) return res.status(400).json({ error: 'Invalid track' })
    try {
        const where = { ...ownedRide(req), endTime: { not: null } }
        // A partial recording must never replace a longer private backup from another device.
        const current = await prisma.rideSession.findFirst({ where, select: { id: true, routeJson: true } })
        if (!current) return res.sendStatus(404)
        if (current.routeJson) {
            const existing = JSON.parse(current.routeJson)
            if (validTrack(existing) && existing.length > points.length) return res.sendStatus(409)
        }
        const updated = await prisma.rideSession.updateMany({
            where: { ...where, id: current.id, routeJson: current.routeJson },
            data: { routeJson: JSON.stringify(points) }
        })
        res.sendStatus(updated.count ? 204 : 409)
    } catch {
        res.sendStatus(503)
    }
})

router.get('/route/:id', async (req, res) => {
    try {
        const ride = await prisma.rideSession.findFirst({
            where: ownedRide(req), select: { routeJson: true }
        })
        if (!ride?.routeJson) return res.sendStatus(404)
        const points = JSON.parse(ride.routeJson)
        if (!validTrack(points)) return res.sendStatus(422)
        res.set('Cache-Control', 'no-store').json({ points })
    } catch {
        res.sendStatus(503)
    }
})

module.exports = router
