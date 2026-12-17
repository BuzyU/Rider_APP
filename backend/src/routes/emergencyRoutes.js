const express = require('express')
const router = express.Router()
const prisma = require('../db')
const notificationService = require('../services/notificationService')
const { resolveRoom, isReservedName, isMember, ResolverError } = require('../services/roomResolver')
const { riderCallsign } = require('../services/identity')

// H9 – regional emergency number fallback (replaces the old GLOBAL room SOS)
const REGIONAL_EMERGENCY = {
    IN: { number: '112', name: 'National Emergency' },
    US: { number: '911', name: 'Emergency Services' },
    default: { number: '112', name: 'Emergency Services' }
}

function getRegionalEmergency(req) {
    const rawCountry = req.headers['x-country'] || req.headers['x-country-code'] || ''
    const country = (typeof rawCountry === 'string' ? rawCountry.trim().toUpperCase() : '') || 'IN'
    return REGIONAL_EMERGENCY[country] || REGIONAL_EMERGENCY.default
}

const alertTimestamps = new Map()

function sweepAlertTimestamps() {
    const cutoff = Date.now() - 60000
    for (const [userId, history] of alertTimestamps.entries()) {
        let firstValid = 0
        while (firstValid < history.length && history[firstValid] <= cutoff) {
            firstValid++
        }
        if (firstValid >= history.length) {
            alertTimestamps.delete(userId)
        } else if (firstValid > 0) {
            alertTimestamps.set(userId, history.slice(firstValid))
        }
    }
}

const alertSweepInterval = setInterval(sweepAlertTimestamps, 2 * 60 * 1000)
if (alertSweepInterval.unref) alertSweepInterval.unref()

const emergencyRateLimiter = (req, res, next) => {
    const userId = req.user?.uid || req.ip
    const now = Date.now()
    const cutoff = now - 60000

    let history = alertTimestamps.get(userId)
    if (!history) {
        history = [now]
        alertTimestamps.set(userId, history)
        return next()
    }

    let firstValidIndex = 0
    while (firstValidIndex < history.length && history[firstValidIndex] <= cutoff) {
        firstValidIndex++
    }

    if (firstValidIndex > 0) {
        history = history.slice(firstValidIndex)
    }

    if (history.length >= 5) {
        return res.status(429).json({ error: 'Too many emergency alerts. Maximum 5 per minute.' })
    }

    history.push(now)
    alertTimestamps.set(userId, history)
    next()
}

router.post('/alert', emergencyRateLimiter, async (req, res, next) => {
    const userId = req.user.uid
    const { roomName, lat, lng } = req.body
    const clientAlertId = typeof req.body.clientAlertId === 'string' && /^[A-Za-z0-9-]{8,64}$/.test(req.body.clientAlertId)
        ? req.body.clientAlertId
        : null
    // C3 - GLOBAL or missing room: return 200 with sent: false and regional emergency number
    if (!roomName || isReservedName(roomName)) {
        const emergency = getRegionalEmergency(req)
        return res.status(200).json({
            sent: false,
            reason: 'NO_ACTIVE_RIDE',
            emergencyNumber: emergency.number,
            emergencyName: emergency.name,
            message: 'No active convoy. Call your local emergency number immediately.',
            recipientsCount: 0
        })
    }

    try {
        // C3.1 - Resolve room allowing ENDED with 120s grace
        const room = await resolveRoom(roomName, {
            allowEnded: true,
            select: {
                id: true,
                name: true,
                status: true,
                endedAt: true,
                ownerId: true,
                invites: {
                    where: { status: 'ACCEPTED' },
                    select: { inviteeId: true }
                }
            }
        })

        // Check if room ended beyond 120s grace period
        if (room.status === 'ENDED') {
            const endedAtMs = room.endedAt ? new Date(room.endedAt).getTime() : 0
            if (Date.now() - endedAtMs > 120 * 1000) {
                return res.status(410).json({ error: 'This convoy has ended', code: 'ROOM_ENDED' })
            }
        }

        // C3.2 - Authorization: sender must be owner or ACCEPTED member (including during 120s grace window)
        const isOwner = room.ownerId === userId
        const isAccepted = (Array.isArray(room.invites) && room.invites.some(inv => inv.inviteeId === userId))
            ? true
            : await isMember(room.id, userId, { allowEnded: true })
        if (!isOwner && !isAccepted) {
            return res.status(403).json({ error: 'Only convoy members can trigger emergency alerts', code: 'NOT_A_MEMBER' })
        }

        const recipientIds = new Set()
        if (room.ownerId !== userId) {
            recipientIds.add(room.ownerId)
        }
        const invites = Array.isArray(room.invites) ? room.invites : []
        for (let i = 0; i < invites.length; i++) {
            const inviteeId = invites[i].inviteeId
            if (inviteeId && inviteeId !== userId) {
                recipientIds.add(inviteeId)
            }
        }

        const recipientList = Array.from(recipientIds)
        const hasLat = lat !== undefined && lat !== null && lat !== ''
        const hasLng = lng !== undefined && lng !== null && lng !== ''
        const parsedLat = hasLat ? Number(lat) : null
        const parsedLng = hasLng ? Number(lng) : null
        if ((hasLat && (!Number.isFinite(parsedLat) || parsedLat < -90 || parsedLat > 90)) ||
            (hasLng && (!Number.isFinite(parsedLng) || parsedLng < -180 || parsedLng > 180))) {
            return res.status(400).json({ error: 'Invalid GPS coordinates', code: 'INVALID_COORDINATES' })
        }

        const senderUser = typeof prisma.user?.findUnique === 'function' ? await prisma.user.findUnique({
            where: { id: userId },
            select: { handle: true, displayName: true }
        }).catch(() => null) : null
        const senderName = riderCallsign(senderUser || { id: userId })

        let alertId = null
        if (clientAlertId && typeof prisma.emergencyAlert?.findFirst === 'function') {
            const prior = await prisma.emergencyAlert.findFirst({
                where: { senderId: userId, clientAlertId },
                select: { id: true, status: true, recipients: true }
            }).catch(() => null)
            if (prior) {
                return res.status(200).json({
                    sent: prior.status === 'DELIVERED' || prior.status === 'SENT',
                    alertId: prior.id,
                    duplicate: true,
                    recipientsCount: Array.isArray(prior.recipients) ? prior.recipients.length : 0
                })
            }
        }
        if (typeof prisma.emergencyAlert?.create === 'function') {
            const alert = await prisma.emergencyAlert.create({
                data: {
                    senderId: userId,
                    roomId: room.id,
                    roomName: room.name,
                    lat: parsedLat,
                    lng: parsedLng,
                    recipients: recipientList,
                    status: 'SENT',
                    ...(clientAlertId ? { clientAlertId } : {})
                },
                select: { id: true }
            }).catch(async err => {
                if (err && err.code === 'P2002' && clientAlertId) {
                    const dup = await prisma.emergencyAlert.findFirst({ where: { senderId: userId, clientAlertId }, select: { id: true } }).catch(() => null)
                    if (dup) return { id: dup.id, __dup: true }
                }
                console.warn('[Emergency] Alert create warning:', err.message)
                return null
            })
            if (alert && alert.__dup) {
                return res.status(200).json({ sent: true, alertId: alert.id, duplicate: true, recipientsCount: recipientList.length })
            }
            alertId = alert?.id || null
        }

        if (recipientList.length === 0) {
            return res.status(200).json({
                sent: false,
                reason: 'NO_RECIPIENTS',
                alertId,
                recipientsCount: 0,
                delivered: 0,
                undeliverable: 0
            })
        }

        const alertDelivery = await notificationService.sendEmergencyAlert(
            recipientList,
            'SOS',
            parsedLat,
            parsedLng,
            userId,
            senderName,
            room.name,
            alertId
        ).catch(err => {
            console.error('[Emergency] sendEmergencyAlert error:', err.message)
            return { sent: false, recipientsCount: recipientList.length, delivered: 0, undeliverable: recipientList.length }
        })

        const wasDelivered = (alertDelivery?.delivered || 0) > 0

        if (alertId && typeof prisma.emergencyAlert?.update === 'function') {
            await prisma.emergencyAlert.update({
                where: { id: alertId },
                data: { status: wasDelivered ? 'DELIVERED' : 'FAILED_DELIVERY' }
            }).catch(() => null)
        }

        res.status(200).json({
            sent: wasDelivered,
            alertId,
            recipientsCount: recipientList.length,
            delivered: alertDelivery?.delivered ?? 0,
            undeliverable: alertDelivery?.undeliverable ?? 0
        })
    } catch (error) {
        if (error instanceof ResolverError) {
            return res.status(error.status).json({ error: error.message, code: error.code })
        }
        next(error)
    }
})

router.post('/cancel', async (req, res, next) => {
    const userId = req.user?.uid
    const { roomName, alertId, reason } = req.body
    const cancelReason = reason || 'FALSE_ALARM'
    try {
        let notifyRecipients = []
        let notifyRoomName = roomName || ''
        let notifyAlertId = alertId || ''
        let notifyLkRoomName = null

        if (alertId) {
            const alert = await prisma.emergencyAlert.findUnique({
                where: { id: alertId }
            })
            if (!alert) return res.status(404).json({ error: 'Alert not found' })

            let canCancel = (alert.senderId === userId)
            let room = null
            if (alert.roomId && typeof prisma.room?.findUnique === 'function') {
                room = await prisma.room.findUnique({
                    where: { id: alert.roomId },
                    select: { id: true, name: true, lkRoomName: true, ownerId: true }
                }).catch(() => null)
                if (!canCancel && room?.ownerId === userId) canCancel = true
            }

            if (!canCancel) {
                return res.status(403).json({ error: 'Forbidden: Only the alert sender or room host can cancel this alert' })
            }

            await prisma.emergencyAlert.update({
                where: { id: alertId },
                data: { status: 'CANCELLED' }
            })
            notifyRecipients = Array.isArray(alert.recipients) ? alert.recipients.filter(id => id && id !== userId) : []
            notifyRoomName = alert.roomName || room?.name || notifyRoomName
            notifyAlertId = alert.id
            notifyLkRoomName = room?.lkRoomName || null
        } else if (roomName && userId) {
            const activeAlerts = typeof prisma.emergencyAlert?.findMany === 'function'
                ? await prisma.emergencyAlert.findMany({
                    where: { roomName, senderId: userId, status: { not: 'CANCELLED' } },
                    select: { id: true, recipients: true, roomId: true }
                }).catch(() => [])
                : []

            await prisma.emergencyAlert.updateMany({
                where: { roomName: roomName, senderId: userId },
                data: { status: 'CANCELLED' }
            })

            const recSet = new Set()
            for (const a of activeAlerts) {
                if (!notifyAlertId && a.id) notifyAlertId = a.id
                if (Array.isArray(a.recipients)) {
                    for (const rid of a.recipients) {
                        if (rid && rid !== userId) recSet.add(rid)
                    }
                }
            }
            if (recSet.size === 0 && !isReservedName(roomName)) {
                const room = await resolveRoom(roomName, {
                    allowEnded: true,
                    select: {
                        id: true,
                        name: true,
                        lkRoomName: true,
                        ownerId: true,
                        invites: { where: { status: 'ACCEPTED' }, select: { inviteeId: true } }
                    }
                }).catch(() => null)
                if (room) {
                    notifyRoomName = room.name || notifyRoomName
                    notifyLkRoomName = room.lkRoomName || null
                    if (room.ownerId && room.ownerId !== userId) recSet.add(room.ownerId)
                    for (const inv of (room.invites || [])) {
                        if (inv.inviteeId && inv.inviteeId !== userId) recSet.add(inv.inviteeId)
                    }
                }
            }
            notifyRecipients = Array.from(recSet)
        } else {
            return res.status(400).json({ error: 'alertId or roomName is required' })
        }

        if (notifyRecipients.length > 0 && typeof notificationService.sendEmergencyCancelled === 'function') {
            const senderUser = typeof prisma.user?.findUnique === 'function'
                ? await prisma.user.findUnique({ where: { id: userId }, select: { handle: true, displayName: true } }).catch(() => null)
                : null
            const senderName = riderCallsign(senderUser || { id: userId })
            await notificationService.sendEmergencyCancelled(
                notifyRecipients,
                notifyRoomName,
                notifyAlertId,
                senderName,
                cancelReason
            ).catch(err => console.warn('[Emergency] sendEmergencyCancelled warning:', err.message))
        }

        if (notifyLkRoomName && process.env.LIVEKIT_URL && process.env.LIVEKIT_API_KEY && process.env.LIVEKIT_API_SECRET) {
            try {
                const { RoomServiceClient, DataPacket_Kind } = require('livekit-server-sdk')
                const client = new RoomServiceClient(
                    process.env.LIVEKIT_URL.replace(/^wss:/, 'https:').replace(/^ws:/, 'http:'),
                    process.env.LIVEKIT_API_KEY,
                    process.env.LIVEKIT_API_SECRET
                )
                const dataPayload = Buffer.from(JSON.stringify({
                    type: 'EMERGENCY_CANCELLED',
                    alertId: notifyAlertId,
                    roomName: notifyRoomName,
                    senderId: userId,
                    reason: cancelReason
                }))
                await client.sendData(notifyLkRoomName, dataPayload, DataPacket_Kind?.RELIABLE ?? 0).catch(() => {})
            } catch { /* non-fatal LiveKit cancel broadcast */ }
        }

        res.status(200).json({ cancelled: true, reason: cancelReason, notifiedCount: notifyRecipients.length })
    } catch (error) {
        next(error)
    }
})

module.exports = router
