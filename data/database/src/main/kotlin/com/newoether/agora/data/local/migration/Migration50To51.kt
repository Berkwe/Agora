package com.newoether.agora.data.local.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Adds conversations.goalJson and idempotently backfills responseDetailsJson + orchestration tables
 * so devices upgrading from either upstream v50 or Agora-ACP v50 converge cleanly to v51/v52.
 */
val MIGRATION_50_51 = object : Migration(50, 51) {
    override fun migrate(db: SupportSQLiteDatabase) {
        ensureColumnExists(db, "messages", "responseDetailsJson", "TEXT")
        ensureOrchestrationTables(db)
        ensureColumnExists(db, "conversations", "goalJson", "TEXT")
    }
}
