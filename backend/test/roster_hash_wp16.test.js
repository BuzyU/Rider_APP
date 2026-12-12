'use strict'

const test = require('node:test')
const assert = require('node:assert/strict')
const crypto = require('crypto')

// Verify canonical rosterHash8 matches Android ConvoyHash.computeRosterHash byte-for-byte
const lobbyRoutes = require('../src/routes/lobbyRoutes')

test('computeCanonicalRosterHash8 matches Android ConvoyHash spec vector', () => {
    assert.equal(typeof lobbyRoutes.computeCanonicalRosterHash8, 'function')
    const roomId = '11111111-2222-3333-4444-555555555555'
    const hashHex = lobbyRoutes.computeCanonicalRosterHash8(
        roomId,
        'rider_b',
        'READY',
        [{ inviteeId: 'rider_a', offlineConfigStatus: 'READY' }],
        true
    )
    assert.equal(hashHex.length, 16)

    // Independent reference calculation matching ConvoyHash.computeRosterHash:
    // 0x01 || uuid(16B) || count(1B) || [uint16BE(len) || utf8 || roleByte] sorted by UTF-8 bytes
    const sha = crypto.createHash('sha256')
    sha.update(Buffer.from([0x01]))
    sha.update(Buffer.from('11111111222233334444555555555555', 'hex'))
    sha.update(Buffer.from([2]))
    for (const id of ['rider_a', 'rider_b']) {
        const b = Buffer.from(id, 'utf8')
        const len = Buffer.alloc(2)
        len.writeUInt16BE(b.length, 0)
        sha.update(len)
        sha.update(b)
        sha.update(Buffer.from([0x01]))
    }
    const expected = sha.digest().subarray(0, 8).toString('hex')
    assert.equal(hashHex, expected)
})
