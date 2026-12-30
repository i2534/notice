package com.notice.android.data

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.ui.filterUnread
import com.notice.android.ui.groupSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * D7① 行级未读计数(计划用例 #19):未读徽标 / 会话未读点 / 未读筛选**三处同源**。
 *
 * 徽标 = [NoticeRepository.unread](由 [MessageDao.observeUnreadCount] 驱动);
 * 会话未读点 = [groupSessions] 的 hasUnread;未读筛选 = [filterUnread]。
 * 三者都从同一份行数据派生,且**前台入库/前台补回也计入**(旧实现前台恒 0)。
 *
 * 依赖树里没有 kotlinx-coroutines-test ⇒ 用 Robolectric idle looper + 有界轮询驱动 Flow 断言。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryUnreadBadgeTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private lateinit var repoScope: CoroutineScope

    private var pageHandler: (String?) -> HistoryPage? = { null }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        pageHandler = { null }
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            historyFetcher = { _, _, cursor -> pageHandler(cursor) },
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        db.close()
    }

    /** #19:3 条未读(3 个会话)⇒ 徽标 3;markAllRead ⇒ 0;isOutgoing 不计;前台补洞 2 条 ⇒ +2。 */
    @Test
    fun unreadBadgeSessionsAndFilterShareOneRowLevelSource() = runBlocking {
        repo.setForeground(true)   // 前台(D7①:前台入库同样计入未读)

        // 3 条未读、3 个会话:让「徽标 / 带未读点的会话数 / 未读筛选条数」三处可按同一个数字比。
        repo.injectIncomingForTest("notice/a", "T", "a1", id = "1")
        repo.injectIncomingForTest("notice/b", "T", "b1", id = "2")
        repo.injectIncomingForTest("notice/c", "T", "c1", id = "3")
        assertUnreadConsistent(3)

        // 全量置读 ⇒ 三处一起归零。
        repo.markAllRead()
        assertUnreadConsistent(0)

        // 本机发出的行(isOutgoing)不计入未读。
        repo.sendReplyTo("notice/a", "我发的")
        assertUnreadConsistent(0)
        assertTrue(
            "isOutgoing 行不得出现在未读筛选里",
            filterUnread(repo.messages.value).none { it.isOutgoing },
        )

        // 前台补洞入库 2 条 ⇒ 徽标 +2(新行为;旧实现前台补回恒 0)。
        val now = System.currentTimeMillis()
        pageHandler = { _ ->
            page(
                msg("10", "notice/a", "h1", now - 1_000),
                msg("11", "notice/b", "h2", now - 2_000),
            )
        }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertUnreadConsistent(2)
    }

    /**
     * #21(D7③):回前台**不再**全量置读;打开会话只置读该 topic,其它会话的未读保留;
     * 未读筛选与徽标随置读同步变化。
     */
    @Test
    fun returningToForegroundKeepsUnreadAndTopicReadIsScoped() = runBlocking {
        repo.setForeground(false)                          // 先进后台
        repo.injectIncomingForTest("notice/a", "T", "a1", id = "1")
        repo.injectIncomingForTest("notice/b", "T", "b1", id = "2")

        repo.setForeground(true)                           // 回前台
        assertUnreadConsistent(2)                          // 回前台不得清空未读(D7③)

        // 打开 notice/a(等价 NoticeViewModel.openConversation → markTopicRead)⇒ 只置读该 topic。
        repo.markTopicRead("notice/a")
        assertUnreadConsistent(1)
        assertEquals(
            "notice/b 的未读必须保留,notice/a 应已置读",
            setOf("notice/b"),
            filterUnread(repo.messages.value).map { it.topic }.toSet(),
        )
    }

    // ------------------------------- 断言与驱动辅助 -------------------------------

    /**
     * 断言 D7① 的「三处同源」:行级徽标 == 未读筛选条数 == 带未读点的会话数,
     * 且未读会话的 topic 集合与未读行的 topic 集合一致(本用例每个未读会话恰 1 条未读)。
     */
    private fun assertUnreadConsistent(expected: Int) {
        awaitUnread("未读徽标应变为 " + expected, expected)
        val unreadRows = filterUnread(repo.messages.value)
        assertEquals("未读筛选条数应与徽标同值", expected, unreadRows.size)
        val dotted = groupSessions(repo.messages.value).filter { it.hasUnread }
        assertEquals("带未读点的会话数应与徽标同值", expected, dotted.size)
        assertEquals(
            "未读会话 topic 集合应与未读行一致",
            unreadRows.map { it.topic }.toSet(),
            dotted.map { it.topic }.toSet(),
        )
        assertEquals("徽标应等于未读行数", expected, repo.unread.value)
    }

    /**
     * 等行级未读 Flow 收敛到 [expected](D7①:徽标是 Room Flow,写库后不同步可见)。
     * 用 Robolectric idle looper + 有界轮询驱动主 looper 上的 stateIn 收集者,不引新依赖。
     */
    private fun awaitUnread(msg: String, expected: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (repo.unread.value == expected) return
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(msg, expected, repo.unread.value)
    }

    private fun msg(id: String, topic: String, content: String, ts: Long) =
        HistoryMessage(id = id, topic = topic, title = "T", content = content, timestampMs = ts)

    private fun page(vararg messages: HistoryMessage, next: String? = null) =
        HistoryPage(messages = messages.toList(), nextId = next)
}
