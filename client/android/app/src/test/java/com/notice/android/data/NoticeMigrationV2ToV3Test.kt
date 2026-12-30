package com.notice.android.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v2→v3 迁移(重要消息提醒 Task 2,spec §3.2):4 列 = priority(可空)+
 * firstUnreadAtMs/remindCount/lastRemindAtMs(非空 DEFAULT 0)。
 *
 * ⚠ **类名保留历史**:自消息删除 Task 1 起 `NoticeDatabase.version = 4`,故这里两条用例实际是
 * **v2→v4** 与 **v1→v4** 的连续迁移(必须注册整份 [NoticeMigrations.ALL];只注册到 2→3 会抛
 * "A migration from 3 to 4 was required but not found")。
 *
 * **不能用内存库**:内存库每次打开都是新库,根本走不到迁移;`exportSchema = false` ⇒ 也用不了
 * `MigrationTestHelper`。故沿用仓里既有范式(`MessageDaoTest#migrateV1ToV2AddsIsReadColumnKeepingRows`):
 * **手工建旧版库文件 + 命名 + addMigrations**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeMigrationV2ToV3Test {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun newDbFile(dbName: String): File {
        val f = ctx.getDatabasePath(dbName)
        f.delete()
        f.parentFile?.mkdirs()
        return f
    }

    /** 手工建 v2 库(与 v2 实体逐列一致:已含 isRead,缺 v3 的 4 列),`user_version = 2`。 */
    private fun createV2(dbName: String) {
        val f = newDbFile(dbName)
        SQLiteDatabase.openOrCreateDatabase(f, null).apply {
            execSQL(
                "CREATE TABLE messages (" +
                    "`id` TEXT NOT NULL, `topic` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `client` TEXT, " +
                    "`isOutgoing` INTEGER NOT NULL, `isRead` INTEGER NOT NULL DEFAULT 0, " +
                    "`fingerprint` TEXT NOT NULL, PRIMARY KEY(`id`))",
            )
            execSQL(
                "INSERT INTO messages (id, topic, title, content, timestamp, isOutgoing, isRead, fingerprint) " +
                    "VALUES ('old1','notice/x','旧消息','v2内容',100,0,1,'notice/x|v2内容')",
            )
            version = 2
            close()
        }
    }

    /** 手工建 v1 库(无 isRead),`user_version = 1` —— 用于验"两条迁移串起来"的完整链路。 */
    private fun createV1(dbName: String) {
        val f = newDbFile(dbName)
        SQLiteDatabase.openOrCreateDatabase(f, null).apply {
            execSQL(
                "CREATE TABLE messages (" +
                    "`id` TEXT NOT NULL, `topic` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `client` TEXT, " +
                    "`isOutgoing` INTEGER NOT NULL, `fingerprint` TEXT NOT NULL, PRIMARY KEY(`id`))",
            )
            execSQL(
                "INSERT INTO messages (id, topic, title, content, timestamp, isOutgoing, fingerprint) " +
                    "VALUES ('v1row','notice/x','v1消息','旧',50,0,'notice/x|旧')",
            )
            version = 1
            close()
        }
    }

    /** v4 新增的墓碑表必须由迁移链建出来(与 `DeletedMsgEntity` 的表名一致)。 */
    private fun assertTombstoneTableExists(db: NoticeDatabase) {
        db.openHelper.writableDatabase
            .query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'deleted_msgs'")
            .use { c -> assertTrue("v4 墓碑表 deleted_msgs 必须存在", c.moveToFirst()) }
    }

    /** v2→v4 连续迁移:v3 的 4 列取默认值、v4 墓碑表建出来、版本升到 4。 */
    @Test
    fun migrationKeepsOldRowsAndAppliesDefaults() = runBlocking {
        val dbName = "migration-v2-to-v3-test.db"
        createV2(dbName)
        val db = Room.databaseBuilder(ctx, NoticeDatabase::class.java, dbName)
            .addMigrations(*NoticeMigrations.ALL)
            .build()
        try {
            val dao = db.dao()
            assertEquals("版本必须升到 5", 5, db.openHelper.writableDatabase.version)
            assertTombstoneTableExists(db)
            val old = dao.findByIds(listOf("old1")).single()
            assertEquals("旧行必须保留", "旧消息", old.title)
            assertTrue("已读状态必须保留(迁移不得重置 isRead)", old.isRead)
            assertNull("priority 迁移后为 null", old.priority)
            assertEquals(0L, old.firstUnreadAtMs)
            assertEquals(0, old.remindCount)
            assertEquals(0L, old.lastRemindAtMs)
        } finally {
            db.close()
            ctx.getDatabasePath(dbName).delete()
        }
        Unit
    }

    /**
     * 完整链路 v1→v2→v3→v4(整份迁移清单都注册):Room 打开时做 schema 校验 ——
     * 实体侧 `@ColumnInfo(defaultValue = "0")` 与 ALTER SQL 的 DEFAULT 0 若不逐字对齐,
     * 会抛 IllegalStateException("Migration didn't properly handle ...")。
     */
    @Test
    fun migrationSqlMatchesEntityDefaults() = runBlocking {
        val dbName = "migration-v1-to-v3-test.db"
        createV1(dbName)
        val db = Room.databaseBuilder(ctx, NoticeDatabase::class.java, dbName)
            .addMigrations(*NoticeMigrations.ALL)
            .build()
        try {
            assertEquals(5, db.openHelper.writableDatabase.version)
            assertTombstoneTableExists(db)
            val row = db.dao().findByIds(listOf("v1row")).single()
            assertNull(row.priority)
            assertEquals(0L, row.firstUnreadAtMs)
            assertEquals(0, row.remindCount)
            assertEquals(0L, row.lastRemindAtMs)
        } finally {
            db.close()
            ctx.getDatabasePath(dbName).delete()
        }
        Unit
    }

    /**
     * 反"破坏性回退"守卫:未注册迁移时打开旧库**必须抛**。
     * 若这里静默通过,说明有人挂了 `fallbackToDestructiveMigration()` —— 那会**直接清空用户消息**。
     */
    @Test
    fun noDestructiveFallbackIsRegistered() {
        val dbName = "migration-no-fallback-test.db"
        createV2(dbName)
        val db = Room.databaseBuilder(ctx, NoticeDatabase::class.java, dbName).build()
        var thrown: Throwable? = null
        try {
            db.openHelper.writableDatabase
        } catch (t: Throwable) {
            thrown = t
        }
        db.close()
        ctx.getDatabasePath(dbName).delete()
        assertTrue("未注册迁移时必须抛(静默通过 ⇒ 挂了 destructive 回退):$thrown", thrown is IllegalStateException)
    }
}
