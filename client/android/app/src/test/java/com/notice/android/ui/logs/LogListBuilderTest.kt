package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/** 日期分组 + 范围过滤 → 列表项(纯 JVM)。 */
class LogListBuilderTest {

    private val today = LocalDate.of(2026, 9, 20)

    private fun entry(day: String, time: String, msg: String) = LogEntry(day, time, 'I', "T", msg)

    @Test
    fun insertsDayHeaderOnlyWhenDayChanges() {
        val items = LogListBuilder.build(
            listOf(
                entry("09-20", "08:00:00.000", "a"),
                entry("09-20", "09:00:00.000", "b"),
                entry("09-19", "10:00:00.000", "c"),
            ),
            LogDayRange.ALL,
            today,
        )
        assertEquals(5, items.size)
        assertEquals(LogListItem.DayHeader("今天 · 09-20 星期日"), items[0])
        assertEquals(LogListItem.Row(entry("09-20", "08:00:00.000", "a")), items[1])
        assertEquals(LogListItem.Row(entry("09-20", "09:00:00.000", "b")), items[2])
        assertEquals(LogListItem.DayHeader("昨天 · 09-19 星期六"), items[3])
        assertEquals(LogListItem.Row(entry("09-19", "10:00:00.000", "c")), items[4])
    }

    @Test
    fun filtersOutDaysOutsideRange() {
        val items = LogListBuilder.build(
            listOf(entry("09-10", "08:00:00.000", "old"), entry("09-19", "09:00:00.000", "recent")),
            LogDayRange.TODAY,
            today,
        )
        assertEquals(emptyList<LogListItem>(), items)
    }

    /** 裁定 2 的核心交互:范围内/范围外混排时, 只丢范围外, 且日期头仍按相邻变化插入。 */
    @Test
    fun keepsOnlyInRangeRowsAndStillInsertsDayHeaders() {
        val items = LogListBuilder.build(
            listOf(
                entry("09-10", "08:00:00.000", "old"),
                entry("09-19", "09:00:00.000", "recent"),
                entry("09-20", "10:00:00.000", "today"),
            ),
            LogDayRange.LAST_3,
            today,
        )
        assertEquals(4, items.size)
        assertEquals(LogListItem.DayHeader("昨天 · 09-19 星期六"), items[0])
        assertEquals(LogListItem.Row(entry("09-19", "09:00:00.000", "recent")), items[1])
        assertEquals(LogListItem.DayHeader("今天 · 09-20 星期日"), items[2])
        assertEquals(LogListItem.Row(entry("09-20", "10:00:00.000", "today")), items[3])
    }

    @Test
    fun unknownDayFallbackEntryIsAlwaysKept() {
        val items = LogListBuilder.build(
            listOf(LogEntry("", "", null, null, "raw blob")),
            LogDayRange.TODAY,
            today,
        )
        assertEquals(2, items.size)
        assertEquals(LogListItem.DayHeader(LogListBuilder.UNKNOWN_DAY_LABEL), items[0])
        assertEquals(LogListItem.Row(LogEntry("", "", null, null, "raw blob")), items[1])
    }
}
