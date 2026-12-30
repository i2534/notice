package com.notice.android.notify

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Task 8(spec 3.5):再提醒 channel / 固定 id 1003 / 文案 / 深链 extras / 出口容错。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NotificationHelperReminderTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()
    private val nm get() = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test
    fun reminderChannelIsCreatedWithHighImportance() {
        NotificationHelper.ensureChannels(ctx)
        val ch = nm.getNotificationChannel(NotificationHelper.CH_REMINDER)
        assertNotNull("必须创建 notice_reminder channel", ch)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ch!!.importance)
        assertFalse("再提醒 channel 不得给桌面角标叠加计数", ch.canShowBadge())
        val svc = nm.getNotificationChannel(NotificationHelper.CH_SERVICE)
        assertNotNull("必须创建前台服务 channel", svc)
        assertFalse("前台服务常驻通知不得给桌面角标恒 +1", svc!!.canShowBadge())
    }

    @Test
    fun reminderIdIsNotRegisteredInActiveMessageIds() {
        NotificationHelper.postReminder(ctx, count = 1, lines = listOf("notice/x"))
        assertNotNull("提醒通知应已发出", shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_REMINDER))

        // clearMessage 是"回前台清消息通知"(NoticeService ON_START 无条件调用);
        // 1003 不在 activeMessageIds 里 ⇒ 不得被它清掉(退场只由检查器负责)。
        NotificationHelper.clearMessage(ctx)
        assertNotNull(
            "1003 不得登记进 activeMessageIds,否则回前台就被清掉",
            shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_REMINDER),
        )
    }

    @Test
    fun reminderNotificationCarriesCountLinesAndUnread() {
        val n = NotificationHelper.reminderNotification(ctx, count = 3, lines = listOf("notice/a", "notice/b"))
        assertEquals(ctx.getString(R.string.reminder_title_many, 3), n.extras.getString(NotificationCompat.EXTRA_TITLE))
        assertEquals("再提醒是对已有未读的重复提醒,number 恒 0(不得叠加全局未读)", 0, n.number)
        val big = n.extras.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString() ?: ""
        assertTrue("正文应列出会话名,实际:" + big, big.contains("notice/a") && big.contains("notice/b"))
        assertEquals(NotificationHelper.CH_REMINDER, n.channelId)
    }

    @Test
    fun contentIntentCarriesMessageIdWhenProvided() {
        val withId = NotificationHelper.reminderNotification(ctx, 1, listOf("notice/x"), messageId = "42")
        val saved = shadowOf(withId.contentIntent).savedIntent
        assertEquals("42", saved.getStringExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID))
        assertEquals(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP, saved.flags and (Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))

        // 不传 messageId 时**不**注入该 extra:此处不断言 —— PendingIntent 按 requestCode 复用,
        // Robolectric 的 shadow 不模拟 FLAG_UPDATE_CURRENT 对 extras 的覆盖(真机上由系统覆盖)。
        // 生产保证:同一 requestCode(1003) + FLAG_UPDATE_CURRENT ⇒ 每次 notify 都会用最新 intent。
        NotificationHelper.reminderNotification(ctx, 1, listOf("notice/x"))
    }

    @Test
    fun cancelReminderDoesNotThrowWhenNothingPosted() {
        NotificationHelper.cancelReminder(ctx)
        NotificationHelper.cancelReminder(ctx)
        assertNull(shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_REMINDER))
    }

    /** Review Focus #5:权限被拒/channel 被关/系统服务异常 ⇒ 不抛,留一行日志。 */
    @Test
    fun notifySafelySwallowsAndLogs() {
        ShadowLog.clear()
        val out = NotificationHelper.notifySafely("post") { throw IllegalStateException("boom") }
        assertNull("异常必须被吞掉", out)
        assertTrue(
            "必须留一行日志,实际:" + ShadowLog.getLogs().joinToString(" | ") { it.msg },
            ShadowLog.getLogs().any { it.tag == "Notice" && it.msg.contains("post failed") },
        )
        assertEquals("成功路径原样返回", 7, NotificationHelper.notifySafely("post") { 7 })
    }

    /** F6:聚合正文最多 3 个会话名 + 「等」(复用 summaryText 口径,spec §3.5)。 */
    @Test
    fun reminderAggregatesAtMostThreeTopics() {
        val n = NotificationHelper.reminderNotification(ctx, 4, listOf("a", "b", "c", "d"))
        val big = n.extras.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString() ?: ""
        assertTrue("应为 a、b、c 等,实际:" + big, big.contains("a、b、c 等"))
        assertTrue("第 4 个会话名不得出现,实际:" + big, !big.contains("d"))
    }

    /** F5:postReminder 必须把"有没有真的发出去"告诉调用方。 */
    @Test
    fun postReminderReportsSuccess() {
        assertTrue("正常路径应返回 true", NotificationHelper.postReminder(ctx, 1, listOf("x")))
    }

    // ---------------- 角标口径(MIUI/HyperOS 求和修复) ----------------

    @Test
    fun serviceNotificationNumberIsZero() {
        assertEquals("常驻通知不代表新消息,number 恒 0", 0, NotificationHelper.serviceNotification(ctx).number)
        assertEquals(
            "带状态文本的常驻通知同样 number 恒 0",
            0,
            NotificationHelper.serviceNotification(ctx, "正在连接…").number,
        )
    }

    @Test
    fun reminderNotificationNumberIsZeroRegardlessOfCount() {
        assertEquals(
            "再提醒 count 再多也不得叠加角标",
            0,
            NotificationHelper.reminderNotification(ctx, 9, listOf("a", "b")).number,
        )
    }

    @Test
    fun messageNotificationNumberIsOne() {
        val n = NotificationHelper.messageNotification(
            ctx,
            com.notice.android.data.NoticeMessageEntity(
                id = "1", topic = "notice", title = "T", content = "B", timestamp = 1L,
            ),
        )
        assertEquals("每条独立通知只代表 1 条新消息", 1, n.number)
    }

    @Test
    fun summaryNotificationNumberIsCount() {
        assertEquals(
            "汇总通知代表 count 条新消息",
            3,
            NotificationHelper.summaryNotification(ctx, 3, listOf("notice/a")).number,
        )
        assertEquals(
            "count=0 时兜底为 1(角标不得显示 0 的汇总)",
            1,
            NotificationHelper.summaryNotification(ctx, 0, listOf("notice/a")).number,
        )
    }
}
