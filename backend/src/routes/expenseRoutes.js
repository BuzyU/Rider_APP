'use strict'

const { randomUUID } = require('node:crypto')
const express = require('express')
const prisma = require('../db')

const router = express.Router()
const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value)
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const text = (value, max) => typeof value === 'string' && value.trim() && value.length <= max && !value.includes('\0')
const money = value => Number.isSafeInteger(value) && value > 0 && value <= 99999999999
const only = (value, fields) => object(value) && Object.keys(value).every(k => fields.includes(k))

function validGroup(group) {
    if (!only(group, ['id', 'name', 'rideId', 'riders', 'entries']) || !uuid(group.id) ||
        !text(group.name, 60) || (group.rideId != null && !text(group.rideId, 128))) return false
    const { riders, entries } = group
    if (!Array.isArray(riders) || riders.length < 2 || riders.length > 100 ||
        !riders.every(name => text(name, 40)) ||
        new Set(riders.map(name => name.trim().toLowerCase())).size !== riders.length) return false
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

// A missing known group is a local deletion only when explicitly listed in remove.
// A changed server revision wins over a stale edit. The client retains a local conflict copy.
router.post('/sync', async (req, res) => {
    const ownerId = req.user.uid
    if (req.get('X-Rider-Id') !== ownerId) return res.sendStatus(403)
    const { known, changes, remove } = req.body || {}
    if (!object(known) || !Object.entries(known).every(([id, rev]) => uuid(id) && uuid(rev)) ||
        !Array.isArray(changes) || !changes.every(validGroup) ||
        !Array.isArray(remove) || !remove.every(id => uuid(id) && known[id]) ||
        changes.length + remove.length > 250 ||
        new Set([...changes.map(g => g.id), ...remove]).size !== changes.length + remove.length) {
        return res.status(400).json({ error: 'Invalid expense groups' })
    }
    try {
        const result = await prisma.$transaction(async tx => {
            const groups = tx.expenseGroup
            const rows = await groups.findMany({ where: { ownerId }, select: { id: true, revision: true } })
            const versions = Object.fromEntries(rows.map(row => [row.id, row.revision]))
            const pull = rows.filter(row => row.revision !== known[row.id]).map(row => row.id)
            const incoming = pull.length ? await groups.findMany({
                where: { ownerId, id: { in: pull } }, select: { payload: true }
            }) : []
            for (const id of remove) {
                if (versions[id] !== known[id]) continue
                await groups.delete({ where: { ownerId_id: { ownerId, id } } })
                delete versions[id]
            }
            for (const payload of changes) {
                const { id } = payload
                if (versions[id] !== known[id]) continue
                const revision = randomUUID()
                if (versions[id]) {
                    await groups.update({ where: { ownerId_id: { ownerId, id } }, data: { revision, payload } })
                } else {
                    await groups.create({ data: { ownerId, id, revision, payload } })
                }
                versions[id] = revision
            }
            return { versions, incoming: incoming.map(row => row.payload) }
        }, { isolationLevel: 'RepeatableRead' })
        res.set('Cache-Control', 'no-store').json(result)
    } catch (error) {
        if (['P2002', 'P2034', 'P2025'].includes(error.code)) return res.sendStatus(409)
        res.status(503).json({ error: 'Expense sync unavailable' })
    }
})

module.exports = router
