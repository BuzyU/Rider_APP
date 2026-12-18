const express = require('express')
const router = express.Router()
const prisma = require('../db')
const emailService = require('../services/emailService')

const testerIpHits = new Map()
const testerEmailHits = new Map()
const IP_WINDOW_MS = 15 * 60 * 1000
const IP_MAX_HITS = 5
const EMAIL_WINDOW_MS = 60 * 60 * 1000
const EMAIL_MAX_HITS = 2

function checkBoundedRateLimit(map, key, windowMs, maxHits) {
    const now = Date.now()
    const cutoff = now - windowMs
    const arr = (map.get(key) || []).filter(ts => ts > cutoff)
    if (arr.length >= maxHits) {
        map.set(key, arr)
        return false
    }
    arr.push(now)
    map.set(key, arr)
    if (map.size > 5000) {
        const oldestKey = map.keys().next().value
        if (oldestKey !== undefined) map.delete(oldestKey)
    }
    return true
}

router.post('/', async (req, res, next) => {
    try {
        const ip = req.ip || req.socket?.remoteAddress || 'unknown'
        if (!checkBoundedRateLimit(testerIpHits, ip, IP_WINDOW_MS, IP_MAX_HITS)) {
            return res.status(429).json({ error: 'Too many requests. Please try again later.' })
        }

        const { name, email, phone, deviceModel, motorcycleModel, experienceNotes } = req.body

        if (!name || typeof name !== 'string' || name.trim().length === 0) {
            return res.status(400).json({ error: 'Please enter your name.' })
        }

        if (!email || typeof email !== 'string' || !email.includes('@')) {
            return res.status(400).json({ error: 'Please enter a valid email address.' })
        }

        const normalizedEmail = email.trim().toLowerCase()
        const normalizedName = name.trim().slice(0, 120)

        if (!checkBoundedRateLimit(testerEmailHits, normalizedEmail, EMAIL_WINDOW_MS, EMAIL_MAX_HITS)) {
            return res.status(429).json({ error: 'Application already submitted recently. Please try again later.' })
        }

        let applicationId = null
        let alreadyRegistered = false
        try {
            const existing = await prisma.testerApplication.findFirst({
                where: { email: normalizedEmail },
                select: { id: true, status: true }
            })

            if (existing) {
                // Do NOT overwrite an existing applicant's profile on an unauthenticated request
                applicationId = existing.id
                alreadyRegistered = true
            } else {
                const created = await prisma.testerApplication.create({
                    data: {
                        name: normalizedName,
                        email: normalizedEmail,
                        phone: phone ? String(phone).trim().slice(0, 40) : null,
                        deviceModel: deviceModel ? String(deviceModel).trim().slice(0, 120) : null,
                        motorcycleModel: motorcycleModel ? String(motorcycleModel).trim().slice(0, 120) : null,
                        experienceNotes: experienceNotes ? String(experienceNotes).trim().slice(0, 1000) : null,
                        status: 'PENDING',
                        downloadCount: 1
                    },
                    select: { id: true }
                })
                applicationId = created?.id || null
            }
        } catch (dbErr) {
            console.warn('[TesterApplication] DB notice:', dbErr.message)
        }

        if (!alreadyRegistered) {
            emailService.sendTesterWelcomeEmailSafe({
                name: normalizedName,
                email: normalizedEmail,
                version: process.env.LATEST_APP_VERSION || 'v0.0.3.44',
                releasePageUrl: 'https://github.com/BuzyU/Rider_APP/releases/latest'
            })
        }

        res.status(200).json({
            success: true,
            alreadyRegistered,
            applicationId,
            message: alreadyRegistered
                ? 'Application already on file! You are on our priority waitlist.'
                : 'Application received! You are on our priority waitlist.'
        })
    } catch (error) {
        next(error)
    }
})

router.get('/health', (req, res) => {
    res.json({ status: 'ok', service: 'tester-application' })
})

router._resetRateLimitsForTest = () => {
    testerIpHits.clear()
    testerEmailHits.clear()
}

module.exports = router

