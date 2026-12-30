package com.notice.android.service.reminder

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.data.ReminderConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

/** Task 10(spec §3.4):一次性 alarm 的排/撤 + 不变量①④,以及 receiver 不自我续排。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderSchedulerTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()
    private val am get() = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private fun alarms() = shadowOf(am).scheduledAlarms
    private val t1 = 1_800_000_000_000L

    @Before
    fun setUp() = ReminderScheduler.resetForTest()

    @After
    fun tearDown() {
        ReminderScheduler.resetForTest()
        ReminderRuntime.checker = null
        ReminderRuntime.scope = null
    }

    @Test
    fun schedulesOnceAtTheEarliestTime() {
        ReminderScheduler.ensureScheduled(ctx, t1)
        assertEquals(1, alarms().size)
        assertEquals(t1, alarms().single().triggerAtMs)
    }

    /** 不变量①:已排的触发时刻更早时不重排(否则每条新消息都把闹钟推后)。 */
    @Test
    fun doesNotPushBackAnEarlierPendingAlarm() {
        ReminderScheduler.ensureScheduled(ctx, t1)
        ReminderScheduler.ensureScheduled(ctx, t1 + 60_000L)
        assertEquals(1, alarms().size)
        assertEquals(t1, alarms().single().triggerAtMs)
    }

    @Test
    fun reschedulesWhenNewDueIsEarlier() {
        ReminderScheduler.ensureScheduled(ctx, t1 + 60_000L)
        ReminderScheduler.ensureScheduled(ctx, t1)
        assertEquals(t1, alarms().single().triggerAtMs)
    }

    @Test
    fun cancelRemovesPendingAlarm() {
        ReminderScheduler.ensureScheduled(ctx, t1)
        ReminderScheduler.cancel(ctx)
        assertTrue("撤排后不得留悬挂 alarm", alarms().isEmpty())
        // 撤排后仍可重新排(不变量⑤:进程重建/恢复路径要能重排)
        ReminderScheduler.ensureScheduled(ctx, t1)
        assertEquals(t1, alarms().single().triggerAtMs)
    }

    /** 不变量④:receiver 只跑一次检查,**不得**自己再排 alarm。 */
    @Test
    fun receiverRunsCheckAndDoesNotSelfReschedule() {
        val db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java).allowMainThreadQueries().build()
        val now = 1_800_000_000_000L
        val repo = NoticeRepository(
            dao = db.dao(), cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main), context = ctx,
            client = NoopKernelClient(), publisher = { _, _ -> }, validator = { true }, nowMs = { now },
        )
        val cfgStore = ReminderConfigStore(ctx).also { it.save(ReminderConfig.defaults()) }
        var posted = 0
        val checker = ReminderChecker(
            repo = repo, configStore = cfgStore,
            notifier = object : ReminderNotifier {
                override fun post(count: Int, lines: List<String>, unread: Int, messageId: String?): Boolean { posted++; return true }
                override fun cancel() = Unit
            },
            applySchedule = { }, // receiver 路径不碰 alarm;若它自我续排,下面 alarms() 会多出来
            nowMs = { now }, tzOffsetMin = { 0 }, log = { },
        )
        runBlocking {
            db.dao().upsert(
                com.notice.android.data.NoticeMessageEntity(
                    id = "a", topic = "notice/x", title = "T", content = "c", timestamp = now,
                    isOutgoing = false, isRead = false, fingerprint = "notice/x|c", priority = "important",
                    firstUnreadAtMs = now - 20 * 60_000L, remindCount = 0, lastRemindAtMs = 0,
                ),
            )
        }
        ReminderRuntime.checker = checker
        ReminderRuntime.scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        ReminderReceiver().onReceive(ctx, Intent(ReminderScheduler.ACTION_REMIND_CHECK))
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && posted == 0) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("alarm 到点应触发一次检查", 1, posted)
        assertTrue("receiver 不得自我续排(不变量④)", alarms().isEmpty())
        db.close()
    }

    /** F1 回归守卫:一次性 alarm 到点后必须能再排下一次(否则本进程内永远只剩 keepalive tick 兜)。 */
    @Test
    fun afterFiringItCanScheduleTheNextOne() {
        ReminderScheduler.ensureScheduled(ctx, t1)
        ReminderScheduler.onAlarmFired()   // receiver 到点后会调它
        ReminderScheduler.ensureScheduled(ctx, t1 + 60_000L)
        assertEquals("到点后下一次必须真的排上", t1 + 60_000L, alarms().single().triggerAtMs)
    }

    /**
     * F12(真机发现):到期行被**免打扰**跳过时 nextReminderAtMs 仍返回它的**过去**到期时刻,
     * 若原样排给 AlarmManager 就变成「排→立即响→再排」的 5 秒级唤醒循环(实测 11:28:43/48/49…)。
     */
    @Test
    fun pastDueTimeIsClampedToAtLeastOneMinuteAhead() {
        val past = System.currentTimeMillis() - 60_000L
        ReminderScheduler.ensureScheduled(ctx, past)
        val at = alarms().single().triggerAtMs
        val now = System.currentTimeMillis()
        assertTrue("过去时刻必须被钳到将来(否则唤醒循环),at-now=" + (at - now), at > now + 30_000L)
    }

    /** receiver 到点时确实调了 onAlarmFired(接线守卫)。 */
    @Test
    fun receiverNotifiesThatTheAlarmFired() {
        ReminderScheduler.ensureScheduled(ctx, t1)
        ReminderRuntime.checker = null
        ReminderRuntime.provider = null
        ReminderReceiver().onReceive(ctx, Intent(ReminderScheduler.ACTION_REMIND_CHECK))
        ReminderScheduler.ensureScheduled(ctx, t1 + 60_000L)
        assertEquals("即使检查器未就绪,到点事实也要复位内存态", t1 + 60_000L, alarms().single().triggerAtMs)
    }
}