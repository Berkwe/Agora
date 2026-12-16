package com.newoether.agora.data.local.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal fun ensureColumnExists(db: SupportSQLiteDatabase, table: String, column: String, sqlType: String) {
    db.query("PRAGMA table_info($table)").use { columns ->
        val name = columns.getColumnIndexOrThrow("name")
        while (columns.moveToNext()) {
            if (columns.getString(name) == column) return
        }
    }
    db.execSQL("ALTER TABLE $table ADD COLUMN $column $sqlType")
}

internal fun ensureOrchestrationTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_orgs` (
                `rootConversationId` TEXT NOT NULL,
                `estopped` INTEGER NOT NULL,
                `estopEpoch` INTEGER NOT NULL,
                `estopReason` TEXT,
                `maxDepth` INTEGER NOT NULL,
                `maxConcurrent` INTEGER NOT NULL,
                `maxTotalAgents` INTEGER NOT NULL,
                `budgetTokens` INTEGER NOT NULL,
                `spentTokens` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`rootConversationId`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_agents` (
                `conversationId` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `parentConversationId` TEXT,
                `name` TEXT NOT NULL,
                `role` TEXT NOT NULL,
                `depth` INTEGER NOT NULL,
                `canSpawn` INTEGER NOT NULL,
                `canInspectPeers` INTEGER NOT NULL,
                `canSteerDescendants` INTEGER NOT NULL,
                `allowedToolGroupsJson` TEXT NOT NULL,
                `writablePathPrefixesJson` TEXT NOT NULL,
                `lifecycleState` TEXT NOT NULL,
                `sleepReason` TEXT,
                `budgetTokens` INTEGER NOT NULL,
                `spentTokens` INTEGER NOT NULL,
                `turnsUsed` INTEGER NOT NULL,
                `maxTurns` INTEGER NOT NULL,
                `lastHeartbeatAt` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`conversationId`),
                FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_agents_rootConversationId` ON `orch_agents` (`rootConversationId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_agents_parentConversationId` ON `orch_agents` (`parentConversationId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_agents_rootConversationId_lifecycleState` ON `orch_agents` (`rootConversationId`, `lifecycleState`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_groups` (
                `id` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `name` TEXT NOT NULL,
                `description` TEXT NOT NULL,
                `leadAgentId` TEXT,
                `budgetTokens` INTEGER NOT NULL,
                `spentTokens` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_groups_rootConversationId` ON `orch_groups` (`rootConversationId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orch_groups_rootConversationId_name` ON `orch_groups` (`rootConversationId`, `name`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_group_members` (
                `groupId` TEXT NOT NULL,
                `agentId` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `memberRole` TEXT NOT NULL,
                `joinedAt` INTEGER NOT NULL,
                PRIMARY KEY(`groupId`, `agentId`),
                FOREIGN KEY(`groupId`) REFERENCES `orch_groups`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_group_members_rootConversationId` ON `orch_group_members` (`rootConversationId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_group_members_agentId` ON `orch_group_members` (`agentId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_messages` (
                `id` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `fromAgentId` TEXT NOT NULL,
                `toAgentId` TEXT NOT NULL,
                `toGroupId` TEXT,
                `threadId` TEXT,
                `replyToId` TEXT,
                `idempotencyKey` TEXT NOT NULL,
                `recipientSeq` INTEGER NOT NULL,
                `kind` TEXT NOT NULL,
                `priority` TEXT NOT NULL,
                `body` TEXT NOT NULL,
                `payloadJson` TEXT,
                `deliveryState` TEXT NOT NULL,
                `deliveryAttempts` INTEGER NOT NULL,
                `leaseOwner` TEXT,
                `leaseExpiresAt` INTEGER,
                `estopEpoch` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `deliveredAt` INTEGER,
                `ackedAt` INTEGER,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_orch_messages_rootConversationId_idempotencyKey` ON `orch_messages` (`rootConversationId`, `idempotencyKey`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_messages_toAgentId_deliveryState_recipientSeq` ON `orch_messages` (`toAgentId`, `deliveryState`, `recipientSeq`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_messages_rootConversationId_threadId` ON `orch_messages` (`rootConversationId`, `threadId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_tasks` (
                `id` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `groupId` TEXT,
                `title` TEXT NOT NULL,
                `description` TEXT NOT NULL,
                `acceptanceCriteria` TEXT,
                `status` TEXT NOT NULL,
                `assigneeAgentId` TEXT,
                `leaseOwnerId` TEXT,
                `leaseExpiresAt` INTEGER,
                `attemptCount` INTEGER NOT NULL,
                `maxAttempts` INTEGER NOT NULL,
                `dependsOnJson` TEXT NOT NULL,
                `resultSummary` TEXT,
                `resultArtifactKey` TEXT,
                `errorText` TEXT,
                `version` INTEGER NOT NULL,
                `createdByAgentId` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_tasks_rootConversationId_status` ON `orch_tasks` (`rootConversationId`, `status`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_tasks_rootConversationId_groupId` ON `orch_tasks` (`rootConversationId`, `groupId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_tasks_assigneeAgentId_status` ON `orch_tasks` (`assigneeAgentId`, `status`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_tasks_status_leaseExpiresAt` ON `orch_tasks` (`status`, `leaseExpiresAt`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_artifacts` (
                `rootConversationId` TEXT NOT NULL,
                `artifactKey` TEXT NOT NULL,
                `version` INTEGER NOT NULL,
                `authorAgentId` TEXT NOT NULL,
                `groupId` TEXT,
                `contentType` TEXT NOT NULL,
                `content` TEXT NOT NULL,
                `summary` TEXT NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`rootConversationId`, `artifactKey`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_artifacts_rootConversationId_groupId` ON `orch_artifacts` (`rootConversationId`, `groupId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_subscriptions` (
                `id` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `subscriberAgentId` TEXT NOT NULL,
                `eventTypesJson` TEXT NOT NULL,
                `filterTaskId` TEXT,
                `filterGroupId` TEXT,
                `filterSenderId` TEXT,
                `filterArtifactKey` TEXT,
                `wakePrompt` TEXT,
                `oneShot` INTEGER NOT NULL,
                `active` INTEGER NOT NULL,
                `estopEpoch` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `lastTriggeredEventId` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_subscriptions_rootConversationId_active` ON `orch_subscriptions` (`rootConversationId`, `active`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_subscriptions_subscriberAgentId_active` ON `orch_subscriptions` (`subscriberAgentId`, `active`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_events` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `eventType` TEXT NOT NULL,
                `actorAgentId` TEXT,
                `targetAgentId` TEXT,
                `groupId` TEXT,
                `taskId` TEXT,
                `artifactKey` TEXT,
                `payloadJson` TEXT,
                `estopEpoch` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_events_rootConversationId_id` ON `orch_events` (`rootConversationId`, `id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_events_rootConversationId_eventType` ON `orch_events` (`rootConversationId`, `eventType`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `orch_resource_locks` (
                `id` TEXT NOT NULL,
                `rootConversationId` TEXT NOT NULL,
                `resourcePath` TEXT NOT NULL,
                `mode` TEXT NOT NULL,
                `ownerAgentId` TEXT NOT NULL,
                `leaseExpiresAt` INTEGER NOT NULL,
                `acquiredAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`rootConversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_resource_locks_rootConversationId_resourcePath` ON `orch_resource_locks` (`rootConversationId`, `resourcePath`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_resource_locks_ownerAgentId` ON `orch_resource_locks` (`ownerAgentId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_orch_resource_locks_leaseExpiresAt` ON `orch_resource_locks` (`leaseExpiresAt`)")
}

/** Adds responseDetailsJson and native multi-agent orchestration tables idempotently. */
val MIGRATION_49_50 = object : Migration(49, 50) {
    override fun migrate(db: SupportSQLiteDatabase) {
        ensureColumnExists(db, "messages", "responseDetailsJson", "TEXT")
        ensureOrchestrationTables(db)
    }
}
