package com.notice.android.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * G12 相对时间文案(对齐 mockup-b 设计稿的 `.cm .t` / `.msgf .meta` / `.mmeta`)。
 *
 * 口径: 刚刚 / N 分钟前 / N 小时前 / 昨天 HH:mm / 更早回落 MM-dd HH:mm。
 * 纯函数 + 可注入 `now`,便于 JVM 单测。
 */
object RelativeTime {

    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    fun format(ts: Long, now: Long = System.currentTimeMillis()): String {
        val diff = now - ts
        return when {
            diff < MINUTE -> "刚刚"
            diff < HOUR -> "${diff / MINUTE} 分钟前"
            diff < DAY -> "${diff / HOUR} 小时前"
            diff < 2 * DAY -> "昨天 " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))
            else -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))
        }
    }
}
