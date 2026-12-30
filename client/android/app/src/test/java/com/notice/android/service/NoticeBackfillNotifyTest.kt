package com.notice.android.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.core.app.NotificationManagerCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.MainActivity
import com.notice.android.NoticeApp
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.FreezeStats
import com.notice.android.data.HistoryMessage
import com.notice.android.data.HistoryPage
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.data.NoticeRepository
import com.notice.android.data.SuspendKind
import com.notice.android.notify.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Task 10(D7②)用例 #20:后台批量补回的通知分流 —— 汇总通知。
 *
 * 走生产链路断言,而不是把逻辑重写一遍:内存 Room + 注入取页器喂 NoticeRepository.historySync,
 * 真起 NoticeService(NoticeApp.overrideRepositoryForTest 注入仓库 + 空 watchdog runner),
 * 最后由 ShadowNotificationManager 观察实际投递到 NotificationManager 的通知 id 与条数:
 * - N=3 ⇒ 只投递一条汇总(NotificationHelper.NOTIFICATION_ID_SUMMARY=1002),messageIdFor 单条未投递;
 * - N=1 ⇒ 反之(仍走既有 NoticeRepository.newMessages 单条路径);
 * - live 与补回命中同一条 ⇒ notify 总数恰好 1(去重,不得双弹);
 * - 易漏点①:1002 必须登记进 activeMessageIds ⇒ NotificationHelper.clearMessage 能取消它(回前台不残留);
 * - 易漏点②:汇总通知必须有 contentIntent(点开进会话列表 MainActivity)。
 *
 * 也覆盖 NotificationHelper.summaryTitle/summaryText 的文案口径(标题「收到 N 条消息」;正文最多 3 个会话名 + 「等」)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeBackfillNotifyTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private val fetcher = FakeFetcher()
    private val stats = NoopFreezeStats()
    private val services = mutableListOf<ServiceController<*>>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(app, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = app,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            historyFetcher = fetcher::fetch,
            stats = stats,
        )
        app.overrideRepositoryForTest(repo)
        // watchdog 换成空实现:本类只钉通知分流接线,不碰网络/重连(心跳/入口仍会过这个 runner)。
        SuspendWatchdogHook.runner = { _, _, _ ->
            RecoverResult(triggered = false, inserted = 0, reconnected = false, kind = SuspendKind.NONE)
        }
        // 后台:补回/实时消息都要走通知门控。
        repo.setForeground(false)
    }

    @After
    fun tearDown() {
        services.forEach { c -> runCatching { c.destroy() } }
        services.clear()
        // 清对象级静态状态(activeMessageIds)与 shadow 通知,避免跨用例串味。
        NotificationHelper.clearMessage(app)
        nm().cancelAll()
        SuspendWatchdogHook.runner = defaultRunner
        app.resetRepositoryForTest()
        // 刻意不 db.close():Robolectric 下 Room close() 有已知死锁 flake(client/AGENTS §11)。
    }

    // ---------------- #20-a:N=3 ⇒ 一条汇总,单条通知不投递 ----------------

    @Test
    fun threeMessageBackfillPostsOneSummaryAndNoSingleMessageNotification() = runBlocking {
        startService()
        val now = System.currentTimeMillis()
        fetcher.handler = { _ ->
            page(
                msg("101", "notice/a", now - 3_000),
                msg("102", "notice/b", now - 2_000),
                msg("103", "notice/a", now - 1_000),
            )
        }
        val before = shadowOf(nm()).size()

        val inserted = repo.historySync(baseUrl = "http://test.invalid", token = "t")
        idle()

        assertEquals("本批应入库 3 条", 3, inserted)
        assertEquals("N=3 只允许投递一条通知", 1, shadowOf(nm()).size() - before)
        assertNotNull(
            "N>1 必须发汇总通知(固定 id 1002)",
            shadowOf(nm()).getNotification(NotificationHelper.NOTIFICATION_ID_SUMMARY),
        )
        assertNull(
            "N>1 必须抑制该批的 newMessages 单条通知",
            shadowOf(nm()).getNotification(NotificationHelper.messageIdFor(idOnly("103"))),
        )
        assertEquals(
            "收到 3 条消息",
            shadowOf(nm()).getNotification(NotificationHelper.NOTIFICATION_ID_SUMMARY)!!
                .extras.getString(Notification.EXTRA_TITLE),
        )
    }

    // ---------------- #20-b:N=1 ⇒ 仍走既有单条消息通知 ----------------

    @Test
    fun singleMessageBackfillKeepsSingleMessageNotification() = runBlocking {
        startService()
        val now = System.currentTimeMillis()
        fetcher.handler = { _ -> page(msg("201", "notice/a", now - 1_000)) }
        val before = shadowOf(nm()).size()

        val inserted = repo.historySync(baseUrl = "http://test.invalid", token = "t")
        idle()

        assertEquals("本批应入库 1 条", 1, inserted)
        assertEquals("N=1 只允许投递一条通知", 1, shadowOf(nm()).size() - before)
        assertNotNull(
            "N=1 仍走 messageIdFor 的单条消息通知(行为不变)",
            shadowOf(nm()).getNotification(NotificationHelper.messageIdFor(idOnly("201"))),
        )
        assertNull(
            "N=1 不得发汇总通知",
            shadowOf(nm()).getNotification(NotificationHelper.NOTIFICATION_ID_SUMMARY),
        )
    }

    // ---------------- #20-c:live 与补回命中同一条 ⇒ 只发一条 ----------------

    @Test
    fun liveAndBackfillHittingTheSameMessagePostExactlyOneNotification() = runBlocking {
        startService()
        val now = System.currentTimeMillis()
        // 基线含前台服务常驻通知(1001)等既有条目 ⇒ 只按**增量**断言"本次事件投递了几条"。
        val before = shadowOf(nm()).size()

        // live 先到:后台 ⇒ 单条消息通知。
        repo.injectIncomingForTest("notice", "T", "B", id = "srv-1", timestampMs = now - 1_000)
        idle()
        assertEquals("live 一条即一条通知", before + 1, shadowOf(nm()).size())

        // 同一批补回同一条(同 id 同指纹)⇒ 判重跳过,不得再弹。
        fetcher.handler = { _ -> page(msg("srv-1", "notice", now - 1_000, content = "B")) }
        assertEquals("同一批补回同一条:判重后入库 0 条", 0, repo.historySync(baseUrl = "http://test.invalid", token = "t"))
        idle()

        assertEquals("live 与补回同批只发一条通知", before + 1, shadowOf(nm()).size())
        assertNotNull(
            "留下来的应是 live 的单条消息通知",
            shadowOf(nm()).getNotification(NotificationHelper.messageIdFor(idOnly("srv-1"))),
        )
        assertNull(
            "不得因补回再发汇总",
            shadowOf(nm()).getNotification(NotificationHelper.NOTIFICATION_ID_SUMMARY),
        )
    }

    // ---------------- 易漏点①:1002 进 activeMessageIds ⇒ clearMessage 能取消 ----------------

    @Test
    fun summaryNotificationIsCancelledByClearMessage() {
        val nm = nm()
        NotificationManagerCompat.from(app).notify(
            NotificationHelper.NOTIFICATION_ID_SUMMARY,
            NotificationHelper.summaryNotification(app, 3, listOf("notice/a", "notice/b")),
        )
        assertNotNull(
            "铺路:汇总通知应已投递",
            shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_SUMMARY),
        )

        NotificationHelper.clearMessage(app)

        assertNull(
            "固定 id 1002 必须登记进 activeMessageIds,否则 clearMessage 取消不掉(回前台残留)",
            shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_SUMMARY),
        )
    }

    // ---------------- 易漏点②:汇总通知必须有 contentIntent ----------------

    @Test
    fun summaryNotificationHasContentIntentIntoConversationList() {
        val n = NotificationHelper.summaryNotification(app, 3, listOf("notice/a"))
        assertEquals("汇总通知 number = 本批 count", 3, n.number)
        val pi = n.contentIntent
        assertNotNull("汇总通知必须可点(contentIntent 不得为空)", pi)
        assertEquals(
            "点开应进会话列表 MainActivity",
            MainActivity::class.java.name,
            shadowOf(pi).savedIntent.component?.className,
        )
    }

    // ---------------- 文案口径(纯函数) ----------------

    @Test
    fun summaryTitleAndTextFollowContract() {
        assertEquals("收到 8 条消息", NotificationHelper.summaryTitle(8))
        assertEquals("notice/a、notice/b、notice/c", NotificationHelper.summaryText(listOf("notice/a", "notice/b", "notice/c")))
        assertEquals(
            "会话名最多 3 个,超出加「等」",
            "notice/a、notice/b、notice/c 等",
            NotificationHelper.summaryText(listOf("notice/a", "notice/b", "notice/c", "notice/d")),
        )
        assertNull("无会话名时正文留空", NotificationHelper.summaryText(emptyList()))
    }

    // ---------------- helpers ----------------

    private fun nm(): NotificationManager =
        app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** 启动生产 Service(onStartCommand → startListening 订阅 newMessages/backfillBatches)。 */
    private fun startService(): ServiceController<NoticeService> {
        val c = Robolectric.buildService(NoticeService::class.java).create()
        services += c
        c.startCommand(0, 0)
        idle()
        return c
    }

    /** 只需 id 参与 messageIdFor 哈希时的最小实体。 */
    private fun idOnly(id: String) = NoticeMessageEntity(
        id = id, topic = "notice", title = "T", content = "C", timestamp = 0L,
    )

    private fun msg(id: String, topic: String, ts: Long, content: String = "B-" + id) =
        HistoryMessage(id = id, topic = topic, title = "T", content = content, timestampMs = ts)

    private fun page(vararg messages: HistoryMessage) = HistoryPage(messages = messages.toList(), nextId = null)

    private class FakeFetcher {
        var handler: (String?) -> HistoryPage? = { null }
        @Suppress("UNUSED_PARAMETER")
        fun fetch(baseUrl: String, token: String, cursor: String?): HistoryPage? = handler(cursor)
    }

    /** 补洞统计 no-op(不落盘,避免用例之间共享 prefs)。 */
    private class NoopFreezeStats : FreezeStats {
        override fun readLastSeenAtMs(): Long = 0L
        override fun writeLastSeenAtMs(nowMs: Long) {}
        override fun markSuspend(gapMs: Long, kind: SuspendKind, nowMs: Long) {}
        override fun noteResume(nowMs: Long) {}
        override fun noteBackfillInserted(n: Int, nowMs: Long) {}
        override fun suspendCountIn24h(nowMs: Long): Int = 0
        override fun lastGapMs(): Long = 0L
        override fun lastResumeAtMs(): Long = 0L
        override fun lastInsertedCount(): Int = 0
        override fun hintShownToday(nowMs: Long): Boolean = false
        override fun markHintShown(nowMs: Long) {}
        override fun resumeCursor(): String? = null
        override fun setResumeCursor(cursor: String?, nowMs: Long) {}
        override fun watermarkId(): String? = null
        override fun setWatermarkId(id: String?) {}
        override fun finishBackfill() {}
        override fun pagesThisHour(nowMs: Long): Int = 0
        override fun recordPages(n: Int, nowMs: Long) {}
    }

    private companion object {
        /** 类加载时(任何用例替换 runner 之前)抓一份默认实现,供 @After 还原。 */
        val defaultRunner = SuspendWatchdogHook.runner
    }
}
