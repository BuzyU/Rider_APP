-- AlterTable
ALTER TABLE "Room" ADD COLUMN IF NOT EXISTS "offlineMeshEnabled" BOOLEAN NOT NULL DEFAULT true;

-- AlterTable
ALTER TABLE "RideInvite" ADD COLUMN IF NOT EXISTS "offlineConfigStatus" TEXT;
ALTER TABLE "RideInvite" ADD COLUMN IF NOT EXISTS "offlineConfigUpdatedAt" TIMESTAMP(3);
