package com.notice.android.service.reminder

import com.notice.android.data.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task 7(spec 3.3):判定纯函数 —— 不 import Android,纯 JVM 直测。 */
class ImportantReminderTest {

    private val now = 1_800_000_000_000L
    private val min = 60_000L
    private val tzPlus8 = 8 * 60

    private fun cfg() = ReminderConfig.defaults()

    private fun st(
        priority: Priority? = Priority.IMPORTANT,
        isRead: Boolean = false,
        isOutgoing: Boolean = false,
        ageMs: Long = 20 * min,
        remindCount: Int = 0,
        lastRemindAgoMs: Long = 0,
    ) = ReminderState(
        priority = priority, isRead = isRead, isOutgoing = isOutgoing,
        firstUnreadAtMs = now - ageMs,
        remindCount = remindCount,
        lastRemindAtMs = now - lastRemindAgoMs,
    )

    @Test fun disabledNeverReminds() {
        assertEquals(ReminderAction.NONE, shouldRemind(st(), now, cfg().copy(enabled = false), tzPlus8))
    }

    @Test fun belowThresholdOrNullPriorityNeverReminds() {
        assertEquals(ReminderAction.FIRST, shouldRemind(st(), now, cfg(), tzPlus8))
        assertEquals(ReminderAction.NONE, shouldRemind(st(priority = Priority.NORMAL), now, cfg(), tzPlus8))
        assertEquals(ReminderAction.NONE, shouldRemind(st(priority = null), now, cfg().copy(priorityThreshold = Priority.NORMAL), tzPlus8))
    }

    @Test fun readOrOutgoingNeverReminds() {
        assertEquals(ReminderAction.NONE, shouldRemind(st(isRead = true), now, cfg(), tzPlus8))
        assertEquals(ReminderAction.NONE, shouldRemind(st(isOutgoing = true), now, cfg(), tzPlus8))
    }

    @Test fun zeroStartNeverReminds() {
        assertEquals(ReminderAction.NONE, shouldRemind(st(ageMs = 0), now, cfg(), tzPlus8))
    }

    @Test fun clockSkewBackwardsIsTreatedAsNotYet() {
        val future = ReminderState(Priority.IMPORTANT, false, false, now + 10 * min, 0, 0)
        assertEquals(ReminderAction.NONE, shouldRemind(future, now, cfg(), tzPlus8))
    }

    @Test fun firstFiresExactlyAtDelayBoundary() {
        val s = { age: Long -> ReminderState(Priority.IMPORTANT, false, false, now - age, 0, 0) }
        assertEquals(ReminderAction.NONE, shouldRemind(s(15 * min - 1), now, cfg(), tzPlus8))
        assertEquals(ReminderAction.FIRST, shouldRemind(s(15 * min), now, cfg(), tzPlus8))
    }

    @Test fun repeatFiresAtIntervalBoundary() {
        val s = { ago: Long -> ReminderState(Priority.IMPORTANT, false, false, now - 60 * min, 1, now - ago) }
        assertEquals(ReminderAction.NONE, shouldRemind(s(30 * min - 1), now, cfg(), tzPlus8))
        assertEquals(ReminderAction.REPEAT, shouldRemind(s(30 * min), now, cfg(), tzPlus8))
    }

    @Test fun maxedOutNeverReminds() {
        assertEquals(ReminderAction.NONE, shouldRemind(st(remindCount = 3), now, cfg(), tzPlus8))
    }

    @Test fun maxRemindersOneAllowsSingleReminder() {
        val c = cfg().copy(maxReminders = 1)
        assertEquals(ReminderAction.FIRST, shouldRemind(st(remindCount = 0), now, c, tzPlus8))
        assertEquals(ReminderAction.NONE, shouldRemind(st(remindCount = 1, lastRemindAgoMs = 60 * min), now, c, tzPlus8))
    }

    @Test fun unlimitedNeverMaxesOut() {
        val c = cfg().copy(maxReminders = 0)
        assertEquals(ReminderAction.FIRST, shouldRemind(st(remindCount = 0), now, c, tzPlus8))
        assertEquals(ReminderAction.REPEAT, shouldRemind(st(remindCount = 5, lastRemindAgoMs = 60 * min), now, c, tzPlus8))
        assertEquals(ReminderAction.REPEAT, shouldRemind(st(remindCount = 50, lastRemindAgoMs = 60 * min), now, c, tzPlus8))
    }

    /** 22:00-08:00:本地时间 23:30 静音、07:59 静音、08:01 不静音。 */
    @Test fun quietWindowCrossingMidnight() {
        val c = cfg().copy(quietStartMin = 22 * 60, quietEndMin = 8 * 60)
        // 把 now 平移到"本地某时刻"的同一天内(不能落到 1970,否则会先撞上"时钟回拨"分支)
        fun at(localMinute: Int): Long {
            val nowLocalMin = ((now / min + tzPlus8) % 1440).toInt()
            return now + (localMinute - nowLocalMin) * min
        }
        assertTrue(isQuiet(at(23 * 60 + 30), c, tzPlus8))
        assertTrue(isQuiet(at(7 * 60 + 59), c, tzPlus8))
        assertFalse(isQuiet(at(8 * 60 + 1), c, tzPlus8))
        assertFalse(isQuiet(at(12 * 60), c, tzPlus8))

        // 判定用的状态必须相对于**被平移的瞬时**构造(否则未读起点在未来 ⇒ 先撞"时钟回拨"分支)
        fun stateAt(t: Long) = ReminderState(Priority.IMPORTANT, false, false, t - 20 * min, 0, 0)
        assertEquals("静音窗口内不得提醒", ReminderAction.NONE, shouldRemind(stateAt(at(23 * 60 + 30)), at(23 * 60 + 30), c, tzPlus8))
        assertEquals("出窗口即可提醒", ReminderAction.FIRST, shouldRemind(stateAt(at(12 * 60)), at(12 * 60), c, tzPlus8))
    }

    @Test fun quietStartEqualsEndMeansDisabled() {
        val c = cfg().copy(quietStartMin = 600, quietEndMin = 600)
        assertFalse(isQuiet(now, c, tzPlus8))
        assertEquals(ReminderAction.FIRST, shouldRemind(st(), now, c, tzPlus8))
    }

    @Test fun quietOffIsMinusOneNotZero() {
        assertFalse("quietStartMin = -1 ⇒ 未启用", isQuiet(now, cfg().copy(quietStartMin = -1, quietEndMin = -1), tzPlus8))
        assertFalse("只一端为 -1 也按未启用", isQuiet(now, cfg().copy(quietStartMin = -1, quietEndMin = 480), tzPlus8))
        // 0 是"00:00",不是"关闭":00:00-08:00 必须真的静音(取本地 00:30 的瞬时;负值取模也要正确)
        val at0030 = 30 * min - tzPlus8 * min
        assertTrue(isQuiet(at0030, cfg().copy(quietStartMin = 0, quietEndMin = 8 * 60), tzPlus8))
    }

    @Test fun quietDoesNotConsumeReminder() {
        val c = cfg().copy(quietStartMin = 22 * 60, quietEndMin = 8 * 60)
        val quietAt = (23 * 60 + 30) * min - tzPlus8 * min
        val s = ReminderState(Priority.IMPORTANT, false, false, quietAt - 20 * min, 0, 0)
        assertEquals("命中免打扰只返回 NONE(计数不写回由 T9 断言)", ReminderAction.NONE, shouldRemind(s, quietAt, c, tzPlus8))
    }
}
