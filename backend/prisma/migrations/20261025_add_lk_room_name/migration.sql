-- AlterTable
ALTER TABLE "Room" ADD COLUMN IF NOT EXISTS "lkRoomName" TEXT;

-- CreateIndex
CREATE INDEX IF NOT EXISTS "Room_lkRoomName_idx" ON "Room"("lkRoomName");
