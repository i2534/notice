package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** 日期范围过滤 + 日期头文案(纯 JVM;today 注入保证确定性)。2026-09-20 是星期日(date 命令已校验)。 */
class LogDayFilterTest {

    private val today = LocalDate.of(2026, 9, 20)

    @Test
    fun allMeansNoFilter() {
        assertNull(LogDayFilter.allowedDays(LogDayRange.ALL, today))
    }

    @Test
    fun rangesMapToMmDdSets() {
        assertEquals(setOf("09-20"), LogDayFilter.allowedDays(LogDayRange.TODAY, today))
        assertEquals(setOf("09-20", "09-19", "09-18"), LogDayFilter.allowedDays(LogDayRange.LAST_3, today))
        assertEquals(
            setOf("09-20", "09-19", "09-18", "09-17", "09-16", "09-15", "09-14"),
            LogDayFilter.allowedDays(LogDayRange.LAST_7, today),
        )
    }

    @Test
    fun labelsUseTodayYesterdayThenWeekday() {
        assertEquals("今天 · 09-20 星期日", LogDayFilter.label("09-20", today))
        assertEquals("昨天 · 09-19 星期六", LogDayFilter.label("09-19", today))
        assertEquals("09-18 星期五", LogDayFilter.label("09-18", today))
    }

    @Test
    fun yearRolloverPicksPreviousYear() {
        val jan2 = LocalDate.of(2026, 1, 2)
        assertEquals(LocalDate.of(2025, 12, 31), LogDayFilter.toDate("12-31", jan2))
        assertEquals(setOf("01-02", "01-01", "12-31"), LogDayFilter.allowedDays(LogDayRange.LAST_3, jan2))
        // LAST_7 跨年时必须同时含 12 月与 1 月的 MM-dd(证明集合按字符串去重, 不会因年份不同而丢日期)
        assertEquals(
            setOf("01-02", "01-01", "12-31", "12-30", "12-29", "12-28", "12-27"),
            LogDayFilter.allowedDays(LogDayRange.LAST_7, jan2),
        )
    }

    @Test
    fun malformedDayIsNotFatal() {
        assertNull(LogDayFilter.toDate("13-40", today))
        assertNull(LogDayFilter.toDate("bad", today))
        assertEquals("bad", LogDayFilter.label("bad", today))
    }
}
