package com.newoether.agora.data.local.migration

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.newoether.agora.data.local.ChatDatabase
import com.newoether.agora.data.local.OrchAgentEntity
import com.newoether.agora.data.local.OrchMessageEntity
import com.newoether.agora.data.local.OrchOrgEntity
import com.newoether.agora.data.local.OrchTaskEntity
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Migration49To50Test {
    @Test
    fun migratesV49ToV50AndEnforcesOrchestrationPrimitives() = runBlocking {
        var root = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (!File(root, "app/schemas").isDirectory) root = requireNotNull(root.parentFile)
        val schema = Json.parseToJsonElement(
            File(root, "app/schemas/com.newoether.agora.data.local.ChatDatabase/49.json").readText(),
        ).jsonObject.getValue("database").jsonObject

        val context = ApplicationProvider.getApplicationContext<Application>()
        context.deleteDatabase(ChatDatabase.DB_NAME)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(ChatDatabase.DB_NAME)
                .callback(object : SupportSQLiteOpenHelper.Callback(49) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        schema.getValue("entities").jsonArray.forEach { entry ->
                            val table = entry.jsonObject
                            val name = table.getValue("tableName").jsonPrimitive.content
                            db.execSQL(table.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                            table["indices"]?.jsonArray?.forEach {
                                db.execSQL(it.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                            }
                        }
                        db.execSQL(
                            """INSERT INTO conversations
                            (id,title,lastUpdated,dataChangedAt,isPinned,origin,graduated,draftText,hasUnreadGeneration,createdAt)
                            VALUES ('root-1','Root Org',1,1,0,'user',0,'',0,1)""",
                        )
                        db.execSQL(
                            """INSERT INTO conversations
                            (id,title,lastUpdated,dataChangedAt,isPinned,origin,graduated,draftText,hasUnreadGeneration,createdAt,parentConversationId)
                            VALUES ('worker-1','Worker 1',1,1,0,'subagent',0,'',0,1,'root-1')""",
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )

        try {
            helper.use { it.writableDatabase }
            val db = ChatDatabase.build(context)
            try {
                val orchDao = db.orchestrationDao()
                val taskDao = db.orchestrationTaskDao()

                // 1. Org creation + E-Stop monotonic epoch fencing
                orchDao.insertOrgIfAbsent(OrchOrgEntity(rootConversationId = "root-1"))
                assertEquals(1, orchDao.latchEstop("root-1", "test stop", 100L))
                val estopped = requireNotNull(orchDao.getOrg("root-1"))
                assertTrue(estopped.estopped)
                assertEquals(1L, estopped.estopEpoch)
                assertEquals(1, orchDao.resumeOrg("root-1", 200L))
                val resumed = requireNotNull(orchDao.getOrg("root-1"))
                assertTrue(!resumed.estopped)
                assertEquals(2L, resumed.estopEpoch)

                // 2. Agent CAS lifecycle transition
                orchDao.upsertAgent(
                    OrchAgentEntity(
                        conversationId = "worker-1",
                        rootConversationId = "root-1",
                        parentConversationId = "root-1",
                        name = "Worker 1",
                        role = "builder",
                        depth = 1,
                        lifecycleState = "IDLE",
                    ),
                )
                assertEquals(1, orchDao.transitionAgentStateCas("worker-1", listOf("IDLE"), "RUNNING", null, 300L))
                assertEquals(0, orchDao.transitionAgentStateCas("worker-1", listOf("IDLE"), "SLEEPING", null, 301L))

                // 3. Idempotent 2-phase mailbox delivery
                val m1 = OrchMessageEntity(
                    id = "msg-1",
                    rootConversationId = "root-1",
                    fromAgentId = "root-1",
                    toAgentId = "worker-1",
                    idempotencyKey = "idem-1",
                    recipientSeq = 1L,
                    body = "Hello peer",
                )
                assertTrue(orchDao.insertMessageIdempotent(m1) > 0L)
                // Duplicate idempotencyKey must be ignored
                assertEquals(-1L, orchDao.insertMessageIdempotent(m1.copy(id = "msg-dup")))
                assertEquals(1, orchDao.leaseMessageCas("msg-1", "lease-a", 5000L, 400L))
                assertEquals(0, orchDao.leaseMessageCas("msg-1", "lease-b", 5000L, 401L))
                assertEquals(1, orchDao.markMessageDelivered("msg-1", "lease-a", 450L))
                assertEquals(1, orchDao.ackMessage("msg-1", "worker-1", 460L))
                assertEquals("ACKED", orchDao.getMessage("msg-1")?.deliveryState)

                // 4. Lease-based Task DAG CAS claim & expiration
                taskDao.insertTask(
                    OrchTaskEntity(
                        id = "task-1",
                        rootConversationId = "root-1",
                        title = "Implement parser",
                        status = "PENDING",
                        createdByAgentId = "root-1",
                    ),
                )
                assertEquals(1, taskDao.claimTaskCas("task-1", "root-1", "worker-1", 1000L, 0L, 500L))
                assertEquals(0, taskDao.claimTaskCas("task-1", "root-1", "worker-2", 1000L, 0L, 501L))
                val expired = taskDao.findExpiredLeaseTasks("root-1", 1500L)
                assertEquals(1, expired.size)
                assertNotNull(expired.first().leaseOwnerId)
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(ChatDatabase.DB_NAME)
        }
    }
}
