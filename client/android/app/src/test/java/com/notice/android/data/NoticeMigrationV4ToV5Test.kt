package com.notice.android.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v4→v5 迁移:只补二级索引,**messages / deleted_msgs 的行一行不动**。
 *
 * 沿用仓内既有范式(`NoticeMigrationV3ToV4Test`):手工建 v4 库文件 + `user_version = 4` +
 * 只注册 `MIGRATION_4_5`。索引名按 Room 命名规则 `index_<表>_<列…>` 逐字断言 ——
 * 迁移 SQL 与实体 `@Index` 任一侧漂移,Room 迁移校验 / 本用例都会红。
 *
 * 另有一条新鲜库断言:实体注解建出的 v5 库同样应有这 5 个索引(证明注解与迁移 SQL 一致)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeMigrationV4ToV5Test {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun newDbFile(dbName: String): File {
        val f = ctx.getDatabasePath(dbName)
        f.delete()
        f.parentFile?.mkdirs()
        return f
    }

    /** 手工建 v4 库:messages(13 列,与 v3 实体一致)+ deleted_msgs(与 v4 实体一致),均**无索引**。 */
    private fun createV4(dbName: String) {
        val f = newDbFile(dbName)
        SQLiteDatabase.openOrCreateDatabase(f, null).apply {
            execSQL(
                "CREATE TABLE messages (" +
                    "`id` TEXT NOT NULL, `topic` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `client` TEXT, " +
                    "`isOutgoing` INTEGER NOT NULL, `isRead` INTEGER NOT NULL DEFAULT 0, " +
                    "`fingerprint` TEXT NOT NULL, `priority` TEXT, " +
                    "`firstUnreadAtMs` INTEGER NOT NULL DEFAULT 0, " +
                    "`remindCount` INTEGER NOT NULL DEFAULT 0, " +
                    "`lastRemindAtMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
            )
            execSQL(
                "INSERT INTO messages (id, topic, title, content, timestamp, client, isOutgoing, isRead, " +
                    "fingerprint, priority, firstUnreadAtMs, remindCount, lastRemindAtMs) VALUES " +
                    "('old1','notice/x','旧消息一','v4内容一',100,'web',0,0,'notice/x|v4内容一','important',1000,1,2000)",
            )
            execSQL(
                "INSERT INTO messages (id, topic, title, content, timestamp, client, isOutgoing, isRead, " +
                    "fingerprint, priority, firstUnreadAtMs, remindCount, lastRemindAtMs) VALUES " +
                    "('old2','notice/y','旧消息二','v4内容二',200,NULL,1,1,'notice/y|v4内容二',NULL,0,0,0)",
            )
            execSQL(
                "CREATE TABLE `deleted_msgs` (" +
                    "`key_kind` TEXT NOT NULL, `key_value` TEXT NOT NULL, " +
                    "`fp` TEXT, `deleted_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`key_kind`, `key_value`))",
            )
            execSQL(
                "INSERT INTO `deleted_msgs` (key_kind, key_value, fp, deleted_at) " +
                    "VALUES ('id', '42', 'notice/x|v4内容一', 3000)",
            )
            version = 4
            close()
        }
    }

    private fun indexNames(db: androidx.sqlite.db.SupportSQLiteDatabase): List<String> {
        val names = mutableListOf<String>()
        db.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'index_%' ORDER BY name",
        ).use { c -> while (c.moveToNext()) names += c.getString(0) }
        return names
    }

    private fun indexColumns(db: androidx.sqlite.db.SupportSQLiteDatabase, index: String): List<String> {
        val cols = mutableListOf<String>()
        db.query("PRAGMA index_info(`$index`)").use { c ->
            while (c.moveToNext()) cols += c.getString(c.getColumnIndexOrThrow("name"))
        }
        return cols
    }

    /** 真实 v4→v5 迁移:版本升到 5、5 个索引齐备且列序正确、两表数据完整保留。 */
    @Test
    fun migrationAddsFiveIndexesAndKeepsAllRows() = runBlocking {
        val dbName = "migration-v4-to-v5-test.db"
        createV4(dbName)
        val db = Room.databaseBuilder(ctx, NoticeDatabase::class.java, dbName)
            .addMigrations(NoticeMigrations.MIGRATION_4_5)
            .build()
        try {
            val writable = db.openHelper.writableDatabase

            assertEquals("版本必须升到 5", 5, writable.version)

            val names = indexNames(writable)
            assertEquals(
                "迁移后必须恰好有 5 个二级索引(不多不少)",
                listOf(
                    "index_deleted_msgs_deleted_at",
                    "index_messages_fingerprint",
                    "index_messages_isRead_isOutgoing_priority",
                    "index_messages_timestamp",
                    "index_messages_topic",
                ),
                names,
            )
            assertEquals(listOf("fingerprint"), indexColumns(writable, "index_messages_fingerprint"))
            assertEquals(listOf("timestamp"), indexColumns(writable, "index_messages_timestamp"))
            assertEquals(listOf("topic"), indexColumns(writable, "index_messages_topic"))
            assertEquals(
                listOf("isRead", "isOutgoing", "priority"),
                indexColumns(writable, "index_messages_isRead_isOutgoing_priority"),
            )
            assertEquals(listOf("deleted_at"), indexColumns(writable, "index_deleted_msgs_deleted_at"))

            // messages 行数与内容不变。
            assertEquals("迁移不得改动 messages 行数", 2, db.dao().recent(10).size)
            val old1 = db.dao().findByIds(listOf("old1")).single()
            assertEquals("旧消息一", old1.title)
            assertEquals("important", old1.priority)
            assertEquals(1, old1.remindCount)
            val old2 = db.dao().findByIds(listOf("old2")).single()
            assertTrue("已读状态必须保留", old2.isRead)

            // deleted_msgs 墓碑行完整保留。
            assertEquals("迁移不得改动墓碑行", 1, db.dao().tombstoneCount())
            val tombstone = db.dao().findTombstonesByIds(listOf("42")).single()
            assertEquals("notice/x|v4内容一", tombstone.fp)
            assertEquals(3000L, tombstone.deletedAt)
        } finally {
            db.close()
            ctx.getDatabasePath(dbName).delete()
        }
        Unit
    }

    /** 新鲜库(实体注解建库)同样应有 5 个索引 —— 证明注解与迁移 SQL 一致。 */
    @Test
    fun freshDatabaseFromEntityAnnotationsHasSameFiveIndexes() {
        val db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals("新鲜库版本必须是 5", 5, db.openHelper.writableDatabase.version)
            assertEquals(
                listOf(
                    "index_deleted_msgs_deleted_at",
                    "index_messages_fingerprint",
                    "index_messages_isRead_isOutgoing_priority",
                    "index_messages_timestamp",
                    "index_messages_topic",
                ),
                indexNames(db.openHelper.writableDatabase),
            )
        } finally {
            db.close()
        }
    }
}
