package com.notice.android.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.shadows.ShadowLog

/** Task 3(spec 3.1/3.2):实时入库落档位与未读起点 + 覆盖写时的状态保护(K8)。夹具与 NoticeRepositoryIncomingTest 同款,另注入固定时钟。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryPriorityTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private lateinit var repoScope: CoroutineScope
    private val clock = 1_800_000_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java).allowMainThreadQueries().build()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            nowMs = { clock },
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        db.close()
    }

    private fun seedState(id: String, isRead: Boolean, firstUnreadAtMs: Long, remindCount: Int, lastRemindAtMs: Long) {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE messages SET isRead = " + (if (isRead) 1 else 0) + ", firstUnreadAtMs = " + firstUnreadAtMs +
                ", remindCount = " + remindCount + ", lastRemindAtMs = " + lastRemindAtMs + " WHERE id = '" + id + "'",
        )
    }

    private suspend fun priorityInDb(id: String): String? = db.dao().findById(id)?.priority

    @Test
    fun incomingImportantRowStoresNormalizedPriorityAndStart() = runBlocking {
        repo.injectIncomingForTest("notice", "T", "B", id = "1", extra = mapOf("priority" to "重要"))
        val row = db.dao().findById("1")!!
        assertEquals("中文别名归一成主值", "important", row.priority)
        assertEquals("未读起点取注入时钟的入库时刻", clock, row.firstUnreadAtMs)
        assertEquals(0, row.remindCount)
        assertEquals(0L, row.lastRemindAtMs)
        assertFalse(row.isRead)
    }

    @Test
    fun outgoingRowHasNoUnreadStart() = runBlocking {
        repo.sendReplyTo("notice", "hi")
        val local = repo.messages.value.single()
        assertTrue("本机发出的行必须 isOutgoing", local.isOutgoing)
        assertEquals("本机发出不参与提醒", 0L, local.firstUnreadAtMs)
        assertNull(local.priority)
    }

    @Test
    fun unknownPriorityIsStoredNullAndLogged() = runBlocking {
        ShadowLog.clear()
        repo.injectIncomingForTest("notice", "T", "B", id = "1", extra = mapOf("priority" to "critical"))
        assertNull("契约外值不得升格", priorityInDb("1"))
        val hit = ShadowLog.getLogs().any { it.tag == "Notice" && it.msg.contains("[REMIND] unknown priority=critical") }
        assertTrue("契约外值必须打点,实际日志:" + ShadowLog.getLogs().joinToString(" | ") { it.msg }, hit)
    }

    /** Review Focus #1 / K8:upsert 是 REPLACE(删+插),命中已存在主键会把 isRead 与三个状态列清零。可达路径 = 同 id 撞号 + 同时间戳的派生主键连续两次落在同一行。 */
    @Test
    fun redeliveryDoesNotResetReadStateOrReminderState() = runBlocking {
        val t0 = 1_700_000_000_000L
        val derived = "7#" + t0
        repo.injectIncomingForTest("notice", "A", "第一条", id = "7", timestampMs = t0)
        repo.injectIncomingForTest("notice", "B", "第二条", id = "7", timestampMs = t0)
        assertTrue("第二条应按派生主键入库", db.dao().findById(derived) != null)
        seedState(derived, isRead = true, firstUnreadAtMs = t0 - 1_000L, remindCount = 2, lastRemindAtMs = t0 + 5_000L)

        repo.injectIncomingForTest("notice", "C", "第三条", id = "7", timestampMs = t0)

        val row = db.dao().findById(derived)!!
        assertEquals("内容取最新", "第三条", row.content)
        assertTrue("已读不得被 REPLACE 重置", row.isRead)
        assertEquals("未读起点必须保留", t0 - 1_000L, row.firstUnreadAtMs)
        assertEquals("已提醒次数必须保留", 2, row.remindCount)
        assertEquals("最近提醒时刻必须保留", t0 + 5_000L, row.lastRemindAtMs)
    }

    /**
     * Review Focus #1 的另一条路径:补洞 `upsertAll` 同样是 REPLACE —— 命中已存在主键时必须合并状态。
     * 可达路径:同 id 撞号 + 同时间戳 ⇒ 派生主键 `"<id>#<ts>"` 与预置行撞上。
     */
    @Test
    fun backfillUpsertOnExistingRowMergesState() = runBlocking {
        val t0 = System.currentTimeMillis() - 60 * 60 * 1000L // 1 小时前(在补洞 7 天窗口内)
        val derived = "9#" + t0
        db.dao().upsertAll(
            listOf(
                NoticeMessageEntity(id = "9", topic = "notice/x", title = "T", content = "A", timestamp = t0, isOutgoing = false, fingerprint = "notice/x|A"),
                NoticeMessageEntity(id = derived, topic = "notice/x", title = "T", content = "C", timestamp = t0, isOutgoing = false, fingerprint = "notice/x|C"),
            ),
        )
        seedState(derived, isRead = true, firstUnreadAtMs = t0 - 1_000L, remindCount = 2, lastRemindAtMs = t0 + 5_000L)

        val pages = mutableListOf(HistoryPage(listOf(HistoryMessage("9", "notice/x", "T", "D", t0)), null))
        val backfillRepo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            historyFetcher = { _, _, _ -> pages.removeFirstOrNull() },
            nowMs = { clock },
        )
        backfillRepo.historySync("http://example.invalid", "token", force = true)

        val row = db.dao().findById(derived)!!
        assertEquals("内容取最新", "D", row.content)
        assertTrue("补洞覆盖写必须保留已读", row.isRead)
        assertEquals("未读起点必须保留", t0 - 1_000L, row.firstUnreadAtMs)
        assertEquals("已提醒次数必须保留", 2, row.remindCount)
        assertEquals("最近提醒时刻必须保留", t0 + 5_000L, row.lastRemindAtMs)
    }

    /** 档位跟随最新载荷(降档:important 到 normal);见 ledger 的 Ruling(T3 降档只在真的发生写入时可观察)。 */
    @Test
    fun downgradeFollowsLatestPayloadAndStopsReminding() = runBlocking {
        val t0 = 1_700_000_000_000L
        val derived = "7#" + t0
        repo.injectIncomingForTest("notice", "A", "第一条", id = "7", timestampMs = t0)
        repo.injectIncomingForTest("notice", "B", "第二条", id = "7", timestampMs = t0, extra = mapOf("priority" to "important"))
        assertEquals("important", priorityInDb(derived))

        repo.injectIncomingForTest("notice", "C", "第三条", id = "7", timestampMs = t0, extra = mapOf("priority" to "normal"))
        assertEquals("降档必须跟随最新载荷", "normal", priorityInDb(derived))
        assertFalse("normal 达不到默认门槛(重要)", meetsReminderThreshold(Priority.NORMAL, Priority.IMPORTANT))
    }
}
