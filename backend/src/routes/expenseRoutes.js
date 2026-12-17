'use strict'

const { randomUUID } = require('node:crypto')
const express = require('express')
const prisma = require('../db')
const inviteEventHub = require('../services/inviteEventHub')
const notifications = require('../services/notificationService')

const router = express.Router()
const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value)
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const text = (value, max) => typeof value === 'string' && value.trim() && value.length <= max && !value.includes('\0')
const money = value => Number.isSafeInteger(value) && value > 0 && value <= 99999999999
const only = (value, fields) => object(value) && Object.keys(value).every(k => fields.includes(k))

function validGroup(group) {
    if (!only(group, ['id', 'name', 'rideId', 'riders', 'entries', 'memberIds']) || !uuid(group.id) ||
        !text(group.name, 60) || (group.rideId != null && !text(group.rideId, 128))) return false
    const { riders, entries } = group
    if (!Array.isArray(riders) || riders.length < 2 || riders.length > 100 ||
        !riders.every(name => text(name, 40)) ||
        new Set(riders.map(name => name.trim().toLowerCase())).size !== riders.length) return false
    if ('memberIds' in group) {
        const ids = group.memberIds
        if (!Array.isArray(ids) || ids.length !== riders.length || ids[0] !== '' ||
            !ids.every(id => id === '' || text(id, 128)) ||
            new Set(ids.filter(Boolean)).size !== ids.filter(Boolean).length) return false
    }
    const rider = i => Number.isInteger(i) && i >= 0 && i < riders.length
    return Array.isArray(entries) && entries.length <= 5000 && entries.every(e => {
        if (!object(e) || !Number.isSafeInteger(e.time) || e.time < 0 || !money(e.amount)) return false
        if (e.type === 'payment') {
            return only(e, ['type', 'time', 'amount', 'from', 'to']) && rider(e.from) && rider(e.to) && e.from !== e.to
        }
        if (!only(e, ['type', 'time', 'amount', 'title', 'mode', 'payer', 'shares', 'extras']) ||
            e.type !== 'bill' || !text(e.title, 80) || !rider(e.payer) ||
            !['EQUAL', 'EXACT', 'EXTRAS'].includes(e.mode) || !object(e.shares) || !object(e.extras)) return false
        const ids = Object.keys(e.shares)
        if (!ids.every(i => String(Number(i)) === i && rider(Number(i)) && money(e.shares[i])) ||
            ids.reduce((sum, i) => sum + e.shares[i], 0) !== e.amount) return false
        if (!Object.entries(e.extras).every(([i, extra]) =>
            e.mode === 'EXTRAS' && money(extra) && extra < e.shares[i])) return false
        if (e.mode === 'EXACT') return true
        const shared = e.amount - Object.values(e.extras).reduce((sum, extra) => sum + extra, 0)
        return ids.every((id, i) => e.shares[id] === Math.floor(shared / ids.length) +
            (i < shared % ids.length ? 1 : 0) + (e.extras[id] || 0))
    })
}

// Handle strings alone never grant access. Each shared slot is tied to a confirmed friend UID.
async function friendsOf(db, uid) {
    const links = await db.friendship.findMany({
        where: { status: 'ACCEPTED', OR: [{ requesterId: uid }, { addresseeId: uid }] },
        select: { requesterId: true, addresseeId: true }
    })
    return new Set(links.map(l => l.requesterId === uid ? l.addresseeId : l.requesterId))
}

const members = payload => (payload?.memberIds || []).filter(Boolean)
const sender = profile => profile?.handle ? '@' + profile.handle.replace(/^@/, '') : profile?.displayName || 'Rider'

router.get('/shared', async (req, res) => {
    const uid = req.user.uid
    if (req.get('X-Rider-Id') !== uid) return res.sendStatus(403)
    try {
        const friends = await friendsOf(prisma, uid)
        const rows = await prisma.expenseGroup.findMany({
            where: { ownerId: { in: [...friends] }, payload: { path: ['memberIds'], array_contains: [uid] } },
            select: { ownerId: true, owner: { select: { handle: true, displayName: true } }, payload: true },
            orderBy: { updatedAt: 'desc' }
        })
        const shared = rows.map(({ ownerId, owner, payload }) => {
            const { id, name, riders, entries, memberIds } = payload
            // No owner ride ID, GPS link or roster UIDs in a recipient's response.
            return { id: ownerId + ':' + id, name, riders, entries, viewer: memberIds.indexOf(uid), sender: sender(owner) }
        })
        res.set('Cache-Control', 'no-store').json({ shared })
    } catch (error) {
        console.warn('[Expenses] Shared read failed', error.code || 'unavailable')
        res.status(503).json({ error: 'Shared expenses unavailable' })
    }
})

// Only send an invalidation after commit. Fetch details using the recipient's authenticated session.
function notifyRiders(events) {
    for (const [recipient, actor] of events) {
        const data = { type: 'SPLIT_UPDATED', recipient, actor, changeId: randomUUID() }
        inviteEventHub.publish(recipient, data.type, data)
        notifications.sendToUser(recipient, { data, android: { ttl: 3600000 } }).catch(() => {})
    }
}

// A missing known group is a local deletion only when explicitly listed in remove.
// A changed server revision wins over a stale edit. The client retains a local conflict copy.
router.post('/sync', async (req, res) => {
    const ownerId = req.user.uid
    if (req.get('X-Rider-Id') !== ownerId) return res.sendStatus(403)
    const { known, changes, remove, liveIds } = req.body || {}
    if (liveIds !== undefined && (!Array.isArray(liveIds) || liveIds.length > 250 || !liveIds.every(uuid))) {
        return res.sendStatus(400)
    }
    if (!object(known) || !Object.entries(known).every(([id, rev]) => uuid(id) && uuid(rev)) ||
        !Array.isArray(changes) || !changes.every(validGroup) ||
        !Array.isArray(remove) || !remove.every(id => uuid(id) && known[id]) ||
        changes.length + remove.length > 250 ||
        (liveIds && [...changes.map(g => g.id), ...remove].some(id => !liveIds.includes(id))) ||
        new Set([...changes.map(g => g.id), ...remove]).size !== changes.length + remove.length) {
        return res.status(400).json({ error: 'Invalid expense groups' })
    }
    try {
        const result = await prisma.$transaction(async tx => {
            const groups = tx.expenseGroup
            const events = new Map()
            const touched = [...remove, ...changes.map(g => g.id)]
            const previous = touched.length ? await groups.findMany({
                where: { ownerId, id: { in: touched } },
                select: { id: true, payload: true }
            }) : []
            const recipients = new Map(previous.map(g => [g.id, members(g.payload)]))
            const sharing = changes.some(g => members(g).length) || previous.some(g => members(g.payload).length)
            const friends = sharing ? await friendsOf(tx, ownerId) : new Set()
            const actor = sharing ? sender(await tx.user.findUnique({
                where: { id: ownerId }, select: { handle: true, displayName: true }
            })) : null
            const notify = id => {
                for (const uid of recipients.get(id) || []) if (friends.has(uid)) events.set(uid, actor)
            }
            const rows = await groups.findMany({ where: liveIds ? { ownerId, id: { in: liveIds } } : { ownerId }, select: { id: true, revision: true } })
            const versions = Object.fromEntries(rows.map(row => [row.id, row.revision]))
            const pull = rows.filter(row => row.revision !== known[row.id]).map(row => row.id)
            const incoming = pull.length ? await groups.findMany({
                where: { ownerId, id: { in: pull } }, select: { payload: true }
            }) : []
            for (const id of remove) {
                if (versions[id] !== known[id]) continue
                await groups.delete({ where: { ownerId_id: { ownerId, id } } })
                delete versions[id]
                notify(id)
            }
            for (const payload of changes) {
                const { id } = payload
                if (versions[id] !== known[id]) continue
                for (const uid of members(payload)) {
                    if (!friends.has(uid)) throw Object.assign(new Error('Invalid recipient'), { code: 'NOT_FRIEND' })
                    events.set(uid, actor)
                }
                notify(id)
                const revision = randomUUID()
                if (versions[id]) {
                    await groups.update({ where: { ownerId_id: { ownerId, id } }, data: { revision, payload } })
                } else {
                    await groups.create({ data: { ownerId, id, revision, payload } })
                }
                versions[id] = revision
            }
            return { versions, incoming: incoming.map(row => row.payload), events }
        }, { isolationLevel: 'RepeatableRead' })
        res.set('Cache-Control', 'no-store').json({ versions: result.versions, incoming: result.incoming })
        notifyRiders(result.events)
    } catch (error) {
        if (error.code === 'NOT_FRIEND') return res.status(403).json({ error: 'Select a current squad member' })
        if (['P2002', 'P2034', 'P2025'].includes(error.code)) return res.sendStatus(409)
        console.warn('[Expenses] Sync failed', error.code || 'unavailable')
        res.status(503).json({ error: 'Expense sync unavailable' })
    }
})

module.exports = router
