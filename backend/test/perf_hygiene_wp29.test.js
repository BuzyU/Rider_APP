'use strict'

const { describe, it, beforeEach, afterEach } = require('node:test')
const assert = require('node:assert/strict')

const cacheService = require('../src/services/cacheService')
const prisma = require('../src/db')
const { sweepStaleRooms } = require('../src/services/roomSweeper')

describe('WP-29: CacheService true LRU + delPrefix', () => {
    let origMaxSize

    beforeEach(() => {
        origMaxSize = cacheService.maxSize
        cacheService.clear()
    })

    afterEach(() => {
        cacheService.maxSize = origMaxSize
        cacheService.clear()
    })

    it('evicts the least-recently-used key rather than oldest-inserted key', () => {
        cacheService.maxSize = 3
        cacheService.set('a', 1, 60000)
        cacheService.set('b', 2, 60000)
        cacheService.set('c', 3, 60000)

        // Touch 'a' so 'b' becomes least-recently-used
        assert.equal(cacheService.get('a'), 1)

        // Inserting 'd' must evict 'b', preserving 'a', 'c', 'd'
        cacheService.set('d', 4, 60000)

        assert.equal(cacheService.get('b'), null)
        assert.equal(cacheService.get('a'), 1)
        assert.equal(cacheService.get('c'), 3)
        assert.equal(cacheService.get('d'), 4)
    })

    it('refreshing an existing key does not evict another entry at capacity', () => {
        cacheService.maxSize = 2
        cacheService.set('k1', 'v1', 60000)
        cacheService.set('k2', 'v2', 60000)

        cacheService.set('k1', 'v1-updated', 60000)
        assert.equal(cacheService.get('k1'), 'v1-updated')
        assert.equal(cacheService.get('k2'), 'v2')
    })

    it('delPrefix deletes only keys with matching prefix', () => {
        cacheService.set('lobby_status:r1:u1', { a: 1 }, 60000)
        cacheService.set('lobby_status:r1:u2', { a: 2 }, 60000)
        cacheService.set('lobby_status:r2:u1', { a: 3 }, 60000)

        const removed = cacheService.delPrefix('lobby_status:r1:')
        assert.equal(removed, 2)
        assert.equal(cacheService.get('lobby_status:r1:u1'), null)
        assert.equal(cacheService.get('lobby_status:r2:u1').a, 3)
    })
})

describe('WP-29: roomSweeper overlap guard', () => {
    let origFindMany

    beforeEach(() => {
        origFindMany = prisma.room.findMany
    })

    afterEach(() => {
        prisma.room.findMany = origFindMany
    })

    it('skips overlapping sweepStaleRooms invocation and releases lock on completion', async () => {
        let findManyCalls = 0
        let releaseFirstCall
        const firstCallGate = new Promise((resolve) => {
            releaseFirstCall = resolve
        })

        prisma.room.findMany = async () => {
            findManyCalls++
            if (findManyCalls === 1) {
                await firstCallGate
            }
            return []
        }

        const firstSweep = sweepStaleRooms({ roomServiceClient: {} })
        // Yield microtask so first sweep enters findMany
        await Promise.resolve()

        const overlappingResult = await sweepStaleRooms({ roomServiceClient: {} })
        assert.deepEqual(overlappingResult, [])
        assert.equal(findManyCalls, 1)

        releaseFirstCall()
        await firstSweep

        // Subsequent sweep after completion must run normally
        const callsBeforeSecond = findManyCalls
        await sweepStaleRooms({ roomServiceClient: {} })
        assert.ok(findManyCalls > callsBeforeSecond)
    })
})
