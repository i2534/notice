package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** 复制/分享用的导出文本:还原 NoticeLog 行格式, 与屏幕同范围, 超长保留尾部(最新)。 */
class LogExporterTest {

    private val today = LocalDate.of(2026, 9, 20)

    @Test
    fun restoresNoticeLogLineFormat() {
        val e = LogEntry("09-18", "23:20:14.661", 'I', "SVC", "onStartCommand")
        assertEquals("09-18 23:20:14.661 I [SVC] onStartCommand", LogExporter.format(e))
    }

    @Test
    fun lineWithoutTagHasNoBrackets() {
        assertEquals(
            "09-18 23:20:15.234 I history sync done",
            LogExporter.format(LogEntry("09-18", "23:20:15.234", 'I', null, "history sync done")),
        )
    }

    @Test
    fun fallbackEntryExportsRawMessage() {
        assertEquals("raw blob", LogExporter.format(LogEntry("", "", null, null, "raw blob")))
    }

    @Test
    fun exportAppliesRangeFilter() {
        val entries = listOf(
            LogEntry("09-18", "08:00:00.000", 'I', "T", "old"),
            LogEntry("09-20", "09:00:00.000", 'I', "T", "new"),
        )
        assertEquals("09-20 09:00:00.000 I [T] new", LogExporter.export(entries, LogDayRange.TODAY, today, 10_000))
    }

    @Test
    fun exportKeepsTailWhenOverCap() {
        val entries = listOf(LogEntry("09-20", "09:00:00.000", 'E', "T", "boom"))
        val text = LogExporter.export(entries, LogDayRange.ALL, today, 12)
        assertEquals(12, text.length)
        assertTrue("超长必须保尾部(最新), 实际: " + text, text.endsWith("boom"))
    }
}
