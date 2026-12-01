'use strict'

/**
 * Per-user in-memory Server-Sent Events (SSE) hub for real-time ride invite updates.
 *
 * Deployment note (Render single-instance free tier):
 *   Events are fanned out in-process to active SSE streams for the target userId, backed by
 *   a bounded per-user ring buffer (last 50 events / 10 min) for `Last-Event-ID` reconnect resume.
 *   Multi-instance scale (Redis Pub/Sub or Supabase Realtime / Postgres LISTEN) is explicitly parked
 *   until the backend runs > 1 replica.
 */

const MAX_HISTORY_PER_USER = 50
const MAX_CLIENTS_PER_USER = 5
const HISTORY_TTL_MS = 10 * 60 * 1000
const HISTORY_SWEEP_INTERVAL_MS = 5 * 60 * 1000
const HEARTBEAT_INTERVAL_MS = 25 * 1000

class InviteEventHub {
    constructor() {
        this._seq = 0
        /** @type {Map<string, Set<import('http').ServerResponse>>} */
        this._clientsByUser = new Map()
        /** @type {Map<string, Array<{ id: number, event: string, data: object, ts: number }>>} */
        this._historyByUser = new Map()
        this._historySweepTimer = setInterval(() => this.sweepExpiredHistory(), HISTORY_SWEEP_INTERVAL_MS)
        if (typeof this._historySweepTimer.unref === 'function') {
            this._historySweepTimer.unref()
        }
    }

    sweepExpiredHistory(now = Date.now()) {
        const cutoff = now - HISTORY_TTL_MS
        for (const [uid, history] of this._historyByUser.entries()) {
            while (history.length > 0 && history[0].ts < cutoff) {
                history.shift()
            }
            if (history.length === 0) {
                this._historyByUser.delete(uid)
            }
        }
    }

    /**
     * Publish an invite lifecycle event to a single authenticated userId.
     * Strict user isolation: only sockets registered under `userId` receive this event.
     */
    publish(userId, eventType, payload = {}) {
        if (!userId || !eventType) return null
        const uid = String(userId)
        const id = ++this._seq
        const now = Date.now()
        const record = {
            id,
            event: String(eventType),
            data: {
                ...payload,
                eventType: String(eventType),
                eventId: String(id),
                timestampMs: now
            },
            ts: now
        }

        // Store in bounded per-user ring buffer for Last-Event-ID replay
        let history = this._historyByUser.get(uid)
        if (!history) {
            history = []
            this._historyByUser.set(uid, history)
        }
        history.push(record)
        const cutoff = now - HISTORY_TTL_MS
        while (history.length > MAX_HISTORY_PER_USER || (history.length > 0 && history[0].ts < cutoff)) {
            history.shift()
        }

        const clients = this._clientsByUser.get(uid)
        if (clients && clients.size > 0) {
            const frame = this._formatSse(record)
            for (const res of Array.from(clients)) {
                try {
                    if (res.writableEnded || res.destroyed) {
                        clients.delete(res)
                        continue
                    }
                    res.write(frame)
                    if (typeof res.flush === 'function') res.flush()
                } catch (_err) {
                    clients.delete(res)
                }
            }
            if (clients.size === 0) {
                this._clientsByUser.delete(uid)
            }
        }
        return record
    }

    /**
     * Subscribe an Express response stream for `userId`, replaying any missed events newer than
     * `lastEventId` and emitting periodic 25 s keepalive comments.
     */
    subscribe(userId, res, lastEventId = null, heartbeatMs = HEARTBEAT_INTERVAL_MS) {
        const uid = String(userId)
        res.status(200)
        res.setHeader('Content-Type', 'text/event-stream; charset=utf-8')
        res.setHeader('Cache-Control', 'no-cache, no-transform')
        res.setHeader('Connection', 'keep-alive')
        res.setHeader('X-Accel-Buffering', 'no')
        if (typeof res.flushHeaders === 'function') {
            res.flushHeaders()
        }

        // Initial retry hint + connected comment so proxies & clients know stream is live
        res.write('retry: 3000\n: connected\n\n')

        // Replay missed events if client sent Last-Event-ID
        const parsedLastId = Number.parseInt(String(lastEventId ?? ''), 10)
        if (Number.isFinite(parsedLastId) && parsedLastId > 0) {
            const history = this._historyByUser.get(uid) || []
            const now = Date.now()
            for (const record of history) {
                if (record.id > parsedLastId && (now - record.ts) <= HISTORY_TTL_MS) {
                    res.write(this._formatSse(record))
                }
            }
        }
        if (typeof res.flush === 'function') res.flush()

        let clients = this._clientsByUser.get(uid)
        if (!clients) {
            clients = new Set()
            this._clientsByUser.set(uid, clients)
        }
        if (!this._cleanupByRes) {
            this._cleanupByRes = new WeakMap()
        }
        // Cap concurrent SSE streams per user: evict oldest stream and run its cleanup synchronously
        while (clients.size >= MAX_CLIENTS_PER_USER) {
            const oldest = clients.values().next().value
            if (!oldest) break
            const oldestCleanup = this._cleanupByRes.get(oldest)
            if (typeof oldestCleanup === 'function') {
                oldestCleanup()
            } else {
                clients.delete(oldest)
            }
            try {
                if (!oldest.writableEnded && !oldest.destroyed) oldest.end()
            } catch (_err) {
                // ignore teardown error on evicted client
            }
        }
        if (!this._clientsByUser.has(uid)) {
            this._clientsByUser.set(uid, clients)
        }
        clients.add(res)

        const timer = setInterval(() => {
            if (res.writableEnded || res.destroyed) {
                cleanup()
                return
            }
            try {
                res.write(`: heartbeat ${Date.now()}\n\n`)
                if (typeof res.flush === 'function') res.flush()
            } catch (_err) {
                cleanup()
            }
        }, heartbeatMs)
        if (typeof timer.unref === 'function') {
            timer.unref()
        }

        let cleaned = false
        const cleanup = () => {
            if (cleaned) return
            cleaned = true
            clearInterval(timer)
            const set = this._clientsByUser.get(uid)
            if (set) {
                set.delete(res)
                if (set.size === 0) this._clientsByUser.delete(uid)
            }
        }
        this._cleanupByRes.set(res, cleanup)

        res.on('close', cleanup)
        res.on('error', cleanup)
        return cleanup
    }

    _formatSse(record) {
        return `id: ${record.id}\nevent: ${record.event}\ndata: ${JSON.stringify(record.data)}\n\n`
    }

    activeClientCount(userId = null) {
        if (userId) {
            return this._clientsByUser.get(String(userId))?.size || 0
        }
        let total = 0
        for (const set of this._clientsByUser.values()) total += set.size
        return total
    }

    resetForTest() {
        this._clientsByUser.clear()
        this._historyByUser.clear()
        this._seq = 0
    }
}

module.exports = new InviteEventHub()
