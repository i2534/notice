package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G12 RelativeTime 阈值边界单测(设计稿口径: 刚刚 / 分钟前 / 小时前 / 昨天 HH:mm / 更早绝对)。 */
class RelativeTimeTest {

    private val now = 1_700_000_000_000L
    private fun ago(ms: Long) = RelativeTime.format(now - ms, now)

    @Test fun within59SecondsIsJustNow() {
        assertEquals("刚刚", ago(59_000L))
    }

    @Test fun at60SecondsIsOneMinuteAgo() {
        assertEquals("1 分钟前", ago(60_000L))
    }

    @Test fun at59MinutesIsStillMinutes() {
        assertEquals("59 分钟前", ago(59 * 60_000L))
    }

    @Test fun at1HourIsOneHourAgo() {
        assertEquals("1 小时前", ago(60 * 60_000L))
    }

    @Test fun at23HoursIsStillHours() {
        assertEquals("23 小时前", ago(23 * 60 * 60_000L))
    }

    @Test fun at24HoursIsYesterdayWithClock() {
        val s = ago(24 * 60 * 60_000L)
        assertTrue("实得: $s", s.startsWith("昨天 "))
        assertEquals(8, s.length)
    }

    @Test fun at48HoursFallsBackToAbsolute() {
        val s = ago(48 * 60 * 60_000L)
        assertTrue("实得: $s", s.matches(Regex("\\d{2}-\\d{2} \\d{2}:\\d{2}")))
    }
}
