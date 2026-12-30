package com.notice.android.service.reminder

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.data.NoticeRepository
import com.notice.android.data.ReminderConfigStore
import android.os.Looper
import com.notice.android.service.KeepAliveScheduler
import kotlinx.coroutines.CoroutineScope
import org.robolectric.Shadows.shadowOf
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

/** Task 9(spec 3.4/3.5):检查器 —— 单飞 / 限流 / 聚合 / 退场 / 排期接缝 / 打点。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderCheckerTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private lateinit var cfgStore: ReminderConfigStore
    private val min = 60_000L
    private var now = 1_800_000_000_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val posted = mutableListOf<Triple<Int, List<String>, Int>>()
    private var cancelled = false
    private var scheduled: Long? = null
    private val logs = mutableListOf<String>()
    private var checker: ReminderChecker? = null
    private var reenterOnPost = false
    private var postSucceeds = true

    private val notifier = object : ReminderNotifier {
        override fun post(count: Int, lines: List<String>, unread: Int, messageId: String?): Boolean {
            posted += Triple(count, lines, unread)
            if (reenterOnPost) {
                reenterOnPost = false
                runBlocking { checker!!.checkNow() }
            }
            return postSucceeds
        }

        override fun cancel() { cancelled = true }
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java).allowMainThreadQueries().build()
        repo = NoticeRepository(
            dao = db.dao(), cfg = NoticeConfigStore(ctx, FakeConfigCipher()), scope = scope, context = ctx,
            client = NoopKernelClient(), publisher = { _, _ -> }, validator = { true }, nowMs = { now },
        )
        cfgStore = ReminderConfigStore(ctx)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private fun newChecker(cfg: ReminderConfig = ReminderConfig.defaults()): ReminderChecker {
        cfgStore.save(cfg)
        return ReminderChecker(
            repo = repo, configStore = cfgStore, notifier = notifier,
            applySchedule = { scheduled = it }, nowMs = { now }, tzOffsetMin = { 0 }, log = { logs += it },
        ).also { checker = it }
    }

    private fun seed(
        id: String,
        ageMs: Long = 20 * min,
        priority: String? = "important",
        isRead: Boolean = false,
        remindCount: Int = 0,
        lastRemindAgoMs: Long = 0,
    ) = runBlocking {
        db.dao().upsert(
            NoticeMessageEntity(
                id = id, topic = "notice/x", title = "T", content = "c" + id, timestamp = now,
                isOutgoing = false, isRead = isRead, fingerprint = "notice/x|c" + id, priority = priority,
                firstUnreadAtMs = now - ageMs, remindCount = remindCount,
                lastRemindAtMs = if (lastRemindAgoMs > 0) now - lastRemindAgoMs else 0,
            ),
        )
    }

    private fun row(id: String) = runBlocking { db.dao().findById(id)!! }

    @Test
    fun postsOneAggregatedReminderForDueRowsOnly() {
        seed("a"); seed("b"); seed("c"); seed("future", ageMs = 5 * min)
        runBlocking { newChecker().checkNow() }
        assertEquals("三条到期 ⇒ 一条聚合通知", 1, posted.size)
        assertEquals(3, posted.single().first)
        assertEquals(listOf("notice/x"), posted.single().second)
        assertEquals("未到期行不得被计入/消耗", 0, row("future").remindCount)
    }

    @Test
    fun incrementsOnlyDueRowsAndStampsThem() {
        seed("a"); seed("future", ageMs = 5 * min)
        runBlocking { newChecker().checkNow() }
        assertEquals(1, row("a").remindCount)
        assertEquals(now, row("a").lastRemindAtMs)
        assertEquals(0, row("future").remindCount)
        assertEquals(0L, row("future").lastRemindAtMs)
    }

    @Test
    fun quietWindowPostsNothingAndConsumesNothing() {
        seed("a")
        runBlocking { newChecker(ReminderConfig.defaults().copy(quietStartMin = 7 * 60, quietEndMin = 9 * 60)).checkNow() } // now 的本地时刻 = 08:00(UTC+0)
        assertTrue("静音窗口内不得响", posted.isEmpty())
        assertEquals("命中免打扰**不消耗**次数", 0, row("a").remindCount)
        assertFalse("仍有未读重要行 ⇒ 不撤通知", cancelled)
    }

    @Test
    fun cancelsReminderWhenNoUnreadImportantRows() {
        seed("read", isRead = true)
        runBlocking { newChecker().checkNow() }
        assertTrue("没有未读重要行 ⇒ 撤 1003", cancelled)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun keepsReminderWhenRowsAreMaxedButUnread() {
        seed("maxed", remindCount = 3)
        runBlocking { newChecker().checkNow() }
        assertFalse("次数用尽但仍未读 ⇒ 1003 不得退场", cancelled)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun throttlesRapidChecks() {
        seed("a")
        val c = newChecker()
        runBlocking { c.checkNow() }
        runBlocking { c.checkNow() } // 同一 now 的第二次检查:必须被 60s 限流挡下
        assertEquals("限流内第二次不得再响", 1, posted.size)
        assertEquals(1, row("a").remindCount)
        assertTrue("必须打点 skip=throttled,实际:" + logs.joinToString("|"), logs.any { it.contains("skip=throttled") })
    }

    @Test
    fun reentrantCheckIsSingleFlight() {
        seed("a")
        reenterOnPost = true
        runBlocking { newChecker().checkNow() }
        assertEquals("post 内部重入 check 必须被单飞挡住", 1, posted.size)
        assertEquals("每行只能自增一次", 1, row("a").remindCount)
    }

    @Test
    fun schedulesNextAndLogsCounts() {
        seed("a")
        runBlocking { newChecker().checkNow() }
        assertEquals("有未读重要行 ⇒ 排下一次(30 分钟后)", now + 30 * min, scheduled)
        assertTrue("必须打点,实际:" + logs.joinToString("|"), logs.single().contains("due=1") && logs.single().contains("post=1"))

        // 全部读掉 ⇒ 下一次检查应取消 alarm(null)
        runBlocking { db.dao().markAllRead() }
        now += 10 * 60_000L
        runBlocking { newChecker().checkNow() }
        assertNull("没有待到期行 ⇒ 取消排期", scheduled)
        assertTrue(cancelled)
        assertTrue(logs.last().contains("skip="))
    }

    /** F3:开关关闭必须**持续**生效 —— 下一次 tick 不得把 alarm 重新排上(spec §3.4③)。 */
    @Test
    fun disabledStaysDisabledAcrossChecks() {
        seed("a")
        val c = newChecker(ReminderConfig.defaults().copy(enabled = false))
        scheduled = 111L   // 哨兵:若 runCheck 不看 enabled,会被覆写成真实时刻
        runBlocking { c.checkNow() }
        assertTrue(posted.isEmpty())
        assertNull("关闭时绝不能排 alarm", scheduled)
        assertTrue("关闭时应撤 1003", cancelled)

        now += 2 * 60_000L   // 越过 60s 限流,再跑一次:仍不得排
        scheduled = 111L
        runBlocking { c.checkNow() }
        assertTrue(posted.isEmpty())
        assertNull(scheduled)
    }

    /** F5:post 静默失败(返回 false)⇒ **不消耗**提醒次数。 */
    @Test
    fun failedPostDoesNotConsumeCount() {
        seed("a")
        postSucceeds = false
        runBlocking { newChecker().checkNow() }
        assertEquals("通知没发出去就不该 +1(否则次数被静默吃掉)", 0, row("a").remindCount)
        assertEquals(0L, row("a").lastRemindAtMs)
    }

    /** F2:tick 入口必须能**按需构造**检查器并真的跑到检查(后台冷启动恢复的唯一入口)。 */
    @Test
    fun handleKeepAliveDispatchesReminderCheckViaRuntimeProvider() {
        seed("a")
        val c = newChecker()
        ReminderRuntime.checker = null
        ReminderRuntime.provider = { c }
        ReminderRuntime.scope = scope
        try {
            KeepAliveScheduler.handleKeepAlive(ctx, repo, scope)
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && posted.isEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals("tick 入口必须能按需构造并跑到检查", 1, posted.size)
        } finally {
            ReminderRuntime.checker = null
            ReminderRuntime.provider = null
            ReminderRuntime.scope = null
        }
    }

    /**
     * F11(真机发现):alarm 到点的检查**不得**被 60s 限流吞掉。
     *
     * 现场:11:23:26 那次比到期早 5ms ⇒ due=0 并把 alarm 重排到 11:23:26.626;
     * 系统在 11:23:31 投递该 alarm,检查却因"60s 内已查过"被判 skip=throttled,
     * 而限流分支**不重排** ⇒ 到点提醒被吞,须等下一次 keepalive tick(≤5 分钟)才补响。
     */
    @Test
    fun alarmTriggeredCheckBypassesTheThrottle() {
        seed("a")
        val c = newChecker()
        runBlocking { c.checkNow() }
        assertEquals(1, posted.size)
        now += 1_000L           // 仍在 60s 限流窗口内
        seed("b")               // 新来一条已到期的重要行
        runBlocking { c.checkNow() }
        assertEquals("普通入口在限流窗口内不得再响", 1, posted.size)
        runBlocking { c.checkNow(force = true) }   // alarm 入口
        assertEquals("alarm 到点必须无视 60s 限流(spec §3.4④)", 2, posted.size)
    }
}
