package com.notice.android.service

import android.app.Application
import android.os.SystemClock
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.FreezeStats
import com.notice.android.data.HistoryMessage
import com.notice.android.data.HistoryPage
import com.notice.android.data.MessageDao
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfig
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.data.SuspendKind
import com.notice.android.ffi.ConnectionState
import com.notice.android.ffi.NoticeClientInterface
import com.notice.android.util.NoticeLog
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * Task 6 -- 挂起恢复的两分量调度([suspendWatchdog])、单飞、D2 限流与统计打点。
 *
 * 口径(plan Task 6 全文 + spec 5.1/8 D1/D2/D4):
 * - **A 分量**:判定命中即立即 recover(不等兜底周期);**B 分量**:距上次补洞**尝试** >= 5min 也触发;
 * - **D2 全局限流**:整次 recover(补洞 + 重连一起)同一分钟最多一次,命中即 [RECOVER] throttled=true 后
 *   **什么都不做**(注意:reconnect 的抑制是另一回事,只看 state()/probeAlive());
 * - 先读旧 lastSeenAtMs(判定用)再写新值(写早了会把证据覆盖掉);
 * - 进程内记忆(lastSeenElapsed/lastSeenUptime)由 watchdog 持有、不落盘。
 *
 * 依赖真实 [NoticeRepository] + 注入的 fake 客户端/取页器/统计/时钟:
 * historyFetcher 计数即「force 补洞次数」,CountingClient.forceReconnectCalls 即「重连次数」,
 * RecordingFreezeStats 记录统计写入与调用顺序。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuspendWatchdogDispatchTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private lateinit var client: CountingClient
    private lateinit var repo: NoticeRepository
    private val fetcher = GatedHistoryFetcher()
    private val stats = RecordingFreezeStats()
    private lateinit var repoScope: CoroutineScope

    /**
     * 可注入时钟:墙钟(跨重启判定 / 限流窗口 / 统计写入都用它)。
     * 起点取真实当前时间 —— repo.historySync 的 7 天边界用的是它自己的 System.currentTimeMillis(),
     * 造出来的历史消息必须落在该边界内,否则会被判「超出补洞价值」而整页 break。
     */
    private var nowMs: Long = System.currentTimeMillis()
    private val clock: () -> Long = { nowMs }

    @Before
    fun setUp() {
        // 让 elapsedRealtime/uptimeMillis 足够大,能表达「>= 阈值」的进程内 gap。
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        SuspendWatchdogMemory.reset()

        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
        client = CountingClient()
        fetcher.reset()
        stats.reset()

        // historySync(force) 读 private cfg;httpUrl 非法会直接 return 0(不触达取页器)。
        NoticeConfigStore(ctx, FakeConfigCipher()).save(
            NoticeConfig(
                brokerUrl = "tcp://127.0.0.1:9091",
                httpUrl = "http://127.0.0.1:9099",
                token = "t",
                subscribeTopic = "notice/#",
            )
        )

        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = dao,
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = client,
            publisher = { _, _ -> },
            validator = { true },
            historyFetcher = fetcher::fetch,
            stats = stats,
        )

        NoticeLog.resetForTest()
        NoticeLog.init(ctx, debug = true)
        NoticeLog.clear()
    }

    @After
    fun tearDown() {
        // 先取消注入 scope(停止 unread 的 Eagerly 收集),再关库,避免 db.close() 死锁 flake。
        repoScope.cancel()
        db.close()
        SuspendWatchdogMemory.reset()
    }

    // ---------------- A 分量:命中即立即 force 补洞 ----------------

    @Test
    fun aComponentHitTriggersOneForcedBackfillImmediately() {
        // 先做一次**常规**补洞,把 repo 的 60s 节流时间戳刷新(force=true 必须仍能补上)。
        fetcher.handler = { page(msg("1", "notice", "A", nowMs - 1_000)) }
        runBlocking { repo.historySync(force = false) }
        assertEquals("常规补洞先跑一次", 1, fetcher.count)

        seedSuspendWindow()
        fetcher.handler = { page(msg("2", "notice", "B", nowMs - 500)) }
        val result = runBlocking { suspendWatchdog(repo, stats, clock) }

        assertTrue("A 命中必须触发", result.triggered)
        assertEquals("force=true 必须绕过常规 60s 节流", 2, fetcher.count)
        assertEquals(1, result.inserted)
        assertEquals(SuspendKind.FREEZE_HINT, result.kind)
        assertTrue(logLines().any { it.contains("[SUSPEND]") && it.contains("kind=FREEZE_HINT") })
        assertTrue("恢复也要有 [RESUME] 打点", logLines().any { it.contains("[RESUME]") })
        assertTrue(logLines().any { it.contains("[RECOVER]") && it.contains("force=true") && it.contains("inserted=1") })
    }

    // ---------------- 同一挂起窗口内 4 入口并发:恰好一行 [RECOVER] ----------------

    @Test
    fun fourConcurrentEntriesProduceExactlyOneRecover() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fetcher.onEnter = {
            entered.countDown()
            gate.await(5, TimeUnit.SECONDS)
        }
        fetcher.handler = { HistoryPage(emptyList(), null) }

        seedSuspendWindow()

        // 闸门时钟:保证 4 个入口都**真的进到** suspendWatchdog(而不只是线程已启动)后再一起放行,
        // 否则「其余 3 个已取到入场快照」会依赖调度,可能偶发假绿/假红。
        val arrived = CountDownLatch(4)
        val release = CountDownLatch(1)
        val barrierClock: () -> Long = {
            arrived.countDown()
            release.await(5, TimeUnit.SECONDS)
            nowMs
        }

        val threads = (0 until 4).map { i ->
            Thread({ runBlocking { suspendWatchdog(repo, stats, barrierClock) } }, "watchdog-entry-" + i)
        }
        threads.forEach { it.start() }

        assertTrue("4 个入口都应在 clock 屏障处就位", arrived.await(5, TimeUnit.SECONDS))
        release.countDown()
        assertTrue("第一个入口应已进入取页并持有 watchdog 锁", entered.await(5, TimeUnit.SECONDS))
        // 让其余 3 个入口完成入场快照、在单飞锁上排队;第一个仍被 gate 钉在临界区内。
        Thread.sleep(300)
        gate.countDown()
        threads.forEach { it.join(10_000) }

        val lines = logLines()
        val actions = lines.count { it.contains("[RECOVER]") && it.contains("force=") }
        val throttled = lines.count { it.contains("[RECOVER]") && it.contains("throttled=true") }
        assertEquals("同一挂起窗口内只允许一次动作 [RECOVER]", 1, actions)
        assertEquals("其余入口留下限流证据", 3, throttled)
        assertEquals("补洞只跑一次", 1, fetcher.count)
        assertEquals("forceReconnect 不得重复", 1, client.forceReconnectCalls)
        assertEquals("24h 挂起计数只记一次", 1, stats.suspendCount)
    }

    // ---------------- B 分量兜底 ----------------

    @Test
    fun fallbackDoesNotTriggerWithinFiveMinutesWhenJudgementMisses() {
        fetcher.handler = { HistoryPage(emptyList(), null) }
        // 第一次:无判定(进程内记忆为空、store 无记录),只建兜底基座,不动作。
        val first = runBlocking { suspendWatchdog(repo, stats, clock) }
        assertFalse(first.triggered)
        assertEquals("首 tick 不该动作", 0, fetcher.count)

        // 1 分钟后再来:判定仍未命中、距上次尝试 < 5min,兜底**不**触发。
        nowMs += 60_000L
        SuspendWatchdogMemory.lastSeenElapsedMs = SystemClock.elapsedRealtime()
        SuspendWatchdogMemory.lastSeenUptimeMs = SystemClock.uptimeMillis()
        val second = runBlocking { suspendWatchdog(repo, stats, clock) }
        assertFalse(second.triggered)
        assertEquals("距上次尝试 < 5min 不得触发兜底", 0, fetcher.count)
    }

    @Test
    fun fallbackTriggersAfterFiveMinutesEvenWhenJudgementMisses() {
        fetcher.handler = { HistoryPage(emptyList(), null) }
        runBlocking { suspendWatchdog(repo, stats, clock) }   // 建基座

        nowMs += BACKFILL_FALLBACK_MS
        SuspendWatchdogMemory.lastSeenElapsedMs = SystemClock.elapsedRealtime()
        SuspendWatchdogMemory.lastSeenUptimeMs = SystemClock.uptimeMillis()
        val result = runBlocking { suspendWatchdog(repo, stats, clock) }

        assertTrue("B 兜底必须保证最坏 5 分钟补一次", result.triggered)
        assertEquals(1, fetcher.count)
        assertEquals("无挂起时 kind=NONE", SuspendKind.NONE, result.kind)
    }

    // ---------------- D2 限流:整次 recover 同一分钟一次 ----------------

    @Test
    fun throttledRecoverDoesNothingAndLogsThrottled() {
        fetcher.handler = { HistoryPage(emptyList(), null) }
        seedSuspendWindow()
        val first = runBlocking { suspendWatchdog(repo, stats, clock) }
        assertTrue(first.triggered)
        assertEquals(1, fetcher.count)
        assertEquals(1, client.forceReconnectCalls)

        // 30 秒后又是一个「判定命中」的挂起窗口,整次 recover 被限流:不补洞也不重连。
        nowMs += 30_000L
        seedSuspendWindow()
        val second = runBlocking { suspendWatchdog(repo, stats, clock) }

        assertFalse(second.triggered)
        assertEquals("限流时不得补洞", 1, fetcher.count)
        assertEquals("限流时不得重连", 1, client.forceReconnectCalls)
        assertTrue(
            "[RECOVER] throttled=true 必须有",
            logLines().any { it.contains("[RECOVER]") && it.contains("throttled=true") },
        )
    }

    // ---------------- 跨进程/重启分支 ----------------

    @Test
    fun crossRestartFiresOnFortyMinuteGapAndNotOnOneMinuteGap() {
        fetcher.handler = { HistoryPage(emptyList(), null) }

        // 进程刚起(内存态为空)+ 持久化 lastSeenAt 在 40 分钟前,A 命中。
        SuspendWatchdogMemory.reset()
        stats.lastSeenAtMs = nowMs - 40 * 60_000L
        val hit = runBlocking { suspendWatchdog(repo, stats, clock) }
        assertTrue(hit.triggered)
        assertEquals(1, fetcher.count)

        // 再次模拟进程重建 + 1 分钟前的 lastSeenAt,不触发(也不该由 B 兜底补上)。
        SuspendWatchdogMemory.reset()
        stats.lastSeenAtMs = nowMs - 60_000L
        val miss = runBlocking { suspendWatchdog(repo, stats, clock) }
        assertFalse(miss.triggered)
        assertEquals("1 分钟前不得触发", 1, fetcher.count)
    }

    // ---------------- 先读旧 lastSeen 再写新值 ----------------

    @Test
    fun oldLastSeenIsReadBeforeNewValueIsWritten() {
        fetcher.handler = { HistoryPage(emptyList(), null) }
        stats.lastSeenAtMs = nowMs - 40 * 60_000L
        runBlocking { suspendWatchdog(repo, stats, clock) }

        val events = stats.events
        val readAt = events.indexOf("readLastSeenAtMs")
        val writeAt = events.indexOf("writeLastSeenAtMs")
        assertTrue("必须先读旧值(判定证据)", readAt >= 0)
        assertTrue("必须写新值", writeAt >= 0)
        assertTrue("写不得早于读", readAt < writeAt)
    }

    // ---------------- #9a:inserted 计入统计 ----------------

    @Test
    fun insertedCountIsRecordedIntoFreezeStats() {
        fetcher.handler = {
            page(
                msg("11", "notice", "a", nowMs - 1_000),
                msg("12", "notice", "b", nowMs - 2_000),
            )
        }
        seedSuspendWindow()
        val result = runBlocking { suspendWatchdog(repo, stats, clock) }

        assertEquals(2, result.inserted)
        assertEquals("#9a:recover 带出的 inserted 必须进 noteBackfillInserted", 2, stats.lastInsertedCount)
        assertTrue(stats.events.contains("noteBackfillInserted"))
        assertEquals("恢复时刻也要记", nowMs, stats.lastResumeAtMs)
    }

    // ---------------- 仓库层:条件性自愈连接 ----------------

    @Test
    fun connectedAndAliveStillBackfillsWithoutReconnect() = runBlocking {
        client.stateValue = ConnectionState.CONNECTED
        client.alive = true
        fetcher.handler = { page(msg("21", "notice", "c", nowMs - 1_000)) }

        val (inserted, reconnected) = repo.recoverAfterSuspend(allowReconnect = true)

        assertEquals("仍要补洞", 1, inserted)
        assertEquals("补洞确实发生", 1, fetcher.count)
        assertFalse("CONNECTED + 探活通过则不拆建", reconnected)
        assertEquals(0, client.forceReconnectCalls)
    }

    @Test
    fun disconnectedOrDeadTriggersConditionalReconnect() = runBlocking {
        client.stateValue = ConnectionState.DISCONNECTED
        client.alive = false
        fetcher.handler = { HistoryPage(emptyList(), null) }

        val (_, reconnected) = repo.recoverAfterSuspend(allowReconnect = true)

        assertTrue(reconnected)
        assertEquals(1, client.forceReconnectCalls)
    }

    @Test
    fun backfillOnlyRecoveryDoesNotTouchTheConnection() = runBlocking {
        client.stateValue = ConnectionState.DISCONNECTED
        client.alive = false
        fetcher.handler = { HistoryPage(emptyList(), null) }

        val (_, reconnected) = repo.recoverAfterSuspend(allowReconnect = false)

        assertFalse("force=false = 只补洞(冷启动入口)", reconnected)
        assertEquals(0, client.forceReconnectCalls)
        assertEquals("补洞仍然发生", 1, fetcher.count)
    }

    // ---------------- kind=NONE 不得每 tick 打 ----------------

    @Test
    fun kindNoneIsLoggedAtMostOncePerHourNotEveryTick() {
        fetcher.handler = { HistoryPage(emptyList(), null) }
        repeat(5) {
            nowMs += 10_000L
            SuspendWatchdogMemory.lastSeenElapsedMs = SystemClock.elapsedRealtime()
            SuspendWatchdogMemory.lastSeenUptimeMs = SystemClock.uptimeMillis()
            runBlocking { suspendWatchdog(repo, stats, clock) }
        }
        val none = logLines().count { it.contains("[SUSPEND]") && it.contains("kind=NONE") }
        assertEquals("kind=NONE 只允许整点后首次/状态变化各一行", 1, none)
    }

    // ---------------- helpers ----------------

    private fun logLines(): List<String> =
        NoticeLog.readAll().lines().filter { it.isNotBlank() }

    /** 造一个「进程内判定必然命中」的挂起窗口。 */
    private fun seedSuspendWindow() {
        SuspendWatchdogMemory.lastSeenElapsedMs = SystemClock.elapsedRealtime() - SUSPEND_THRESHOLD_MS - 1
        SuspendWatchdogMemory.lastSeenUptimeMs = SystemClock.uptimeMillis() - SUSPEND_THRESHOLD_MS - 1
    }

    private fun msg(id: String, topic: String, content: String, ts: Long) =
        HistoryMessage(id = id, topic = topic, title = "T", content = content, timestampMs = ts)

    private fun page(vararg messages: HistoryMessage, next: String? = null) =
        HistoryPage(messages = messages.toList(), nextId = next)

    /** 计数 fake:state()/probeAlive() 可控,forceReconnect 计数;其余委托 NoopKernelClient(不触达 native)。 */
    private class CountingClient(
        private val delegate: NoticeClientInterface = NoopKernelClient(),
    ) : NoticeClientInterface by delegate {
        var stateValue: ConnectionState = ConnectionState.DISCONNECTED
        var alive: Boolean = true

        @Volatile
        var forceReconnectCalls: Int = 0

        override fun state(): ConnectionState = stateValue
        override suspend fun probeAlive(): Boolean = alive
        override suspend fun forceReconnect() {
            forceReconnectCalls += 1
        }
    }

    /** 带闸门的取页 fake:计数 + 可在取页时阻塞(把第一个入口钉在临界区内,强制并发交叉)。 */
    private class GatedHistoryFetcher {
        private val lock = Any()
        private var calls = 0

        var handler: (String?) -> HistoryPage? = { null }
        var onEnter: (() -> Unit)? = null

        val count: Int get() = synchronized(lock) { calls }

        fun reset() {
            synchronized(lock) { calls = 0 }
            handler = { null }
            onEnter = null
        }

        fun fetch(baseUrl: String, token: String, cursor: String?): HistoryPage? {
            synchronized(lock) { calls += 1 }
            onEnter?.invoke()
            return handler(cursor)
        }
    }

    /** 记录统计写入(含调用顺序)的 fake FreezeStats;不落盘,测试之间互不影响。 */
    private class RecordingFreezeStats : FreezeStats {
        private val lock = Any()
        private val _events = mutableListOf<String>()

        @Volatile var lastSeenAtMs: Long = 0L
        @Volatile var suspendCount: Int = 0
        @Volatile var lastGapMs: Long = 0L
        @Volatile var lastResumeAtMs: Long = 0L
        @Volatile var lastInsertedCount: Int = 0

        var watermark: String? = null
        var cursor: String? = null
        var pages: Int = 0

        val events: List<String> get() = synchronized(lock) { _events.toList() }

        fun reset() {
            synchronized(lock) { _events.clear() }
            lastSeenAtMs = 0L
            suspendCount = 0
            lastGapMs = 0L
            lastResumeAtMs = 0L
            lastInsertedCount = 0
            watermark = null
            cursor = null
            pages = 0
        }

        override fun readLastSeenAtMs(): Long {
            synchronized(lock) { _events += "readLastSeenAtMs" }
            return lastSeenAtMs
        }

        override fun writeLastSeenAtMs(nowMs: Long) {
            synchronized(lock) { _events += "writeLastSeenAtMs" }
            lastSeenAtMs = nowMs
        }

        override fun markSuspend(gapMs: Long, kind: SuspendKind, nowMs: Long) {
            synchronized(lock) { _events += "markSuspend" }
            suspendCount += 1
            lastGapMs = gapMs
        }

        override fun noteResume(nowMs: Long) {
            synchronized(lock) { _events += "noteResume" }
            lastResumeAtMs = nowMs
        }

        override fun noteBackfillInserted(n: Int, nowMs: Long) {
            synchronized(lock) { _events += "noteBackfillInserted" }
            lastInsertedCount = n
        }

        override fun suspendCountIn24h(nowMs: Long): Int = suspendCount
        override fun lastGapMs(): Long = lastGapMs
        override fun lastResumeAtMs(): Long = lastResumeAtMs
        override fun lastInsertedCount(): Int = lastInsertedCount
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
