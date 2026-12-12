-- AlterTable
ALTER TABLE "EmergencyAlert" ADD COLUMN IF NOT EXISTS "clientAlertId" TEXT;

-- CreateIndex
CREATE UNIQUE INDEX IF NOT EXISTS "EmergencyAlert_senderId_clientAlertId_key" ON "EmergencyAlert"("senderId", "clientAlertId");
