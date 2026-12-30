package com.notice.android.ui.logs

import java.time.LocalDate

/**
 * 组装日志页列表项(纯函数):范围过滤 → 按天插入日期头。
 *
 * 口径:
 *  - 顺序**保持文件原序**(旧 → 新), 不做时间排序 —— 落盘本身有序, 排序会打乱多行续行的归属;
 *  - 日期头只在**相邻条目日期发生变化**时插一次(同一日期不重复插);
 *  - 兜底条目([LogEntry.day] 为空, 通篇不可识别)无法参与日期过滤, 一律保留并归入
 *    [UNKNOWN_DAY_LABEL] 头 —— 宁可多显示, 不静默丢日志。
 */
object LogListBuilder {

    const val UNKNOWN_DAY_LABEL = "无法识别日期"

    fun build(entries: List<LogEntry>, range: LogDayRange, today: LocalDate): List<LogListItem> {
        val allowed = LogDayFilter.allowedDays(range, today)
        val out = ArrayList<LogListItem>(entries.size + 4)
        var lastDay: String? = null
        for (e in entries) {
            if (e.day.isNotEmpty() && allowed != null && e.day !in allowed) continue
            if (e.day != lastDay) {
                out += LogListItem.DayHeader(
                    if (e.day.isEmpty()) UNKNOWN_DAY_LABEL else LogDayFilter.label(e.day, today)
                )
                lastDay = e.day
            }
            out += LogListItem.Row(e)
        }
        return out
    }
}
