package com.notice.android.data

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
 * 「收消息」链路的仓库级测试(内存 Room + 假内核客户端, 不连 MQTT、不触达 native)。
 *
 * 依赖两处可测性接缝:
 *  - [NoticeRepository] 的 `client` 是 [com.notice.android.ffi.NoticeClientInterface](可传 [NoopKernelClient]);
 *  - [NoticeRepository.injectIncomingForTest] 走与生产 `onMessage` 完全相同的路径。
 *
 * 这里覆盖的是**语义**(入库/未读/去重/撞号派生主键/事件); 「仓库 -> UI」的接线由
 * androidTest 的 InjectedMessageUiTest 在真机上覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryIncomingTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private lateinit var repoScope: CoroutineScope

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        db.close()
    }

    @Test
    fun backgroundIncomingIsStoredAndBumpsUnread() {
        runBlocking {
            repo.setForeground(false)
            repo.injectIncomingForTest("notice", "标题", "正文", id = "1")
            assertEquals(1, repo.messages.value.size)
            assertEquals("正文", repo.messages.value.single().content)
            awaitUnread("后台收消息应未读 +1", 1)
        }
    }

    /**
     * D7① 行为变化:前台收到的消息**同样计入行级未读**(旧实现前台恒 0)。
     * 徽标由 [MessageDao.observeUnreadCount] 驱动,是 Room Flow ⇒ 断言前须推进
     * Robolectric 主 looper 与 Room 执行器(依赖树无 kotlinx-coroutines-test,不引新依赖)。
     */
    @Test
    fun foregroundIncomingIsStoredAndCountsAsUnread() {
        runBlocking {
            repo.setForeground(true)
            repo.injectIncomingForTest("notice", "标题", "正文", id = "1")
            assertEquals(1, repo.messages.value.size)
            awaitUnread("D7① 前台收消息也计入行级未读", 1)
        }
    }

    @Test
    fun duplicateFingerprintIsSkippedEvenWithDifferentId() {
        runBlocking {
            // 显式传 timestampMs:两次注入落在同一时间窗内,不依赖两次 System.currentTimeMillis() 相邻(CI 卡顿即 flaky)。
            val t0 = 1_700_000_000_000L
            repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = t0)
            repo.injectIncomingForTest("notice", "标题", "正文", id = "2", timestampMs = t0 + 10)
            assertEquals("同 topic|content 且落在窗口内应判为重复", 1, repo.messages.value.size)
        }
    }

    /**
     * **[真 RED]** 本 bug 正身:正文逐字节恒定(如 `notice/quark` 每天一条「签到成功」)时,
     * 服务端会给出**不同的 id**、时间戳相差 24h。指纹 `topic|content` **相同**就算重复 ⇒
     * 旧实现(`existsFp -> SKIP`)会把第二天起的每一条静默丢弃(不落库、不通知)。
     * 期望:跨窗(>> 5s)的同文不同 id 必须各自落库,两条都保留。
     */
    @Test
    fun identicalContentDaysApartIsNotDropped() {
        runBlocking {
            val t0 = 1_700_000_000_000L
            val oneDayMs = 24L * 60 * 60 * 1000
            repo.injectIncomingForTest("notice/quark", "签到", "✅ 签到成功！  ", id = "101", timestampMs = t0)
            repo.injectIncomingForTest("notice/quark", "签到", "✅ 签到成功！  ", id = "102", timestampMs = t0 + oneDayMs)
            assertEquals("跨天同文不同 id 不是同一条,两条都要落库", 2, repo.messages.value.size)
        }
    }

    /** **[回归守卫]** 最小窗内(Δt=1s)同文不同 id 仍必须判重 —— 加窗不等于取消判重。 */
    @Test
    fun identicalContentWithinWindowIsStillSkipped() {
        runBlocking {
            val t0 = 1_700_000_000_000L
            repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = t0)
            repo.injectIncomingForTest("notice", "标题", "正文", id = "2", timestampMs = t0 + 1_000)
            assertEquals("同一时间窗内同 topic|content 的不同 id 仍判为重复", 1, repo.messages.value.size)
        }
    }

    /** **[回归守卫 + 决策点 D1 的固化]** 同服务端 id 且同指纹 ⇒ id 权威优先,判为同一条。 */
    @Test
    fun sameServerIdSameContentFollowsIdAuthority() {
        runBlocking {
            val t0 = 1_700_000_000_000L
            val oneHourMs = 60L * 60 * 1000
            // 注意:这**不是**把漏洞固化成期望,而是 D1 已裁定的**有意取舍** ——
            // 服务端 id 相同**且**指纹相同即同一条(即便正文逐字节相同、时间戳相差 1h);
            // 与 Web `server/web/src/lib/dedupe.js` 的 id 权威口径**不同**(Web 在两侧都是十进制 id 时
            // 同 id 即同条、不看内容);时间窗只作用于「id 不同」的场景。故这里不受 5s 窗影响,期望仍是 1 行。
            repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = t0)
            repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = t0 + oneHourMs)
            assertEquals("同 id 同指纹按 D1 判为同一条(id 权威优先,不看时间窗)", 1, repo.messages.value.size)
        }
    }

    /**
     * **[真 RED / F1 回归守卫]** 本机 `sendReplyTo` 入库的本地行主键是 `local-<now>`、时间戳用设备墙钟;
     * 服务端 `/messages` 或实时回环给的是**数字服务端 id + 另一侧时间戳** ⇒ `sameIdRow` 对自发消息恒 false,
     * 只剩 5s 时间窗兜底。时钟偏差/离线补发/QoS1 晚到回环让 |Δt| > 5s 时,该条会被当新消息:
     * 补洞路径入库成 `isOutgoing=false` 的重复行(界面显示成「收到」的重复),后台还会 +未读并发通知事件。
     * 期望:`existingIsOutgoing` 短路认领 ⇒ 仍只 1 行(修前为 2,本分支引入的净回归)。
     */
    @Test
    fun selfSentEchoFarApartIsNotDuplicated() {
        runBlocking {
            // 本地自发行入库(id=local-<now>、isOutgoing=true、时间戳=设备墙钟)。
            repo.sendReplyTo("notice", "hi")
            val local = repo.messages.value.single()
            assertTrue("本地自发行应已入库且标记 isOutgoing", local.isOutgoing)
            // 显式时间戳:Δt 远大于 ECHO_WINDOW_MS(60s)> 5s 窗 ⇒ 确保不走 isEcho,只考验 existingIsOutgoing 短路。
            val oneHourMs = 60L * 60 * 1000
            repo.injectIncomingForTest("notice", "T", "hi", id = "srv-9", timestampMs = local.timestamp + oneHourMs)
            assertEquals("自发消息的同指纹回环/补洞不得重复入库", 1, repo.messages.value.size)
        }
    }

    @Test
    fun idCollisionWithDifferentContentKeepsBothUnderDerivedKey() {
        runBlocking {
            repo.injectIncomingForTest("notice", "A", "第一条", id = "7")
            // 服务端 id 空间回退时撞号, 但内容不同 -> 必须两条都保留(旧实现会静默丢弃)
            repo.injectIncomingForTest("notice", "B", "第二条", id = "7")
            assertEquals("id 撞号但内容不同 -> 两条都要保留", 2, repo.messages.value.size)
            assertTrue("原 id 行应保留", repo.messages.value.any { it.id == "7" })
            assertTrue("新消息应用派生主键入库", repo.messages.value.any { it.id.startsWith("7#") })
        }
    }

    @Test
    fun backgroundIncomingEmitsNewMessageEvent() {
        runBlocking {
            repo.setForeground(false)
            val got = mutableListOf<String>()
            val job = launch(Dispatchers.Unconfined) { repo.newMessages.collect { got += it.content } }
            yield()
            repo.injectIncomingForTest("notice", "T", "B", id = "1")
            yield()
            assertEquals(listOf("B"), got)
            job.cancel()
            Unit
        }
    }

    /**
     * 等行级未读 Flow 收敛到 [expected](D7①:徽标是 Room Flow,写库后不同步可见)。
     * 依赖树没有 kotlinx-coroutines-test ⇒ 用 Robolectric idle looper + 有界轮询驱动,不引新依赖。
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
}
