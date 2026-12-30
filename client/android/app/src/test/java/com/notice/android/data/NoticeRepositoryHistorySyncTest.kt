package com.notice.android.data

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.service.BACKFILL_MAX_AGE_MS
import com.notice.android.service.BACKFILL_MAX_PAGES
import com.notice.android.service.PAGE_BUDGET_PER_HOUR
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 历史补洞([NoticeRepository.historySync])接线级测试 —— 计划 Task 3(G2 补洞正确性可测化)。
 *
 * 依赖 Task 3 引入的**取页接缝**:`NoticeRepository.historyFetcher` 可注入 fake,
 * 配合内存 Room,让「判重 / 翻页停止 / 入库 / 通知」这套接线第一次能在 JVM 上被测到。
 *
 * 覆盖计划 Task 3 用例 #1/#2/#3/#4/#7/#8/#13/#14/#15/#17、
 * Task 4 用例 #5/#5b/#12/#10(原子化 + force + 返回 inserted)、
 * Task 5 用例 #16/#18/#11(水位线 + 断点续传 + 批次豁免 trim)与 `newestNumericId()` 口径。
 * 用 `runBlocking`(依赖树里没有 kotlinx-coroutines-test),写法照 [NoticeRepositoryIncomingTest]。
 *
 * 行数断言一律查 DAO(`stored()`),不查 `repo.messages`:后者的首帧来自 `init` 里
 * `scope.launch(Dispatchers.IO) { reloadMessages() }` 的异步加载,直接往 DAO 塞行时读它会**竞态**;
 * 补洞自己入库后会 `reloadMessages()`,但「页内全已存在 ⇒ 不重载」这条路径下它仍是旧值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryHistorySyncTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private lateinit var repo: NoticeRepository
    private lateinit var repoScope: CoroutineScope
    private val fetcher = FakeHistoryFetcher()
    private val stats = FakeFreezeStats()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
        fetcher.reset()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = dao,
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            historyFetcher = fetcher::fetch,
            stats = stats,
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        db.close()
    }

    // ---------------- #1 隔周期同文必须入库(回归守卫) ----------------

    /**
     * 设备上那版缺陷的本地同构:同 topic、同正文、相差 1 天、不同服务端 id
     * (quark「连续签到 N 天」7 天回绕)。旧实现 `existsByFingerprint` 会逐条 SKIP ⇒ 永久丢失。
     * 期望:新消息必须入库,两条都保留。
     */
    @Test
    fun crossCycleIdenticalContentIsBackfilled() = runBlocking {
        val now = System.currentTimeMillis()
        val oneDayMs = 24L * 60 * 60 * 1000
        val content = "✅ 签到成功！连续签到 3 天  "
        insertLocal("24", "notice/quark", content, now - oneDayMs - 60_000)
        fetcher.handler = { _ -> page(msg("61", "notice/quark", content, now - 60_000)) }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("跨天同文不同 id 必须补回(不能按指纹判重)", 2, stored().size)
        assertTrue("新消息应以其服务端 id 入库", stored().any { it.id == "61" })
    }

    // ---------------- #2 页内全部已存在 ⇒ break,fetcher 只调 1 次 ----------------

    @Test
    fun pageAllExistingBreaksAfterFirstFetch() = runBlocking {
        val now = System.currentTimeMillis()
        insertLocal("1", "notice", "A", now - 1_000)
        insertLocal("2", "notice", "B", now - 2_000)
        fetcher.handler = { _ ->
            page(
                msg("1", "notice", "A", now - 1_000),
                msg("2", "notice", "B", now - 2_000),
                next = "cursor-2",
            )
        }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("整页全已存在应立即停止翻页", 1, fetcher.count)
        assertEquals("不得重复入库", 2, stored().size)
    }

    // ---------------- #3 页内出现早于 7 天的消息 ⇒ 停止翻页(Task 5 改口径) ----------------

    @Test
    fun messageOlderThanBackfillMaxAgeStopsPaging() = runBlocking {
        val now = System.currentTimeMillis()
        // 旧口径是 24h;Task 5 起由 BACKFILL_MAX_AGE_MS(7 天)判定(>24h 但 <7 天必须补,见 #16)。
        fetcher.handler = { _ ->
            page(msg("9", "notice", "old", now - BACKFILL_MAX_AGE_MS - 1_000), next = "cursor-9")
        }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("早于 7 天即整体停止,不再翻后续页", 1, fetcher.count)
        assertEquals("7 天外的消息不入库", 0, stored().size)
    }

    // ---------------- #4 超过 BACKFILL_MAX_PAGES ⇒ 最多 20 页(Task 5 取代 MAX_PAGES=5) ----------------

    @Test
    fun pagingIsCappedAtMaxPages() = runBlocking {
        val now = System.currentTimeMillis()
        var n = 0
        fetcher.handler = { _ ->
            n += 1
            page(msg("p$n", "notice", "body-$n", now - n * 1_000L), next = "cursor-$n")
        }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("最多翻 BACKFILL_MAX_PAGES 页", BACKFILL_MAX_PAGES, fetcher.count)
        assertEquals(BACKFILL_MAX_PAGES, stored().size)
    }

    // ---------------- #7 已存行是本机发出(isOutgoing)⇒ 判为同一条 ----------------

    @Test
    fun existingOutgoingRowClaimsHistoryMessage() = runBlocking {
        val now = System.currentTimeMillis()
        insertLocal("local-1", "notice", "hi", now - 3_600_000, isOutgoing = true)
        fetcher.handler = { _ -> page(msg("srv-9", "notice", "hi", now - 3_500_000), next = "cursor-x") }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("Δt > 5s 但已存行是 isOutgoing ⇒ 仍判同一条,不得重复入库", 1, stored().size)
        assertEquals(1, fetcher.count)
    }

    // ---------------- #8 fetcher 返回 null ⇒ 不抛、静默停止 ----------------

    @Test
    fun nullFetcherResultStopsSilently() = runBlocking {
        fetcher.handler = { null }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertEquals(1, fetcher.count)
        assertEquals(0, stored().size)
    }

    // ---------------- #13 nextId 缺失 / 重复 / 页内乱序 ----------------

    @Test
    fun missingNextIdStopsAfterOnePage() = runBlocking {
        val now = System.currentTimeMillis()
        fetcher.handler = { _ -> page(msg("m1", "notice", "one", now - 1_000), next = null) }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertEquals("nextId 缺失 ⇒ 只翻一页", 1, fetcher.count)
        assertEquals(1, stored().size)
    }

    @Test
    fun repeatedNextIdTerminatesWithoutDuplicating() = runBlocking {
        val now = System.currentTimeMillis()
        fetcher.handler = { _ ->
            page(msg("m1", "notice", "same", now - 1_000), next = "same-cursor")
        }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertTrue("重复 nextId 不得死循环,页数受 BACKFILL_MAX_PAGES 约束", fetcher.count <= BACKFILL_MAX_PAGES)
        assertEquals("重复页不得重复入库", 1, stored().size)
    }

    @Test
    fun outOfOrderWithinPageStillInsertsAll() = runBlocking {
        val now = System.currentTimeMillis()
        // 页内时间戳乱序(全在 24h 窗内):不得因顺序问题提前 break / 漏消息。
        fetcher.handler = { _ ->
            page(
                msg("a", "notice", "A", now - 3_600_000),
                msg("b", "notice", "B", now - 1_800_000),
                msg("c", "notice", "C", now - 7_200_000),
            )
        }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertEquals("页内乱序但均在窗内 ⇒ 三条全部入库", 3, stored().size)
        assertEquals(1, fetcher.count)
    }

    // ---------------- #14 fetcher 抛异常 ⇒ 被吞、不污染节流、不影响后续调度 ----------------

    @Test
    fun fetcherExceptionIsSwallowedAndDoesNotPoisonThrottle() = runBlocking {
        val now = System.currentTimeMillis()
        fetcher.handler = { throw IllegalStateException("boom") }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")   // 不得抛出

        assertEquals("异常不得产生任何入库", 0, stored().size)
        assertEquals(1, fetcher.count)

        // 节流时间戳仍被更新(现状语义:补洞发起时刷新,失败也刷新)⇒ 紧随其后的一次被抑制。
        fetcher.handler = { _ -> page(msg("ok", "notice", "ok", now)) }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertEquals("异常不得破坏节流状态", 1, fetcher.count)

        // 模拟"60s 之后":清掉节流时间戳(测试接缝只有反射)⇒ 后续调度恢复正常。
        resetHistorySyncThrottle()
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        assertEquals("异常不得影响后续调度", 2, fetcher.count)
        assertEquals(1, stored().size)
    }

    // ---------------- #15 id 撞号派生主键(storageId) ----------------

    @Test
    fun idCollisionOnBackfillUsesDerivedPrimaryKey() = runBlocking {
        val now = System.currentTimeMillis()
        insertLocal("7", "notice/A", "第一条", now - 3_600_000)
        fetcher.handler = { _ -> page(msg("7", "notice/B", "第二条", now - 3_500_000)) }

        repo.historySync(baseUrl = "http://test.invalid", token = "t")

        assertEquals("id 撞号但内容不同 ⇒ 两条都保留", 2, stored().size)
        assertTrue("原 id 行应保留", stored().any { it.id == "7" })
        assertTrue("新消息应用派生主键入库", stored().any { it.id.startsWith("7#") })
    }

    // ---------------- #17 双来源同一条(live 载荷 + /messages 补回) ----------------

    /** 有 id:靠 sameIdRow 短路 ⇒ 只入库一次、未读只 +1、只发射一次事件。 */
    @Test
    fun dualSourceSameIdDedupesAndDoesNotDoubleNotify() = runBlocking {
        val now = System.currentTimeMillis()
        repo.setForeground(false)
        val events = mutableListOf<NoticeMessageEntity>()
        val job = launch(Dispatchers.Unconfined) { repo.newMessages.collect { events += it } }
        yield()

        repo.injectIncomingForTest("notice", "T", "B", id = "srv-1", timestampMs = now - 1_000)
        assertEquals(1, stored().size)
        awaitUnread(1)

        fetcher.handler = { _ -> page(msg("srv-1", "notice", "B", now - 1_000)) }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        yield()

        assertEquals("双来源同一条只入库一次", 1, stored().size)
        awaitUnread(1)   // 双来源同一条未读只 +1
        assertEquals("双来源同一条只发射一次新消息事件", 1, events.size)
        job.cancel()
    }

    /** 无 id:入库主键退化为指纹,靠 5s 窗认领 ⇒ 同样只入库一次、未读只 +1。 */
    @Test
    fun dualSourceWithoutIdUsesWindowToDedupe() = runBlocking {
        val now = System.currentTimeMillis()
        repo.setForeground(false)
        val events = mutableListOf<NoticeMessageEntity>()
        val job = launch(Dispatchers.Unconfined) { repo.newMessages.collect { events += it } }
        yield()

        repo.injectIncomingForTest("notice", "T", "B2", id = null, timestampMs = now)
        assertEquals(1, stored().size)
        awaitUnread(1)

        // 补洞回来的同文不同 id,时间戳在 5s 窗内 ⇒ 判为同一条。
        fetcher.handler = { _ -> page(msg("900", "notice", "B2", now + 1_000)) }
        repo.historySync(baseUrl = "http://test.invalid", token = "t")
        yield()

        assertEquals("无 id 双来源靠 5s 窗去重,只入库一次", 1, stored().size)
        awaitUnread(1)
        assertEquals(1, events.size)
        job.cancel()
    }

    // ================= Task 4:补洞原子化 + force 语义 + 返回 inserted =================

    private val base = "http://test.invalid"

    /**
     * #5:距上次 <60s 的**常规**触发被节流 —— 返回 0 且 fetcher 不被调用。
     * 旧签名返回 Unit,本用例同时守住 Task 4 的「返回 inserted 条数」新契约。
     */
    @Test
    fun recentRegularSyncIsThrottledAndReturnsZero() = runBlocking {
        val now = System.currentTimeMillis()
        fetcher.handler = { _ -> page(msg("1", "notice", "A", now)) }

        assertEquals("首次补洞应返回入库条数", 1, repo.historySync(baseUrl = base, token = "t"))
        assertEquals("60s 内的常规触发必须返回 0", 0, repo.historySync(baseUrl = base, token = "t"))
        assertEquals("被节流时不得取页", 1, fetcher.count)
        assertEquals(1, stored().size)
    }

    /**
     * #5b:30 秒前刚常规补洞 ⇒ 立刻 force=true **仍必须补上**。
     * 守住「force 只绕常规 60s 节流」且这里**没有**第二个静默 return ——
     * 否则「30 秒前刚常规补洞、随后进程被冻 40 分钟 → 解冻即恢复」会被静默吞掉。
     */
    @Test
    fun forceBypassesThrottleRightAfterARegularSync() = runBlocking {
        val now = System.currentTimeMillis()
        setHistorySyncThrottle(now - 30_000)   // 距上次补洞 30s(<60s)
        fetcher.handler = { _ -> page(msg("2", "notice", "B", now)) }

        assertEquals("30s 前刚补过 ⇒ 常规触发仍被 60s 节流", 0, repo.historySync(baseUrl = base, token = "t"))
        assertEquals("节流命中不得取页", 0, fetcher.count)

        assertEquals(
            "force 必须绕过 60s 并把这一批补上",
            1,
            repo.historySync(baseUrl = base, token = "t", force = true),
        )
        assertEquals(1, fetcher.count)
        assertTrue(stored().any { it.id == "2" })
    }

    /**
     * #12:force **也刷新** lastHistorySyncAt(D2 裁定)⇒ force 之后 1 秒内的常规触发仍被抑制。
     * mutation(force 不刷新时间戳)下:紧随其后的常规调用会再取一页 ⇒ 变红。
     */
    @Test
    fun forceRefreshesThrottleSoRegularTriggerIsSuppressed() = runBlocking {
        val now = System.currentTimeMillis()
        fetcher.handler = { _ -> page(msg("3", "notice", "C", now)) }

        assertEquals(1, repo.historySync(baseUrl = base, token = "t", force = true))
        // 距 force 调用仅 ~ms(<1s,远小于 60s);若 force 未刷新时间戳,这里会再取一页。
        assertEquals("force 之后 1 秒内的常规触发必须被抑制", 0, repo.historySync(baseUrl = base, token = "t"))
        assertEquals(1, fetcher.count)
    }

    /**
     * #10a:两个并发(force=false)调用必须**串行** —— 第一个仍持 syncMutex 时,
     * 第二个连节流判定都进不去,因此 fetcher 只被调用一次。
     * mutation(去掉 syncMutex)下:第二个会立刻返回 ⇒ 本用例变红。
     */
    @Test
    fun concurrentCallsAreSerializedAndFetcherRunsOnce() = runBlocking {
        val now = System.currentTimeMillis()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        fetcher.handler = { _ -> page(msg("c1", "notice", "C1", now - 1_000)) }
        fetcher.onEnter = { entered.countDown(); gate.await() }

        val a = launch(Dispatchers.IO) { runCatching { repo.historySync(baseUrl = base, token = "t") } }
        assertTrue("第一个调用应进入取页", entered.await(5, TimeUnit.SECONDS))
        val b = launch(Dispatchers.IO) { runCatching { repo.historySync(baseUrl = base, token = "t") } }

        // 第一个仍在临界区内(被 gate 挡住)⇒ 第二个必须阻塞在 syncMutex 上,不能返回。
        // finally 释放闸门:即使断言失败,也不能把 a 永久钉在 gate 上(否则测试挂到看门狗)。
        try {
            val bReturnedEarly = withTimeoutOrNull(500) { b.join(); true } ?: false
            assertFalse("第二个调用不得在第一个仍持锁时完成(否则临界区没生效)", bReturnedEarly)
        } finally {
            gate.countDown()
        }
        a.join()
        b.join()
        assertEquals("第二个被同步后的节流抑制 ⇒ 只取一页", 1, fetcher.count)
        assertEquals(1, fetcher.maxConcurrent)
    }

    /**
     * #10b:两个并发 force=true 调用(force 绕过节流 ⇒ 两个都要求进临界区)必须串行:
     * 同一时刻最多 1 个在取页,且只入库一次、_backlog 不双计。
     * mutation(去掉 syncMutex)下:第二个与第一个同时在取页内(maxConcurrent=2)⇒ 变红。
     */
    @Test
    fun concurrentForcedCallsDoNotDoubleCountBacklog() = runBlocking {
        val now = System.currentTimeMillis()
        // 布置「回前台后的离线积压」条件(foreground + wasAway + 距 CONNECTED 在窗口内)。
        repo.setForeground(false)
        repo.setForeground(true)
        repo.noteConnectedForTest(now - 50)

        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        fetcher.handler = { _ -> page(msg("c2", "notice", "C2", now - 1_000)) }
        fetcher.onEnter = { entered.countDown(); gate.await() }

        val a = launch(Dispatchers.IO) { runCatching { repo.historySync(baseUrl = base, token = "t", force = true) } }
        assertTrue("第一个调用应进入取页", entered.await(5, TimeUnit.SECONDS))
        val b = launch(Dispatchers.IO) { runCatching { repo.historySync(baseUrl = base, token = "t", force = true) } }
        // 等第二个也尝试进入取页:mutation 下会成功(2),串行下永远不会。
        withTimeoutOrNull(500) { while (fetcher.maxConcurrent < 2) delay(5) }

        gate.countDown()
        a.join()
        b.join()
        assertEquals("临界区不得交叉(同一时刻最多 1 个取页)", 1, fetcher.maxConcurrent)
        assertEquals("同一批只入库一次", 1, stored().size)
        assertEquals("_backlog 不得双计", 1, repo.backlog.value)
    }

    // ================= Task 5:D6 水位线 + 断点续传 + 批次豁免 trim =================

    /** #16:跨 >24h(但在 7 天内)的空档仍必须补齐 —— 旧 24h 硬边界会把它整段丢掉。 */
    @Test
    fun gapOlderThan24hIsStillBackfilled() = runBlocking {
        val now = System.currentTimeMillis()
        val hour = 60 * 60 * 1000L
        insertLocal("10", "notice", "anchor", now - 48 * hour)   // 本地锚点(48h 前)
        fetcher.handler = { _ ->
            page(
                msg("13", "notice", "m13", now - 26 * hour),
                msg("12", "notice", "m12", now - 27 * hour),
                msg("11", "notice", "m11", now - 28 * hour),
                msg("10", "notice", "anchor", now - 48 * hour),
            )
        }

        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals(">24h 的空档必须补齐(7 天窗口)", 3, inserted)
        assertTrue(stored().any { it.id == "11" })
        assertTrue(stored().any { it.id == "12" })
        assertTrue(stored().any { it.id == "13" })
        assertEquals(4, stored().size)
    }

    /**
     * #18(核心):分两批补 —— 先给 1 页配额 ⇒ 只补最新一段并留断点;
     * 再跑 ⇒ 从断点把**更旧的半段**补齐,证明分批实现没跳过旧缺口。
     */
    @Test
    fun interruptedBackfillResumesOlderHalfWithoutSkipping() = runBlocking {
        val now = System.currentTimeMillis()
        val hour = 60 * 60 * 1000L
        insertLocal("10", "notice", "anchor", now - 42 * hour)
        val pageNewest = page(
            msg("30", "notice", "a30", now - 1 * hour),
            msg("29", "notice", "a29", now - 2 * hour),
            next = "c2",
        )
        val pageOlder = page(
            msg("20", "notice", "b20", now - 40 * hour),
            msg("19", "notice", "b19", now - 41 * hour),
            next = null,
        )
        fetcher.handler = { cursor -> if (cursor == null) pageNewest else pageOlder }

        // —— 第一批:本小时只剩 1 页配额 ——
        stats.pages = PAGE_BUDGET_PER_HOUR - 1
        assertEquals("第一批只补最新一段", 2, repo.historySync(baseUrl = base, token = "t"))
        assertEquals(listOf<String?>(null), fetcher.cursors)
        assertTrue(stored().any { it.id == "30" })
        assertTrue(stored().any { it.id == "29" })
        assertFalse("更旧半段本批不得被跳过(也还没补)", stored().any { it.id == "20" })
        assertEquals("未补完必须留断点(next_id)", "c2", stats.resumeCursor())

        // —— 第二批:配额恢复 + 距上次 >60s(模拟下一小时的下一次调度)——
        //    Phase 1 命中水位线后由 Phase 2 从断点续传。
        stats.pages = 0
        setHistorySyncThrottle(0L)
        assertEquals("第二批把更旧的半段补齐", 2, repo.historySync(baseUrl = base, token = "t"))
        assertTrue(stored().any { it.id == "20" })
        assertTrue(stored().any { it.id == "19" })
        assertNull("补完 ⇒ 清断点", stats.resumeCursor())
        assertEquals(
            "第二批 = Phase1(命中水位线,不再往更旧翻)+ Phase2(断点续传)",
            listOf<String?>(null, null, "c2"),
            fetcher.cursors,
        )
    }

    /** #11:补回 300 条后仍在库,且通知指向的行可打开;批次豁免一轮 trim(库允许暂时超过 MESSAGES_LIMIT)。 */
    @Test
    fun backfilledBatchIsExemptFromTrimAndNewestIsOpenable() = runBlocking {
        val now = System.currentTimeMillis()
        // 预置 300 条旧行(非数值 id,不参与水位线)⇒ 补回 300 条后总数 600 > MESSAGES_LIMIT(500)。
        for (i in 0 until 300) {
            insertLocal("old-$i", "notice/old", "old-$i", now - (10_000L + i) * 1_000)
        }
        // 服务端 6 页 × 50 条 = 300 条(id 300..1,页内最新在前)。
        val pages = (0 until 6).map { p ->
            val msgs = (0 until 50).map { k ->
                val n = 300 - (p * 50 + k)
                msg("$n", "notice", "body-$n", now - (300 - n + 1) * 1_000L)
            }
            page(*msgs.toTypedArray(), next = if (p < 5) "pg${p + 1}" else null)
        }
        fetcher.handler = { cursor ->
            if (cursor == null) pages[0] else pages[cursor.removePrefix("pg").toInt()]
        }

        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("补回 300 条", 300, inserted)
        assertEquals("批次豁免一轮 trim ⇒ 600 条都还在", 600, stored().size)
        // 通知指向的行(本批最新 id=300)可打开
        assertNotNull("通知指向的行必须可打开", dao.findById("300"))
        assertEquals("300", dao.recentByTopic("notice", 1).firstOrNull()?.id)
        assertNotNull("批内最旧的一条同样不得被本批 trim 吃掉", dao.findById("1"))
    }

    /** 水位线命中(本地已有且 id ≤ watermark)⇒ 立即停止,不再往更旧翻页。 */
    @Test
    fun watermarkHitStopsPagingWithoutFetchingOlderPages() = runBlocking {
        val now = System.currentTimeMillis()
        insertLocal("100", "notice", "anchor", now - 10_000)
        stats.watermark = "100"
        fetcher.handler = { _ ->
            page(
                msg("101", "notice", "new", now - 1_000),
                msg("100", "notice", "anchor", now - 10_000),
                next = "c-old",
            )
        }

        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("水位线之上的新消息要补", 1, inserted)
        assertEquals("命中水位线即停,不得再翻更旧页", 1, fetcher.count)
        assertTrue(stored().any { it.id == "101" })
    }

    // ---- D6:MessageDao.newestNumericId()(期望值按真 SQLite 实测校正) ----

    @Test
    fun newestNumericIdIsNullWhenOnlyLocalOrDerivedKeys() = runBlocking {
        insertLocal("local-1", "notice", "a", 1_000)
        insertLocal("x#y", "notice", "b", 2_000)
        assertNull("local-* 与 x#y 都不是服务端数值 id", dao.newestNumericId())
    }

    @Test
    fun newestNumericIdPicksMaxNumericAndExcludesDerivedKeys() = runBlocking {
        insertLocal("7", "notice", "a", 1_000)
        insertLocal("63", "notice", "b", 2_000)
        insertLocal("80#123", "notice", "c", 3_000)
        assertEquals("80#123 必须被 NOT LIKE '%#%' 排除 ⇒ 63(不是 80)", "63", dao.newestNumericId())
    }

    @Test
    fun newestNumericIdIsNullWhenOnlyDerivedKey() = runBlocking {
        insertLocal("80#123", "notice", "c", 3_000)
        assertNull(dao.newestNumericId())
    }

    // ---------------- helpers ----------------

    /** 库里现有消息(按时间倒序,上限远大于本测试用到的条数)。 */
    private suspend fun stored(): List<NoticeMessageEntity> = dao.recent(1_000)

    private suspend fun insertLocal(
        id: String,
        topic: String,
        content: String,
        ts: Long,
        isOutgoing: Boolean = false,
    ) {
        dao.upsert(
            NoticeMessageEntity(
                id = id,
                topic = topic,
                title = "T",
                content = content,
                timestamp = ts,
                isOutgoing = isOutgoing,
                fingerprint = fingerprint(topic, content),
            )
        )
    }

    private fun msg(id: String, topic: String, content: String, ts: Long) =
        HistoryMessage(id = id, topic = topic, title = "T", content = content, timestampMs = ts)

    private fun page(vararg messages: HistoryMessage, next: String? = null) =
        HistoryPage(messages = messages.toList(), nextId = next)

    /**
     * 反射把补洞节流时间戳拨到指定时刻(依赖树没有 kotlinx-coroutines-test、也没有时钟接缝,只能如此)。
     */
    private fun setHistorySyncThrottle(ms: Long) {
        val f = NoticeRepository::class.java.getDeclaredField("lastHistorySyncAt")
        f.isAccessible = true
        f.setLong(repo, ms)
    }

    /** 模拟"距上次补洞已超过 60s"。 */
    private fun resetHistorySyncThrottle() = setHistorySyncThrottle(0L)

    /**
     * 记录每次取页游标、按 handler 返回页的 fake 取页器。
     * 带并发观测(active/maxConcurrent)与 onEnter 阻塞钩子,供 #10 强制两个调用在临界区交叉。
     */
    private class FakeHistoryFetcher {
        private val cursorsLock = Any()
        private val _cursors = mutableListOf<String?>()
        val cursors: List<String?> get() = synchronized(cursorsLock) { _cursors.toList() }

        var handler: (String?) -> HistoryPage? = { null }

        /** 进入取页后立即执行(可在其中 await 闸门,把第一个调用钉在临界区内)。 */
        var onEnter: (() -> Unit)? = null

        private val activeLock = Any()
        private var active = 0
        private var max = 0

        /** 同一时刻最多有几个取页调用在执行(mutation 去掉 Mutex 时会 >1)。 */
        val maxConcurrent: Int get() = synchronized(activeLock) { max }

        val count: Int get() = cursors.size

        fun reset() {
            synchronized(cursorsLock) { _cursors.clear() }
            synchronized(activeLock) { active = 0; max = 0 }
            onEnter = null
            handler = { null }
        }

        @Suppress("UNUSED_PARAMETER")
        fun fetch(baseUrl: String, token: String, cursor: String?): HistoryPage? {
            synchronized(cursorsLock) { _cursors += cursor }
            synchronized(activeLock) { active += 1; if (active > max) max = active }
            try {
                onEnter?.invoke()
                return handler(cursor)
            } finally {
                synchronized(activeLock) { active -= 1 }
            }
        }
    }

    /**
     * 等行级未读 Flow 收敛到 [expected](D7①:徽标改由 [MessageDao.observeUnreadCount] 驱动,
     * 写库后不同步可见)。依赖树无 kotlinx-coroutines-test ⇒ Robolectric idle looper + 有界轮询。
     */
    private fun awaitUnread(expected: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (repo.unread.value == expected) return
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("未读徽标未在超时内收敛", expected, repo.unread.value)
    }

    /**
     * 可注入的 [FreezeStats] 假实现:D6 的水位线 / 断点 / D1 页数配额完全可控,
     * 且不落盘(避免测试之间共享 prefs 状态)。
     */
    private class FakeFreezeStats : FreezeStats {
        var watermark: String? = null
        var cursor: String? = null
        var pages: Int = 0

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
        override fun resumeCursor(): String? = cursor
        override fun setResumeCursor(cursor: String?, nowMs: Long) { this.cursor = cursor }
        override fun watermarkId(): String? = watermark
        override fun setWatermarkId(id: String?) { watermark = id }
        override fun finishBackfill() { cursor = null }
        override fun pagesThisHour(nowMs: Long): Int = pages
        override fun recordPages(n: Int, nowMs: Long) { pages += n }
    }
}
