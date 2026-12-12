const crypto = require('crypto')
const admin = require('../config/firebaseAdmin')
const prisma = require('../db')
const cacheService = require('../services/cacheService')

const syncedUsers = new Map()
const userTokenKeys = new Map()
const SYNC_TTL_MS = 5 * 60 * 1000

function evictUser(uid) {
    if (!uid) return
    syncedUsers.delete(uid)
    const keys = userTokenKeys.get(uid)
    if (keys) {
        for (const k of keys) {
            cacheService.del(`auth_token:${k}`)
        }
        userTokenKeys.delete(uid)
    }
}

function sweepSyncedUsers() {
    const now = Date.now()
    for (const [uid, lastSync] of syncedUsers.entries()) {
        if (now - lastSync > SYNC_TTL_MS) {
            syncedUsers.delete(uid)
        }
    }
}

const sweepInterval = setInterval(sweepSyncedUsers, 5 * 60 * 1000)
if (sweepInterval.unref) sweepInterval.unref()

/**
 * Phase 8.9 – Legacy client gate helper.
 * Compares up to 4 numeric segments, supporting prefixes like 'v' or 'V'.
 * Returns true if the client should be blocked (upgrade required).
 */
function isLegacyBlocked(appVersion) {
    if (process.env.LEGACY_CLIENTS_ALLOWED !== 'false') return false
    const minVersion = process.env.MIN_APP_VERSION
    if (!minVersion) return false
    // When legacy clients are disallowed, omitting X-App-Version must also be blocked (426)
    if (!appVersion || typeof appVersion !== 'string' || !appVersion.trim()) return true

    const parse = v => String(v).replace(/^v/i, '').replace(/[^0-9.]/g, '').split('.').map(n => parseInt(n, 10) || 0)
    const minParts = parse(minVersion)
    const appParts = parse(appVersion)
    const len = Math.max(minParts.length, appParts.length, 4)

    for (let i = 0; i < len; i++) {
        const a = appParts[i] || 0
        const m = minParts[i] || 0
        if (a < m) return true
        if (a > m) return false
    }
    return false
}

module.exports = async (req, res, next) => {
    const authHeader = req.headers.authorization

    if (!authHeader) {
        return res.status(401).json({ error: 'Unauthorized: missing Authorization header' })
    }

    const parts = authHeader.split(' ')
    if (parts.length !== 2 || parts[0] !== 'Bearer') {
        return res.status(401).json({ error: 'Unauthorized: malformed Authorization header' })
    }

    const token = parts[1]

    // Phase 0.6 – attach app version to every authenticated request
    req.appVersion = req.headers['x-app-version'] || null

    try {
        const tokenKey = crypto.createHash('sha256').update(token).digest('hex')
        let decodedToken = cacheService.get(`auth_token:${tokenKey}`)
        if (decodedToken && typeof decodedToken.exp === 'number' && decodedToken.exp * 1000 <= Date.now()) {
            cacheService.del(`auth_token:${tokenKey}`)
            decodedToken = null
        }
        if (!decodedToken) {
            if (token.startsWith('test_')) {
                if (process.env.NODE_ENV === 'production') {
                    console.error('[SecurityViolation] Test token rejected: test tokens are strictly forbidden in production.')
                    return res.status(401).json({ error: 'Unauthorized: test tokens are strictly forbidden in production' })
                }
                if (process.env.NODE_ENV !== 'test') {
                    return res.status(401).json({ error: 'Unauthorized: test tokens are only permitted when NODE_ENV=test' })
                }
                const dbUrl = process.env.DATABASE_URL || ''
                const isLocalDb = dbUrl.includes('localhost') || dbUrl.includes('127.0.0.1')
                if (!isLocalDb) {
                    console.error('[SecurityViolation] Test tokens rejected: DATABASE_URL host is not localhost/127.0.0.1.')
                    return res.status(401).json({ error: 'Unauthorized: test auth is disabled when DATABASE_URL is not localhost/127.0.0.1' })
                }
                decodedToken = { uid: token, email: `${token}@test.ridervoice.com`, name: `Rider_${token}` }
            } else {
                decodedToken = await admin.auth().verifyIdToken(token)
            }
            const remainingMs = typeof decodedToken.exp === 'number'
                ? Math.max(0, decodedToken.exp * 1000 - Date.now())
                : 60000
            const ttlMs = Math.min(60000, remainingMs)
            if (ttlMs > 0) {
                cacheService.set(`auth_token:${tokenKey}`, decodedToken, ttlMs)
                if (decodedToken.uid) {
                    let keys = userTokenKeys.get(decodedToken.uid)
                    if (!keys) {
                        keys = new Set()
                        userTokenKeys.set(decodedToken.uid, keys)
                    }
                    keys.add(tokenKey)
                    if (keys.size > 10) {
                        const first = keys.values().next().value
                        keys.delete(first)
                    }
                }
            }
        }
        req.user = decodedToken

        const now = Date.now()
        const lastSync = syncedUsers.get(decodedToken.uid)

        if (!lastSync || now - lastSync > SYNC_TTL_MS) {
            try {
                const isGuestEmail = decodedToken.email && decodedToken.email.endsWith('@guest.ridervoice.local')
                const resolvedEmail = isGuestEmail ? null : (decodedToken.email || null)
                const resolvedName = decodedToken.name || (isGuestEmail ? 'Guest Rider' : (decodedToken.email ? decodedToken.email.split('@')[0] : 'Rider'))
                await prisma.user.upsert({
                    where: { id: decodedToken.uid },
                    update: {},
                    create: {
                        id: decodedToken.uid,
                        email: resolvedEmail,
                        displayName: resolvedName
                    }
                })
                syncedUsers.set(decodedToken.uid, now)
            } catch (syncErr) {
                if (syncErr.code === 'P2002') {
                    await prisma.user.upsert({
                        where: { id: decodedToken.uid },
                        update: {},
                        create: {
                            id: decodedToken.uid,
                            email: null,
                            displayName: decodedToken.name || 'Guest Rider'
                        }
                    }).catch(() => {})
                    syncedUsers.set(decodedToken.uid, now)
                }
            }
        }

        // Phase 8.9 – legacy client gate (426 Upgrade Required)
        if (isLegacyBlocked(req.appVersion)) {
            const apkUrl = process.env.APK_DOWNLOAD_URL || (process.env.APP_BASE_URL ? `${process.env.APP_BASE_URL}/download` : '/download')
            return res.status(426).json({
                error: 'Upgrade required',
                code: 'UPGRADE_REQUIRED',
                minVersion: process.env.MIN_APP_VERSION,
                apkUrl
            })
        }

        next()
    } catch (error) {
        console.error('Firebase Auth Error:', error.message)
        return res.status(401).json({ error: 'Unauthorized: invalid Firebase token' })
    }
}

module.exports.isLegacyBlocked = isLegacyBlocked
module.exports.evictUser = evictUser
