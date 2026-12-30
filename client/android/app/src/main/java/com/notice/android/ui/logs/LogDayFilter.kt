package com.notice.android.ui.logs

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * 日期维度(纯函数, 注入 today ⇒ JVM 单测确定性):
 *  - [allowedDays]:范围 → 允许出现的 MM-dd 集合;ALL 返回 null(= 不过滤);
 *  - [label]:日期头文案 → 「今天 · 09-20 星期日」/「昨天 · 09-19 星期六」/「09-18 星期五」。
 *
 * 落盘只有 MM-dd 没有年份, 而星期需要真实年月日 ⇒ 取"最接近今天"的年份补齐
 * ([toDate]:先试 today 所在年, 若算出的日期晚于 today 再回退一年, 覆盖 12-31 / 01-01 跨年)。
 */
object LogDayFilter {

    private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd", Locale.ROOT)

    fun allowedDays(range: LogDayRange, today: LocalDate): Set<String>? {
        val days = range.days ?: return null
        return (0 until days).map { DAY.format(today.minusDays(it.toLong())) }.toSet()
    }

    fun toDate(day: String, today: LocalDate): LocalDate? {
        val parts = day.split('-')
        if (parts.size != 2) return null
        val month = parts[0].toIntOrNull() ?: return null
        val dom = parts[1].toIntOrNull() ?: return null
        return runCatching {
            val sameYear = LocalDate.of(today.year, month, dom)
            if (sameYear.isAfter(today)) sameYear.minusYears(1) else sameYear
        }.getOrNull()
    }

    fun label(day: String, today: LocalDate): String {
        val date = toDate(day, today) ?: return day
        val prefix = when (date) {
            today -> "今天 · "
            today.minusDays(1) -> "昨天 · "
            else -> ""
        }
        return prefix + day + " " + date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.CHINA)
    }
}
