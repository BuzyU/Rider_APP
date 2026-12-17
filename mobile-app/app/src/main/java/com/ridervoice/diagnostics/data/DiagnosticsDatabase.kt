package com.ridervoice.diagnostics.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ridervoice.diagnostics.data.dao.DiagOutboxDao
import com.ridervoice.diagnostics.data.dao.DiagSampleDao
import com.ridervoice.diagnostics.data.dao.DiagSessionDao
import com.ridervoice.diagnostics.data.entities.DiagOutboxEntity
import com.ridervoice.diagnostics.data.entities.DiagSampleEntity
import com.ridervoice.diagnostics.data.entities.DiagSessionEntity

@Database(
    entities = [
        DiagSessionEntity::class,
        DiagSampleEntity::class,
        DiagOutboxEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class DiagnosticsDatabase : RoomDatabase() {
    abstract fun sessionDao(): DiagSessionDao
    abstract fun sampleDao(): DiagSampleDao
    abstract fun outboxDao(): DiagOutboxDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_outbox_localSessionId` ON `diag_outbox` (`localSessionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_outbox_createdAt` ON `diag_outbox` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_outbox_seq_id` ON `diag_outbox` (`seq`, `id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_sample_localSessionId` ON `diag_sample` (`localSessionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_sample_createdAt` ON `diag_sample` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_session_state` ON `diag_session` (`state`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diag_session_startedAt` ON `diag_session` (`startedAt`)")
            }
        }
    }
}
