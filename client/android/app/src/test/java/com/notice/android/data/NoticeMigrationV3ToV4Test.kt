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
 * v3→v4 迁移:新增墓碑表 `deleted_msgs`,**messages 表一行都不许动**。
 *
 * **不能用内存库**:内存库每次打开都是新库,根本走不到迁移;`exportSchema = false` ⇒ 也用不了
 * `MigrationTestHelper`。故沿用仓里既有范式(`NoticeMigrationV2ToV3Test`):
 * **手工建 v3 库文件 + user_version = 3 + addMigrations**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeMigrationV3ToV4Test {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun newDbFile(dbName: String): File {
        val f = ctx.getDatabasePath(dbName)
        f.delete()
        f.parentFile?.mkdirs()
        return f
    }

    /**
     * 手工建 v3 库(`user_version = 3`),DDL **推导依据**:
     * 1. 列集合/列顺序 = [NoticeMessageEntity] 的字段顺序(v1 的 9 列 + v3 的 4 列):
     *    `id/topic/title/content/timestamp/client/isOutgoing/isRead/fingerprint`
     *    + `priority/firstUnreadAtMs/remindCount/lastRemindAtMs`;
     * 2. 类型/约束 = 实体的 Kotlin 类型 + `@ColumnInfo(defaultValue = "0")`:
     *    `String` → `TEXT NOT NULL`、`String?` → `TEXT`、`Long`/`Int` → `INTEGER NOT NULL`、
     *    `Boolean` → `INTEGER NOT NULL`,`isRead/firstUnreadAtMs/remindCount/lastRemindAtMs` 带 `DEFAULT 0`;
     * 3. `priority` 可空且**无**默认值 —— 与 `NoticeDatabase.MIGRATION_2_3` 的
     *    `ALTER TABLE messages ADD COLUMN priority TEXT` 逐字对应;
     * 4. 主键 = `@PrimaryKey id` ⇒ `PRIMARY KEY(`id`)`。
     *
     * 若这里与 v3 实体有偏差,Room 打开库时的迁移校验会抛
     * `IllegalStateException("Migration didn't properly handle ...")`,用例会直接红。
     */
    private fun createV3(dbName: String) {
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
                    "('old1','notice/x','旧消息一','v3内容一',100,'web',0,0,'notice/x|v3内容一','important',1000,1,2000)",
            )
            execSQL(
                "INSERT INTO messages (id, topic, title, content, timestamp, client, isOutgoing, isRead, " +
                    "fingerprint, priority, firstUnreadAtMs, remindCount, lastRemindAtMs) VALUES " +
                    "('old2','notice/y','旧消息二','v3内容二',200,NULL,1,1,'notice/y|v3内容二',NULL,0,0,0)",
            )
            version = 3
            close()
        }
    }

    /**
     * 真实 v3→v4 迁移:版本升到 4、`deleted_msgs` 建出来(列/复合主键与实体逐列一致)、
     * messages 行数不变且旧行内容保留。
     */
    @Test
    fun migrationCreatesTombstoneTableAndKeepsMessages() = runBlocking {
        val dbName = "migration-v3-to-v4-test.db"
        createV3(dbName)
        val db = Room.databaseBuilder(ctx, NoticeDatabase::class.java, dbName)
            // DB 版本已升到 5:链路须补上 MIGRATION_4_5(本用例仍只验 v3→v4 的建表与保行,
            // 索引本身由 NoticeMigrationV4ToV5Test 守)。
            .addMigrations(NoticeMigrations.MIGRATION_3_4, NoticeMigrations.MIGRATION_4_5)
            .build()
        try {
            val writable = db.openHelper.writableDatabase

            // 1) 版本经 3→4→5 升到 5。
            assertEquals("版本必须升到 5", 5, writable.version)

            // 2) 墓碑表存在于 sqlite_master。
            val tables = mutableListOf<String>()
            writable.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'deleted_msgs'").use { c ->
                while (c.moveToNext()) tables += c.getString(0)
            }
            assertEquals("deleted_msgs 必须由 MIGRATION_3_4 建出来", listOf("deleted_msgs"), tables)

            // 3) 列 / NOT NULL / 复合主键顺序与 DeletedMsgEntity 逐列一致。
            val names = mutableListOf<String>()
            val notNull = mutableListOf<Boolean>()
            val pkOrder = mutableListOf<Int>()
            writable.query("PRAGMA table_info(`deleted_msgs`)").use { c ->
                val nameIdx = c.getColumnIndexOrThrow("name")
                val notNullIdx = c.getColumnIndexOrThrow("notnull")
                val pkIdx = c.getColumnIndexOrThrow("pk")
                while (c.moveToNext()) {
                    names += c.getString(nameIdx)
                    notNull += c.getInt(notNullIdx) == 1
                    pkOrder += c.getInt(pkIdx)
                }
            }
            assertEquals(listOf("key_kind", "key_value", "fp", "deleted_at"), names)
            assertEquals("key_kind/key_value/deleted_at 非空,fp 可空", listOf(true, true, false, true), notNull)
            assertEquals("复合主键顺序必须是 (key_kind, key_value)", listOf(1, 2, 0, 0), pkOrder)

            // 4) messages 行数不变(迁移不得删/改消息行)。
            assertEquals("迁移不得改动 messages 行数", 2, db.dao().recent(10).size)
            val old1 = db.dao().findByIds(listOf("old1")).single()
            assertEquals("旧消息一", old1.title)
            assertEquals("important", old1.priority)
            assertEquals(1, old1.remindCount)
            val old2 = db.dao().findByIds(listOf("old2")).single()
            assertEquals("旧消息二", old2.title)
            assertTrue("已读状态必须保留", old2.isRead)
        } finally {
            db.close()
            ctx.getDatabasePath(dbName).delete()
        }
        Unit
    }
}
