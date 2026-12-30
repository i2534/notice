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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 离线积压计数(R12 F8)仓库级测试:内存 Room + 假内核客户端,不连 MQTT、不触达 native。
 *
 * 依赖 [NoticeRepository.injectIncomingForTest](与生产 `onMessage` 同路径)与新增的
 * [NoticeRepository.noteConnectedForTest](模拟"刚进入 CONNECTED";生产由 `onConnectionState` 打点)。
 * 用 `runBlocking`(依赖树里没有 `kotlinx-coroutines-test`),写法照 [NoticeRepositoryIncomingTest]。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryBacklogTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private lateinit var repoScope: CoroutineScope

    /** Task 8:持久化线索 `lastSeenAtMs` 可控(默认 0 = 无记录 ⇒ 不影响既有用例)。 */
    private val stats = FakeFreezeStats()

    /** Task 8 用例走补洞路径:注入取页器返回固定页。 */
    private var pageHandler: (String?) -> HistoryPage? = { null }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        stats.lastSeenAtMs = 0L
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
            stats = stats,
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        db.close()
    }

    @Test
    fun countsMessagesStoredWhileVisibleRightAfterReconnect() = runBlocking {
        repo.setForeground(false)                            // 先离开前台(否则按 RF4 不计)
        repo.setForeground(true)
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)  // 刚恢复连接(减 1ms 避开 0 边界:0 = 从未连过)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "1")
        assertEquals(1, repo.backlog.value)
        repo.consumeBacklog()
        assertEquals(0, repo.backlog.value)
    }

    @Test
    fun doesNotCountWhenConnectedLongAgo() = runBlocking {
        repo.setForeground(false)
        repo.setForeground(true)
        repo.noteConnectedForTest(nowMs = System.currentTimeMillis() - RECOVERY_WINDOW_MS - 1_000)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "2")
        assertEquals("窗口外不计", 0, repo.backlog.value)
    }

    @Test
    fun doesNotCountWhenAlwaysInForeground() = runBlocking {
        repo.setForeground(true)                             // 从未进过后台
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "3")
        assertEquals("一直在线时不得误报(RF4)", 0, repo.backlog.value)
    }

    /**
     * 回归 ①(R12 修复环,Important):进后台→回前台但**零积压**时 `consumeBacklog()` 不会被调用
     * (UI 只消费 `n>0`),`awaySinceLastConsume` 会残留 true。之后(距回前台已**超过**
     * [RECOVERY_WINDOW_MS])一次网络抖动/Doze 退出的重连刷新 `lastConnectedAtMs`,
     * 此时前台**实时**到达的一条消息**不得**被计成"离线期间收到 N 条"(Review Focus 4:不得误报)。
     *
     * 墙钟无法在单测里前进 120s,故用 [NoticeRepository.noteForegroundSinceForTest] 把"回前台时刻"回拨
     * (生产由 `setForeground(true)` 写同一字段)。
     */
    @Test
    fun doesNotCountLiveMessageAfterStaleAwayFlagOutlivesForegroundWindow() = runBlocking {
        repo.setForeground(false)                            // 进后台:away = true
        repo.setForeground(true)                             // 回前台但零积压 ⇒ 没有任何 consumeBacklog()
        repo.noteForegroundSinceForTest(System.currentTimeMillis() - RECOVERY_WINDOW_MS - 1_000) // "之后":已超出窗口
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)   // 之后一次抖动重连,刷新 lastConnectedAtMs
        repo.injectIncomingForTest("notice", "标题", "正文", id = "4")   // 前台实时到达
        assertEquals("残留标记超过回前台窗口后不得误报(RF4)", 0, repo.backlog.value)
    }

    /**
     * 回归 ②(R12 修复环):`consumeBacklog()` 必须真的清掉 `awaySinceLastConsume`
     * —— 同一 120s 窗口内、消费之后再注入一条不得重新计数。
     */
    @Test
    fun doesNotCountAgainAfterConsumeWithinSameWindow() = runBlocking {
        repo.setForeground(false)
        repo.setForeground(true)
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "5")
        assertEquals(1, repo.backlog.value)                  // 窗口内第一条仍计(主功能)
        repo.consumeBacklog()
        assertEquals(0, repo.backlog.value)
        repo.injectIncomingForTest("notice", "标题", "第二条正文", id = "6")
        assertEquals("consumeBacklog() 之后同窗口内不得再计", 0, repo.backlog.value)
    }

    // ============ Task 8(D4):wasAway 第三来源 —— 冷启动/进程被杀后补回也计数 ============

    /**
     * #9b(正例):**冷启动**场景下 `awaySinceLastConsume` 是初值 false(新进程从没调过
     * `setForeground(false)`),旧实现的两个条件都要求 `wasAway=true` ⇒ 补回永远不计积压
     * (A9:最严重的"进程被杀后重开"场景恰好漏掉)。
     * 第三来源改用**持久化证据** [FreezeStats.readLastSeenAtMs]:距上次"真的跑到代码"
     * ≥ [com.notice.android.service.SUSPEND_THRESHOLD_MS](10 分钟)即视为断档 —— 40 分钟前 ⇒ 计入。
     */
    @Test
    fun coldStartBackfillWithStaleLastSeenCountsBacklog() = runBlocking {
        val now = System.currentTimeMillis()
        stats.lastSeenAtMs = now - 40 * 60 * 1000L        // 40 分钟前(> SUSPEND_THRESHOLD_MS)
        repo.setForeground(true)                          // 冷启动:从未 setForeground(false) ⇒ wasAway=false
        repo.noteConnectedForTest(now - 1)                // 刚 CONNECTED(避开 0 = 从未连过)
        pageHandler = { _ -> page(msg("1", "notice", "A", now - 1_000), msg("2", "notice", "B", now - 2_000)) }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("冷启动 + 持久化证据 40 分钟前 ⇒ 补回的 2 条计入积压", 2, repo.backlog.value)
    }

    /** #9b(对照):同样的冷启动,但 `lastSeenAtMs` 才 1 分钟前(< 阈值)⇒ 不得计入。 */
    @Test
    fun coldStartBackfillWithFreshLastSeenDoesNotCount() = runBlocking {
        val now = System.currentTimeMillis()
        stats.lastSeenAtMs = now - 60_000L                // 1 分钟前(< SUSPEND_THRESHOLD_MS)
        repo.setForeground(true)
        repo.noteConnectedForTest(now - 1)
        pageHandler = { _ -> page(msg("1", "notice", "A", now - 1_000), msg("2", "notice", "B", now - 2_000)) }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("lastSeenAtMs 未超阈值 ⇒ 冷启动也不得计数", 0, repo.backlog.value)
    }

    // ---------------------------- Task 8 测试替身 ----------------------------

    private fun msg(id: String, topic: String, content: String, ts: Long) =
        HistoryMessage(id = id, topic = topic, title = "T", content = content, timestampMs = ts)

    private fun page(vararg messages: HistoryMessage, next: String? = null) =
        HistoryPage(messages = messages.toList(), nextId = next)

    /** 可注入的 [FreezeStats] 假实现:只需 `lastSeenAtMs` 可控,其余给最保守默认值。 */
    private class FakeFreezeStats : FreezeStats {
        var lastSeenAtMs: Long = 0L

        override fun readLastSeenAtMs(): Long = lastSeenAtMs
        override fun writeLastSeenAtMs(nowMs: Long) { lastSeenAtMs = nowMs }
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
}
