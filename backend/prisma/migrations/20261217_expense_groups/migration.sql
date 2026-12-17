CREATE TABLE IF NOT EXISTS "ExpenseGroup" (
    "ownerId" TEXT NOT NULL,
    "id" UUID NOT NULL,
    "revision" UUID NOT NULL,
    "payload" JSONB NOT NULL,
    "updatedAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "ExpenseGroup_pkey" PRIMARY KEY ("ownerId", "id"),
    CONSTRAINT "ExpenseGroup_ownerId_fkey" FOREIGN KEY ("ownerId") REFERENCES "User"("id") ON DELETE CASCADE ON UPDATE CASCADE
);
ALTER TABLE "ExpenseGroup" ENABLE ROW LEVEL SECURITY;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE "ExpenseGroup" FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE "ExpenseGroup" FROM authenticated;
    END IF;
END $$;
