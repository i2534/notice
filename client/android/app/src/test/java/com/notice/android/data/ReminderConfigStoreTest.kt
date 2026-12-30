package com.notice.android.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.notice.android.service.reminder.ReminderConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Task 6(spec 3.6):提醒参数默认值、持久化往返、损坏值回落、0/-1 编码语义。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderConfigStoreTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()
    private val store get() = ReminderConfigStore(ctx)

    @Test
    fun defaultsMatchSpec() {
        val d = ReminderConfig.defaults()
        assertTrue("默认开", d.enabled)
        assertEquals(Priority.IMPORTANT, d.priorityThreshold)
        assertEquals(15 * 60_000L, d.firstDelayMs)
        assertEquals(30 * 60_000L, d.repeatIntervalMs)
        assertEquals(3, d.maxReminders)
        assertEquals("免打扰默认关(-1)", -1, d.quietStartMin)
        assertEquals(-1, d.quietEndMin)
        assertEquals("全新安装读出来必须等于默认", d, store.load())
    }

    @Test
    fun saveThenLoadRoundTrips() {
        val c = ReminderConfig(
            enabled = false,
            priorityThreshold = Priority.URGENT,
            firstDelayMs = 5 * 60_000L,
            repeatIntervalMs = 120 * 60_000L,
            maxReminders = 0,
            quietStartMin = 22 * 60,
            quietEndMin = 8 * 60,
        )
        store.save(c)
        assertEquals(c, store.load())
    }

    @Test
    fun corruptedValuesFallBackToDefaults() {
        // AOSP SharedPreferences 的 getXxx 遇类型不符会抛 ClassCastException(不是返回默认值)⇒ 必须被吞掉并回落。
        ctx.getSharedPreferences("notice_reminder_cfg", 0).edit()
            .putString("enabled", "yes")
            .putInt("first_delay_ms", 1)
            .putString("max_reminders", "lots")
            .putString("threshold", "bogus")
            .apply()
        assertEquals("类型不符/取值非法一律回落默认", ReminderConfig.defaults(), store.load())
    }

    @Test
    fun unlimitedIsZeroAndQuietOffIsMinusOne() {
        store.save(ReminderConfig.defaults().copy(maxReminders = 0))
        assertEquals("0 必须原样存回(表示不限,不是 0 次)", 0, store.load().maxReminders)
        store.save(ReminderConfig.defaults().copy(quietStartMin = -1, quietEndMin = -1))
        assertEquals("免打扰关 = -1", -1, store.load().quietStartMin)
        assertEquals(-1, store.load().quietEndMin)
    }
}
