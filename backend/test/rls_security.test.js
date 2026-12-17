'use strict'

const { describe, it, before, after } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')
const { execSync } = require('child_process')
const { Client } = require('pg')
const EmbeddedPostgresPkg = require('embedded-postgres')
const EmbeddedPostgres = EmbeddedPostgresPkg.default || EmbeddedPostgresPkg

const CORE_TABLES = [
    'User',
    'DeviceToken',
    'Friendship',
    'Room',
    'RoomJoinToken',
    'RideInvite',
    'RideSession',
    'ConvoyEvent',
    'EmergencyAlert',
    'DiagnosticRun',
    'DiagnosticParticipant',
    'DiagnosticBatch',
    'RideCreateRequest',
    'admin_settings'
]

describe('WP-07: Idempotent RLS and anon/authenticated privilege revocation', { timeout: 120000 }, () => {
    const testPort = 5443
    const testDataDir = path.join(__dirname, '../.pg_data_wp07_rls_test')
    const dbUrl = `postgresql://postgres:password@localhost:${testPort}/ridervoice_wp07`
    const migrationPath = path.join(__dirname, '../prisma/migrations/20261212_enable_rls_core_tables/migration.sql')
    let pg
    let client

    before(async () => {
        if (fs.existsSync(testDataDir)) {
            fs.rmSync(testDataDir, { recursive: true, force: true })
        }
        pg = new EmbeddedPostgres({
            databaseDir: testDataDir,
            user: 'postgres',
            password: 'password',
            port: testPort,
            persistent: false
        })
        await pg.initialise()
        await pg.start()
        await pg.createDatabase('ridervoice_wp07')

        execSync('npx prisma db push --skip-generate --accept-data-loss', {
            cwd: path.join(__dirname, '..'),
            env: { ...process.env, DATABASE_URL: dbUrl, DIRECT_URL: dbUrl },
            stdio: 'pipe'
        })

        client = new Client({
            host: 'localhost',
            port: testPort,
            user: 'postgres',
            password: 'password',
            database: 'ridervoice_wp07'
        })
        await client.connect()

        // Create Supabase-style anon and authenticated roles and grant them access first (simulating vulnerable default)
        await client.query(`CREATE ROLE anon NOLOGIN;`)
        await client.query(`CREATE ROLE authenticated NOLOGIN;`)
        await client.query(`GRANT USAGE ON SCHEMA public TO anon, authenticated;`)
        await client.query(`GRANT ALL ON ALL TABLES IN SCHEMA public TO anon, authenticated;`)

        await client.query(`INSERT INTO public."User" (id, email, handle) VALUES ('u1', 'rider@example.com', 'rider1');`)
    })

    after(async () => {
        if (client) await client.end().catch(() => {})
        if (pg) await pg.stop().catch(() => {})
        if (process.platform === 'win32') {
            try { execSync('taskkill /F /IM postgres.exe /T', { stdio: 'ignore' }) } catch { /* ignore */ }
        }
        if (fs.existsSync(testDataDir)) {
            try { fs.rmSync(testDataDir, { recursive: true, force: true }) } catch { /* ignore windows lock */ }
        }
    })

    it('enables RLS and revokes anon/authenticated access on all 14 core tables idempotently', async () => {
        const sql = fs.readFileSync(migrationPath, 'utf8')

        // Apply twice to prove idempotency
        await client.query(sql)
        await client.query(sql)

        // Verify relrowsecurity = true for all 14 tables
        const rlsCheck = await client.query(
            `SELECT c.relname, c.relrowsecurity
             FROM pg_class c
             JOIN pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = 'public' AND c.relname = ANY($1::text[])`,
            [CORE_TABLES]
        )
        assert.equal(rlsCheck.rows.length, CORE_TABLES.length)
        for (const row of rlsCheck.rows) {
            assert.equal(row.relrowsecurity, true, `RLS must be enabled on ${row.relname}`)
        }

        // Verify anon role gets permission denied on "User"
        await client.query('BEGIN')
        await client.query('SET LOCAL ROLE anon')
        await assert.rejects(
            () => client.query('SELECT * FROM public."User"'),
            /permission denied/i,
            'anon role must be denied SELECT on public."User"'
        )
        await client.query('ROLLBACK')

        // Verify authenticated role gets permission denied on "Room"
        await client.query('BEGIN')
        await client.query('SET LOCAL ROLE authenticated')
        await assert.rejects(
            () => client.query('SELECT * FROM public."Room"'),
            /permission denied/i,
            'authenticated role must be denied SELECT on public."Room"'
        )
        await client.query('ROLLBACK')

        // Verify superuser / Prisma owner role still reads cleanly
        const res = await client.query('SELECT id, handle FROM public."User" WHERE id = $1', ['u1'])
        assert.equal(res.rows.length, 1)
        assert.equal(res.rows[0].handle, 'rider1')
    })
})
