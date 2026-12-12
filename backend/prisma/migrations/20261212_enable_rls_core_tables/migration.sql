-- WP-07: Idempotent Supabase Row Level Security (RLS) & PostgREST Role Privilege Revocation
-- Locks down all 14 core backend/admin tables so the public Supabase `anon` and `authenticated`
-- roles cannot read PII/GPS or mutate roles via PostgREST. Prisma (`postgres` / `service_role`)
-- continues to operate normally because table owners and `service_role` bypass RLS.

DO $$
DECLARE
    tbl TEXT;
    core_tables TEXT[] := ARRAY[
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
    ];
    has_anon BOOLEAN;
    has_authenticated BOOLEAN;
BEGIN
    SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') INTO has_anon;
    SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') INTO has_authenticated;

    FOREACH tbl IN ARRAY core_tables LOOP
        IF to_regclass(format('public.%I', tbl)) IS NOT NULL THEN
            EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', tbl);
            IF has_anon THEN
                EXECUTE format('REVOKE ALL ON TABLE public.%I FROM anon', tbl);
            END IF;
            IF has_authenticated THEN
                EXECUTE format('REVOKE ALL ON TABLE public.%I FROM authenticated', tbl);
            END IF;
        END IF;
    END LOOP;
END
$$;
