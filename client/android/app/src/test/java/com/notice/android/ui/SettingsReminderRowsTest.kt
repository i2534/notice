package com.notice.android.ui

import android.app.Application
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.Priority
import com.notice.android.service.reminder.ReminderConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Task 12(spec §3.6):提醒分组的行模型、纯映射与分段分派。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsReminderRowsTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun reminderRowsReflectConfig() {
        val cfg = ReminderConfig.defaults().copy(
            enabled = false, priorityThreshold = Priority.URGENT, firstDelayMs = 30 * 60_000L,
            repeatIntervalMs = 60 * 60_000L, maxReminders = 0, quietStartMin = 22 * 60, quietEndMin = 8 * 60,
        )
        val rows = SettingsRows.reminderRows(cfg)
        assertEquals("1 行说明 + 6 个分段", 7, rows.size)
        val segments = rows.filterIsInstance<SettingsRow.Segment>()
        assertEquals(6, segments.size)
        assertEquals(listOf(1, 2, 2, 2, 3, 1), segments.map { it.selectedIndex })
        assertEquals(
            listOf(
                SegmentAction.REMINDER_ENABLED, SegmentAction.REMINDER_THRESHOLD, SegmentAction.REMINDER_FIRST_DELAY,
                SegmentAction.REMINDER_REPEAT, SegmentAction.REMINDER_MAX, SegmentAction.QUIET_HOURS,
            ),
            segments.map { it.action },
        )
        val info = rows.first()
        assertTrue(info is SettingsRow.Info)
        assertTrue("必须写明支持集合(K7)", (info as SettingsRow.Info).text.contains("normal"))
    }

    @Test
    fun reminderRowsShowUnlimitedAsOption() {
        val segments = SettingsRows.reminderRows(ReminderConfig.defaults()).filterIsInstance<SettingsRow.Segment>()
        val max = segments.first { it.action == SegmentAction.REMINDER_MAX }
        assertEquals(4, max.options.size)
        assertEquals("不限", max.options[3])
        assertEquals("内部编码 0 = 不限", 0, SettingsRows.ReminderOptions.MAX_REMINDERS[3])
        assertEquals("默认 3 次 ⇒ 下标 1", 1, max.selectedIndex)
    }

    @Test
    fun applyReminderSegmentMapsEveryAction() {
        val d = ReminderConfig.defaults()
        assertEquals(false, SettingsRows.applyReminderSegment(d, SegmentAction.REMINDER_ENABLED, 1).enabled)
        assertEquals(true, SettingsRows.applyReminderSegment(d.copy(enabled = false), SegmentAction.REMINDER_ENABLED, 0).enabled)
        assertEquals(Priority.URGENT, SettingsRows.applyReminderSegment(d, SegmentAction.REMINDER_THRESHOLD, 2).priorityThreshold)
        assertEquals(60 * 60_000L, SettingsRows.applyReminderSegment(d, SegmentAction.REMINDER_FIRST_DELAY, 3).firstDelayMs)
        assertEquals(120 * 60_000L, SettingsRows.applyReminderSegment(d, SegmentAction.REMINDER_REPEAT, 3).repeatIntervalMs)
        assertEquals("下标 3 = 不限(0)", 0, SettingsRows.applyReminderSegment(d, SegmentAction.REMINDER_MAX, 3).maxReminders)
        val quiet = SettingsRows.applyReminderSegment(d, SegmentAction.QUIET_HOURS, 1)
        assertEquals(22 * 60, quiet.quietStartMin)
        assertEquals(8 * 60, quiet.quietEndMin)
        val off = SettingsRows.applyReminderSegment(d.copy(quietStartMin = 600, quietEndMin = 700), SegmentAction.QUIET_HOURS, 0)
        assertEquals("关 = -1", -1, off.quietStartMin)
        assertEquals(-1, off.quietEndMin)
        // 自定义(下标 2)与越界下标:一律不改、不抛
        assertEquals(d, SettingsRows.applyReminderSegment(d, SegmentAction.QUIET_HOURS, 2))
        assertEquals(d, SettingsRows.applyReminderSegment(d, SegmentAction.REMINDER_MAX, 9))
        assertEquals(d, SettingsRows.applyReminderSegment(d, SegmentAction.ORGANIZE, 1))
    }

    @Test
    fun clickingReminderOptionDispatchesByAction() {
        var got: Pair<SegmentAction, Int>? = null
        val adapter = SettingsAdapter(
            onOrganize = {}, onTheme = {}, onClearAll = {},
            onReminderSegment = { action, index -> got = action to index },
        )
        adapter.submit(SettingsRows.reminderRows(ReminderConfig.defaults()))
        val parent = FrameLayout(ctx)
        // 行 0 = Info;行 1 = 开关;行 2 = 提醒门槛(要点的那个)
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, 2)
        val row = holder.itemView as LinearLayout
        val segmentRow = row.getChildAt(row.childCount - 1) as LinearLayout
        val segment = segmentRow.getChildAt(segmentRow.childCount - 1) as LinearLayout
        (segment.getChildAt(2) as TextView).performClick()   // 第 3 个选项 = 加急
        assertEquals(SegmentAction.REMINDER_THRESHOLD to 2, got)
    }

    /** F10:6 个分段**逐个**都要有分派(Kotlin 对 when 漏分支只给 warning)。 */
    @Test
    fun everySegmentActionHasAHandler() {
        val seen = mutableSetOf<SegmentAction>()
        val adapter = SettingsAdapter(
            onOrganize = {}, onTheme = {}, onClearAll = {},
            onReminderSegment = { action, _ -> seen += action },
        )
        adapter.submit(SettingsRows.reminderRows(ReminderConfig.defaults()))
        val parent = FrameLayout(ctx)
        val holder = adapter.onCreateViewHolder(parent, 0)
        val expected = listOf(
            SegmentAction.REMINDER_ENABLED, SegmentAction.REMINDER_THRESHOLD, SegmentAction.REMINDER_FIRST_DELAY,
            SegmentAction.REMINDER_REPEAT, SegmentAction.REMINDER_MAX, SegmentAction.QUIET_HOURS,
        )
        for ((offset, action) in expected.withIndex()) {
            val position = offset + 1   // 行 0 是 Info
            adapter.onBindViewHolder(holder, position)
            val row = holder.itemView as LinearLayout
            val segmentRow = row.getChildAt(row.childCount - 1) as LinearLayout
            val segment = segmentRow.getChildAt(segmentRow.childCount - 1) as LinearLayout
            (segment.getChildAt(0) as TextView).performClick()
        }
        assertEquals("6 个 action 必须全部回调到界面", expected.toSet(), seen)
    }
}