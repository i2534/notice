package com.notice.android.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

/**
 * 冻结统计与续传状态持久化(Task 2 / D1/D3/D6)。
 *
 * 关键口径：
 * - **损坏一律降级为默认值**(= 「多补一次」，绝不为「不补」)：AOSP `SharedPreferences.getLong`
 *   遇类型不符会**抛** `ClassCastException`，**不会**返回默认值 ⇒ 实现必须 try/catch；
 * - `lastSeenElapsed`/`lastSeenUptime` 属**进程内**状态，本接口**不落盘**(接口里没有它们)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FreezeStatsTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val prefs get() = ctx.getSharedPreferences("notice_freeze_stats", Context.MODE_PRIVATE)
    private fun store(): FreezeStats = PrefsFreezeStats(ctx)

    private val hour = 60 * 60 * 1000L

    /** 固定本地时刻(默认时区)，避免 `System.currentTimeMillis()` 带来跨日/跨小时不确定性。 */
    private fun at(year: Int, month: Int, day: Int, h: Int): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, h, 0, 0)
        }.timeInMillis

    // ---- 默认值(全新安装) ----

    @Test
    fun freshInstallReturnsAllDefaults() {
        val s = store()
        val now = at(2026, 10, 8, 10)
        assertEquals("0 = 无记录", 0L, s.readLastSeenAtMs())
        assertEquals(0L, s.lastGapMs())
        assertEquals(0L, s.lastResumeAtMs())
        assertEquals(0, s.lastInsertedCount())
        assertEquals(0, s.suspendCountIn24h(now))
        assertNull(s.resumeCursor())
        assertNull(s.watermarkId())
        assertEquals(0, s.pagesThisHour(now))
        assertFalse(s.hintShownToday(now))
    }

    @Test
    fun lastSeenAtRoundTripsIntoDedicatedPrefs() {
        val s = store()
        val t = at(2026, 10, 8, 10)
        assertEquals("调用方必须先读后写：无记录时读 0", 0L, s.readLastSeenAtMs())
        s.writeLastSeenAtMs(t)
        assertEquals(t, s.readLastSeenAtMs())
        assertEquals("必须落盘到专用 prefs(跨进程/重启判定依赖它)", t, prefs.getLong("lastSeenAtMs", -1L))
    }

    // ---- writeLastSeenAtMs 节流(Wave 2 Batch 3):距上次落盘 < 60s 不写 ----

    @Test
    fun writeLastSeenAtMsThrottlesWithin60s() {
        val s = store()
        val t0 = at(2026, 10, 8, 10)
        s.writeLastSeenAtMs(t0)
        assertEquals("首次写入恒落盘", t0, s.readLastSeenAtMs())

        s.writeLastSeenAtMs(t0 + 30_000L)
        assertEquals("距上次落盘不足 60s 时跳过写入", t0, s.readLastSeenAtMs())

        s.writeLastSeenAtMs(t0 + 60_000L)
        assertEquals("距上次落盘达到 60s 时恢复写入", t0 + 60_000L, s.readLastSeenAtMs())
        assertEquals(
            "落盘值必须是节流放行后的时刻",
            t0 + 60_000L, prefs.getLong("lastSeenAtMs", -1L),
        )
    }

    // ---- 24h 窗口计数与清理 ----

    @Test
    fun suspendCountKeepsOnlyLast24hWindow() {
        val now = at(2026, 10, 8, 10)
        val s = store()
        s.markSuspend(60_000L, SuspendKind.FREEZE_HINT, now - 25 * hour)
        s.markSuspend(120_000L, SuspendKind.SLEEP_HINT, now - 2 * hour)
        s.markSuspend(180_000L, SuspendKind.MIXED, now - hour)
        assertEquals("25 小时前那条落在窗口外 ⇒ 只算 2 次", 2, s.suspendCountIn24h(now))
        assertEquals("lastGapMs 记录最近一次 gap", 180_000L, s.lastGapMs())
    }

    @Test
    fun markSuspendPurgesExpiredEntriesOnWrite() {
        val now = at(2026, 10, 8, 10)
        val expired = now - 25 * hour
        val s = store()
        s.markSuspend(1L, SuspendKind.NONE, expired)
        s.markSuspend(2L, SuspendKind.NONE, now)
        assertEquals(1, s.suspendCountIn24h(now))
        assertFalse("过期项应在写入时清掉(不让库无限增长)", prefs.getString("suspendAtMs", "")!!.contains(expired.toString()))
    }

    // ---- D3-C3：同日一次 ----

    @Test
    fun hintShownTodayFlipsAcrossLocalDay() {
        val day1 = at(2026, 10, 8, 23)
        val day2 = at(2026, 10, 9, 1)
        val s = store()
        assertFalse("没提示过", s.hintShownToday(day1))
        s.markHintShown(day1)
        assertTrue(s.hintShownToday(day1))
        assertTrue("同一本地日的其它时刻也算已提示", s.hintShownToday(day1))
        assertFalse("跨日翻转 ⇒ 允许再提示一次", s.hintShownToday(day2))
        s.markHintShown(day2)
        assertTrue(s.hintShownToday(day2))
    }

    // ---- D6：续传游标 与 水位线(语义不同) ----

    @Test
    fun resumeCursorAndWatermarkRoundTripAndFinishClearsOnlyCursor() {
        val now = at(2026, 10, 8, 10)
        val s = store()
        s.setResumeCursor("next-abc", now)
        s.setWatermarkId("63")
        assertEquals("断点 = 服务端 next_id", "next-abc", s.resumeCursor())
        assertEquals("水位线 = 已见过的最大数值 id", "63", s.watermarkId())

        s.finishBackfill()
        assertNull("补完 ⇒ 清断点", s.resumeCursor())
        assertEquals("水位线是终止边界，不随断点清除", "63", s.watermarkId())

        s.setResumeCursor(null, now)
        assertNull(s.resumeCursor())
        s.setWatermarkId(null)
        assertNull(s.watermarkId())
    }

    // ---- D1：页数令牌桶(本小时) ----

    @Test
    fun pagesThisHourAccumulatesAndResetsAcrossHourBoundary() {
        val h1 = at(2026, 10, 8, 10)
        val h2 = at(2026, 10, 8, 11)
        val s = store()
        assertEquals(0, s.pagesThisHour(h1))
        s.recordPages(3, h1)
        assertEquals(3, s.pagesThisHour(h1))
        s.recordPages(2, h1)
        assertEquals("同一小时累加", 5, s.pagesThisHour(h1))
        assertEquals("跨小时归零", 0, s.pagesThisHour(h2))
        s.recordPages(4, h2)
        assertEquals(4, s.pagesThisHour(h2))
        assertEquals("回到旧小时不再看到旧小时配额", 0, s.pagesThisHour(h1))
    }

    // ---- 统计打点 ----

    @Test
    fun noteResumeAndBackfillInsertedRoundTrip() {
        val s = store()
        val now = at(2026, 10, 8, 10)
        assertEquals(0L, s.lastResumeAtMs())
        s.noteResume(now)
        assertEquals(now, s.lastResumeAtMs())
        assertEquals(0, s.lastInsertedCount())
        s.noteBackfillInserted(7, now)
        assertEquals(7, s.lastInsertedCount())
    }

    // ---- 损坏值降级：类型不符必须返回默认值且不抛 ----

    @Test
    fun corruptedLongKeyDegradesToDefaultWithoutThrowing() {
        // AOSP getLong 遇 String 会抛 ClassCastException，而不是返回默认值
        prefs.edit().putString("lastGapMs", "not-a-number").apply()
        assertEquals("损坏 long ⇒ 默认 0，且不抛", 0L, store().lastGapMs())
    }

    @Test
    fun corruptedIntKeyDegradesToDefaultWithoutThrowing() {
        prefs.edit().putString("lastInsertedCount", "x").apply()
        assertEquals(0, store().lastInsertedCount())
    }

    @Test
    fun corruptedLastSeenAtDegradesToZero() {
        prefs.edit().putString("lastSeenAtMs", "oops").apply()
        assertEquals(0L, store().readLastSeenAtMs())
    }

    @Test
    fun corruptedStringKeysDegradeToNullWithoutThrowing() {
        prefs.edit().putLong("resumeCursor", 5L).putLong("hintDay", 1L).putLong("watermarkId", 9L).apply()
        val s = store()
        assertNull("断点类型不符 ⇒ null(= 无断点)", s.resumeCursor())
        assertNull(s.watermarkId())
        assertFalse("今日已提示类型不符 ⇒ 视为未提示", s.hintShownToday(at(2026, 10, 8, 10)))
    }

    @Test
    fun corruptedPagesHourKeyDegradesToZeroPages() {
        prefs.edit().putLong("pagesHourKey", 1L).putInt("pagesThisHour", 9).apply()
        assertEquals("小时键类型不符 ⇒ 本小时 0 页", 0, store().pagesThisHour(at(2026, 10, 8, 10)))
    }

    @Test
    fun fullyCorruptedSuspendListDegradesToZeroCount() {
        prefs.edit().putString("suspendAtMs", "oops").apply()
        assertEquals(0, store().suspendCountIn24h(at(2026, 10, 8, 10)))
    }

    @Test
    fun nonNumericEntryInSuspendListIsIgnoredButValidOnesCount() {
        val now = at(2026, 10, 8, 10)
        prefs.edit().putString("suspendAtMs", (now - hour).toString() + ",oops").apply()
        assertEquals(1, store().suspendCountIn24h(now))
    }

    @Test
    fun writingAfterCorruptionRecovers() {
        val now = at(2026, 10, 8, 10)
        prefs.edit().putString("lastGapMs", "junk").apply()
        val s = store()
        s.markSuspend(42L, SuspendKind.FREEZE_HINT, now)
        assertEquals(42L, s.lastGapMs())
        assertEquals(1, s.suspendCountIn24h(now))
    }
}
