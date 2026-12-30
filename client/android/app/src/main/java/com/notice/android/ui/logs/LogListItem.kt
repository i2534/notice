package com.notice.android.ui.logs

/** 日志列表的一行:日期头或日志条目(LogListAdapter 据此分两个 viewType)。 */
sealed interface LogListItem {
    data class DayHeader(val label: String) : LogListItem
    data class Row(val entry: LogEntry) : LogListItem
}
