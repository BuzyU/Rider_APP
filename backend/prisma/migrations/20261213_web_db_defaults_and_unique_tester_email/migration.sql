-- WP-24: Ensure SQL-level UUID defaults for PostgREST inserts and unique email on tester_applications
ALTER TABLE "waitlist" ALTER COLUMN "id" SET DEFAULT gen_random_uuid()::text;
ALTER TABLE "tester_applications" ALTER COLUMN "id" SET DEFAULT gen_random_uuid()::text;

-- Deduplicate any legacy duplicate tester_applications rows by email (keeping latest) before adding UNIQUE index
DELETE FROM "tester_applications" a
USING "tester_applications" b
WHERE a."email" = b."email"
  AND (
    a."created_at" < b."created_at"
    OR (a."created_at" = b."created_at" AND a."id" < b."id")
  );

CREATE UNIQUE INDEX IF NOT EXISTS "tester_applications_email_key" ON "tester_applications"("email");
