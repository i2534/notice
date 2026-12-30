package com.notice.android.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MessageDao 的 JVM 单测(Robolectric + Room 内存数据库)。
 *
 * 覆盖:upsert 去重、existsById/existsByFingerprint、nearestByFingerprint、findById、
 * recent(n) 排序、trimToSize 只留最近、findByIds、distinctTopics、recentByTopic、
 * 置读(markRead/markTopicRead/markAllRead)、清空(deleteAll)、v1→v2 迁移。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDaoTest {

    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun message(
        id: String,
        topic: String = "notice/test",
        title: String = "title",
        content: String = "content",
        timestamp: Long = 0L,
        client: String? = null,
        isOutgoing: Boolean = false,
        isRead: Boolean = false,
    ) = NoticeMessageEntity(
        id = id,
        topic = topic,
        title = title,
        content = content,
        timestamp = timestamp,
        client = client,
        isOutgoing = isOutgoing,
        isRead = isRead,
    )

    @Test
    fun insertThenExists() = runBlocking {
        dao.upsert(message(id = "m1", content = "hello", timestamp = 100L))

        assertTrue(dao.existsById("m1"))
        assertFalse(dao.existsById("nope"))
        assertTrue(dao.existsByFingerprint(NoticeMessageEntity.fingerprintOf("notice/test", "hello")))
        assertFalse(dao.existsByFingerprint(NoticeMessageEntity.fingerprintOf("notice/test", "world")))
    }

    @Test
    fun nearestByFingerprintPicksClosestByAbsDiff() = runBlocking {
        // 同指纹三条 ts=1/9/5,来件 ts=6 ⇒ 应取 |6-5|=1 的 "t5",而非时间戳最大的 "t9"。
        val fp = NoticeMessageEntity.fingerprintOf("notice/test", "tick")
        dao.upsert(message(id = "t1", content = "tick", timestamp = 1L))
        dao.upsert(message(id = "t9", content = "tick", timestamp = 9L))
        dao.upsert(message(id = "t5", content = "tick", timestamp = 5L))

        assertEquals("t5", dao.nearestByFingerprint(fp, 6L)?.id)
    }

    @Test
    fun nearestByFingerprintNullWhenAbsent() = runBlocking {
        dao.upsert(message(id = "m1", content = "hello", timestamp = 100L))

        assertNull(dao.nearestByFingerprint(NoticeMessageEntity.fingerprintOf("notice/test", "nope"), 100L))
    }

    @Test
    fun findByIdReturnsRowOrNull() = runBlocking {
        dao.upsert(message(id = "m1", content = "hello", timestamp = 100L))

        assertEquals("m1", dao.findById("m1")?.id)
        assertNull(dao.findById("missing"))
    }

    @Test
    fun upsertSameIdOverwritesWithoutDuplicate() = runBlocking {
        dao.upsert(message(id = "m1", content = "v1", timestamp = 1L))
        dao.upsert(message(id = "m1", content = "v2", timestamp = 2L))

        val rows = dao.recent(10)
        assertEquals(1, rows.size)
        assertEquals("v2", rows.single().content)
        assertTrue(dao.existsByFingerprint(NoticeMessageEntity.fingerprintOf("notice/test", "v2")))
    }

    @Test
    fun upsertPreservingReminderStateMergesReadAndReminderStateButNotPriority() = runBlocking {
        dao.upsert(
            message(id = "m1", content = "v1", timestamp = 1L, isRead = true).copy(
                priority = "important",
                firstUnreadAtMs = 1_000L,
                remindCount = 2,
                lastRemindAtMs = 2_000L,
            ),
        )
        // 覆盖写:内容/优先级跟随新载荷,isRead 与三个提醒状态列保留旧行。
        dao.upsertPreservingReminderState(
            message(id = "m1", content = "v2", timestamp = 2L).copy(
                priority = "normal",
                firstUnreadAtMs = 9_999L,
                remindCount = 0,
                lastRemindAtMs = 9_999L,
            ),
        )

        val row = dao.findById("m1")!!
        assertEquals("内容取最新", "v2", row.content)
        assertEquals("优先级跟随最新载荷", "normal", row.priority)
        assertTrue("已读不得被覆盖写重置", row.isRead)
        assertEquals(1_000L, row.firstUnreadAtMs)
        assertEquals(2, row.remindCount)
        assertEquals(2_000L, row.lastRemindAtMs)
    }

    @Test
    fun upsertPreservingReminderStateInsertsNewRowAsIs() = runBlocking {
        dao.upsertPreservingReminderState(
            message(id = "new", content = "x", timestamp = 1L).copy(priority = "urgent", firstUnreadAtMs = 42L),
        )
        val row = dao.findById("new")!!
        assertEquals("urgent", row.priority)
        assertEquals(42L, row.firstUnreadAtMs)
        assertFalse(row.isRead)
    }

    @Test
    fun recentReturnsNewestFirstLimitedToN() = runBlocking {
        dao.upsert(message(id = "a", timestamp = 1L))
        dao.upsert(message(id = "b", timestamp = 3L))
        dao.upsert(message(id = "c", timestamp = 2L))
        dao.upsert(message(id = "d", timestamp = 4L))

        val recent3 = dao.recent(3)
        assertEquals(listOf("d", "b", "c"), recent3.map { it.id })

        val recentAll = dao.recent(10)
        assertEquals(listOf("d", "b", "c", "a"), recentAll.map { it.id })
    }

    @Test
    fun trimToSizeKeepsOnlyLatest() = runBlocking {
        repeat(5) { i ->
            dao.upsert(message(id = "m$i", timestamp = i.toLong()))
        }

        val deleted = dao.trimToSize(2)

        assertEquals(3, deleted)
        val left = dao.recent(10)
        assertEquals(listOf("m4", "m3"), left.map { it.id })
    }

    @Test
    fun trimToSize500KeepsLatest500() = runBlocking {
        // 最终评审 I-2 回归:spec §9 要求消息表限制在最近 500 条,trimToSize(500) 后只留最新 500 条。
        val total = 520
        repeat(total) { i ->
            dao.upsert(message(id = "m$i", timestamp = i.toLong()))
        }

        val deleted = dao.trimToSize(500)

        assertEquals(total - 500, deleted)
        val left = dao.recent(total)
        assertEquals(500, left.size)
        assertEquals("m${total - 1}", left.first().id)   // 最新一条保留
        assertEquals("m${total - 500}", left.last().id)  // 最旧保留条恰为第 20 条(0-based)
    }

    @Test
    fun findByIdsReturnsMatchingRows() = runBlocking {
        dao.upsert(message(id = "m1", timestamp = 1L))
        dao.upsert(message(id = "m2", timestamp = 2L))
        dao.upsert(message(id = "m3", timestamp = 3L))

        val found = dao.findByIds(listOf("m1", "m3", "missing"))

        assertEquals(setOf("m1", "m3"), found.map { it.id }.toSet())
    }

    @Test
    fun distinctTopicsReturnsUniqueSortedTopics() = runBlocking {
        dao.upsert(message(id = "a", topic = "notice/alert", timestamp = 1L))
        dao.upsert(message(id = "b", topic = "notice/info", timestamp = 2L))
        dao.upsert(message(id = "c", topic = "notice/alert", timestamp = 3L))
        dao.upsert(message(id = "d", topic = "notice/warn", timestamp = 4L))

        val topics = dao.distinctTopics()

        assertEquals(listOf("notice/alert", "notice/info", "notice/warn"), topics)
    }

    @Test
    fun recentByTopicReturnsOnlyThatTopic() = runBlocking {
        dao.upsert(message(id = "a", topic = "notice/x", timestamp = 1L))
        dao.upsert(message(id = "b", topic = "notice/y", timestamp = 2L))
        dao.upsert(message(id = "c", topic = "notice/x", timestamp = 3L))

        assertEquals(listOf("c", "a"), dao.recentByTopic("notice/x", 10).map { it.id })
        assertEquals(1, dao.recentByTopic("notice/y", 10).size)
        assertEquals(listOf("c"), dao.recentByTopic("notice/x", 1).map { it.id })   // LIMIT 截断生效
    }

    @Test
    fun markReadMarkTopicReadMarkAllRead() = runBlocking {
        dao.upsert(message(id = "a", topic = "t1", timestamp = 1L))
        dao.upsert(message(id = "b", topic = "t1", timestamp = 2L))
        dao.upsert(message(id = "c", topic = "t2", timestamp = 3L))

        assertEquals(1, dao.markRead("a"))
        assertTrue(dao.findByIds(listOf("a")).single().isRead)
        assertEquals(1, dao.markTopicRead("t2"))
        assertTrue(dao.findByIds(listOf("c")).single().isRead)
        assertFalse(dao.findByIds(listOf("b")).single().isRead)
        assertEquals(3, dao.markAllRead())   // a/b/c 三行全部置读,返回 3
        assertTrue(dao.findByIds(listOf("b")).single().isRead)
    }

    @Test
    fun deleteAllClearsTable() = runBlocking {
        dao.upsert(message(id = "a", timestamp = 1L))
        dao.upsert(message(id = "b", timestamp = 2L))

        assertEquals(2, dao.deleteAll())
        assertTrue(dao.recent(10).isEmpty())
    }

    /**
     * 真实 v1→**最新版**迁移路径(非直建):手工建 v1 库(无 isRead 列,user_version=1),
     * Room + 全部迁移打开触发 ALTER TABLE + Room 迁移校验;
     * 断言旧行保留、isRead 默认 0、版本升至最新、迁移后新写入可读。
     *
     * 版本号变一次这里就变一次(**Wave 2 Batch 3 起 = 5**):只注册部分迁移会抛
     * "A migration from 4 to 5 was required but not found"。
     */
    @Test
    fun migrateV1ToLatestAddsIsReadColumnKeepingRows() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration-v1-to-v2-test.db"
        val dbFile = ctx.getDatabasePath(dbName)
        dbFile.delete()
        dbFile.parentFile?.mkdirs()

        // 1) 手工建 v1 库:与旧版 NoticeMessageEntity 一致(无 isRead 列),user_version=1。
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).apply {
            execSQL(
                "CREATE TABLE messages (" +
                    "`id` TEXT NOT NULL, `topic` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `client` TEXT, " +
                    "`isOutgoing` INTEGER NOT NULL, `fingerprint` TEXT NOT NULL, PRIMARY KEY(`id`))"
            )
            execSQL(
                "INSERT INTO messages (id, topic, title, content, timestamp, isOutgoing, fingerprint) " +
                    "VALUES ('old1', 'notice/x', '旧消息', 'v1内容', 100, 0, 'notice/x|v1内容')"
            )
            version = 1
            close()
        }

        // 2) Room + 全部迁移打开 → 真实走 ALTER TABLE 迁移 + 迁移校验。
        val migrated = Room.databaseBuilder(ctx, NoticeDatabase::class.java, dbName)
            .addMigrations(*NoticeMigrations.ALL)
            .build()
        val mDao = migrated.dao()

        // 3) 断言:版本升至最新;旧行保留且 isRead 默认 0(迁移 DEFAULT 0 生效)。
        assertEquals(5, migrated.openHelper.writableDatabase.version)
        assertEquals(1, mDao.recent(10).size)
        val old = mDao.findByIds(listOf("old1")).single()
        assertEquals("旧消息", old.title)
        assertFalse(old.isRead)

        // 4) 迁移后新写入正常,isRead 默认 false 可读出。
        mDao.upsert(message(id = "new1", topic = "notice/x", timestamp = 200L))
        assertFalse(mDao.findByIds(listOf("new1")).single().isRead)
        assertEquals(2, mDao.recent(10).size)

        migrated.close()
        dbFile.delete()
        Unit   // 保持 runBlocking 返回 Unit → 测试方法编译为 void(JUnit 4 要求)
    }
}
