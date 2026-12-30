package com.notice.android.ui.logs

import java.time.LocalDate

/**
 * 复制 / 分享用的导出文本(纯函数):把**范围过滤后**的条目还原成 NoticeLog 行格式,
 * 保证「屏幕上看到的」与「复制走的 / 分享出去的」范围一致。
 *
 * 上限语义:超过 maxChars 时保留**尾部**(最新), 丢弃最旧 —— 与 NoticeLog.readAll 的"保尾部"口径一致,
 * 且给分享留出 Binder 1MB 事务余量。
 */
object LogExporter {

    fun export(entries: List<LogEntry>, range: LogDayRange, today: LocalDate, maxChars: Int): String {
        val text = LogListBuilder.build(entries, range, today)
            .filterIsInstance<LogListItem.Row>()
            .joinToString("\n") { format(it.entry) }
        if (maxChars <= 0) return ""
        return if (text.length <= maxChars) text else text.takeLast(maxChars)
    }

    /** 单条还原:MM-dd HH:mm:ss.SSS <L> [TAG] msg;兜底条目(day 为空)原样返回 message。 */
    internal fun format(e: LogEntry): String {
        if (e.day.isEmpty()) return e.message
        val tag = if (e.tag == null) "" else "[" + e.tag + "] "
        return e.day + " " + e.time + " " + (e.level ?: 'I') + " " + tag + e.message
    }
}
