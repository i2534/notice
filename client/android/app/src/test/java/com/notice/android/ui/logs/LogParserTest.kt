package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 日志行解析口径(纯 JVM, 不依赖 Android):多行续行 / 尾部截断半行 / 通篇不可识别 / 有无 tag。
 * 字段口径对齐 NoticeLog 落盘格式 MM-dd HH:mm:ss.SSS <L> [TAG] msg。
 */
class LogParserTest {

    @Test
    fun parsesSingleLineIntoFields() {
        val e = LogParser.parse("09-18 23:20:14.661 I [SVC] onStartCommand").single()
        assertEquals("09-18", e.day)
        assertEquals("23:20:14.661", e.time)
        assertEquals('I', e.level)
        assertEquals("SVC", e.tag)
        assertEquals("onStartCommand", e.message)
    }

    @Test
    fun continuationLinesStayInSameEntry() {
        val text = "09-18 23:20:15.137 I [MQTT] connect\n" +
            "127.0.0.1:9091 topic=notice/#\n" +
            "09-18 23:20:15.192 I [KEEPALIVE] state=DISCONNECTED"
        val entries = LogParser.parse(text)
        assertEquals(2, entries.size)
        assertEquals("connect\n127.0.0.1:9091 topic=notice/#", entries[0].message)
        assertEquals("state=DISCONNECTED", entries[1].message)
    }

    @Test
    fun dropsLeadingPartialLineProducedByTailRead() {
        // readAll 取尾部 ⇒ 首行是半行("topic=notice/#" 本是上一条的续行), 必须整段丢弃
        val entries = LogParser.parse("topic=notice/#\n09-18 23:20:15.192 I [KEEPALIVE] state=DISCONNECTED")
        assertEquals(1, entries.size)
        assertEquals("state=DISCONNECTED", entries[0].message)
    }

    @Test
    fun unparseableTextBecomesOneFallbackEntryInsteadOfBeingDropped() {
        val entries = LogParser.parse("no timestamp here\nsecond line")
        assertEquals(1, entries.size)
        assertEquals("", entries[0].day)
        assertNull(entries[0].level)
        assertNull(entries[0].tag)
        assertEquals("no timestamp here\nsecond line", entries[0].message)
    }

    /**
     * 兜底分支必须与正常路径同口径:CRLF 归一为 LF, 且不裁掉尾部空白。
     * 注意正常路径本就会 `removeSuffix("\n")`(去掉整串末尾的换行"行终止符", 属既有口径),
     * 本条钉的是**尾部空白**(第二行行尾两个空格)不再被旧的 `trimEnd()` 一并裁掉。
     */
    @Test
    fun unparseableCrlfTextIsNormalizedAndKeepsTrailingWhitespace() {
        val entries = LogParser.parse("no timestamp here\r\nsecond line  \r\n")
        assertEquals(1, entries.size)
        assertEquals("", entries[0].day)
        assertNull(entries[0].level)
        assertNull(entries[0].tag)
        assertEquals("no timestamp here\nsecond line  ", entries[0].message)
    }

    @Test
    fun blankTextYieldsEmptyList() {
        assertEquals(emptyList<LogEntry>(), LogParser.parse(""))
        assertEquals(emptyList<LogEntry>(), LogParser.parse("   \n"))
    }

    @Test
    fun lineWithoutTagKeepsMessageAsIs() {
        val e = LogParser.parse("09-18 23:20:15.234 I history sync done").single()
        assertNull(e.tag)
        assertEquals("history sync done", e.message)
    }

    @Test
    fun crlfIsTolerated() {
        val e = LogParser.parse("09-18 23:20:15.234 I [SYNC] done\r\n").single()
        assertEquals("SYNC", e.tag)
        assertEquals("done", e.message)
    }
}
