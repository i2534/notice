package com.notice.android.ui.logs

/**
 * 日志页的日期范围(2026-09-20 用户拍板 A 方案:今天 / 最近 3 天 / 最近 7 天 / 全部)。
 * 声明顺序即弹窗选择顺序;[days] 为 null 表示不过滤。
 */
enum class LogDayRange(val label: String, val days: Int?) {
    TODAY("今天", 1),
    LAST_3("最近 3 天", 3),
    LAST_7("最近 7 天", 7),
    ALL("全部", null),
}
