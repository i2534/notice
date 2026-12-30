package com.notice.android.service

import com.notice.android.data.SuspendKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 挂起判定纯函数与常量(Task 1 / D1)的边界用例。
 *
 * 口径见 spec §5.1、plan Task 1：
 * - [suspendKind] 只做**粗标**，kind 仅提示，判据以两个原始数字为准；
 * - 同进程用**单调时钟** [shouldRecoverInProcess]，跨进程/重启才用墙钟 [shouldRecoverAcrossRestart]；
 * - `gapUptimeMs == null`(进程重建/重启)不得按 0 处理 —— 0 会把 sleepMs 算成 gapElapsed 而误判 SLEEP。
 */
class SuspendWatchdogTest {

    private val threshold = SUSPEND_THRESHOLD_MS

    // ---- 常量(D1/D6 裁定的取值) ----

    @Test
    fun constantsMatchTheRulings() {
        assertEquals("阈值 = 2 × 5min alarm(Doze 单次实测可推迟 +240s，故不下调)", 2 * KeepAliveScheduler.ALARM_INTERVAL_MS, SUSPEND_THRESHOLD_MS)
        assertEquals(10 * 60 * 1000L, SUSPEND_THRESHOLD_MS)
        assertEquals(5_000L, FREEZE_SLACK_MS)
        assertEquals("D1 的 T", 5 * 60 * 1000L, BACKFILL_FALLBACK_MS)
        assertEquals("D2 的同一分钟一次", 60_000L, RECOVER_MIN_INTERVAL_MS)
        assertEquals("D1 令牌桶", 20, PAGE_BUDGET_PER_HOUR)
        assertEquals("D6 页数上限", 20, BACKFILL_MAX_PAGES)
        assertEquals("D6 时间上限", 7L * 24 * 60 * 60 * 1000, BACKFILL_MAX_AGE_MS)
    }

    // ---- suspendKind：四态 + 阈值边界 ----

    @Test
    fun zeroGapIsNone() {
        assertEquals(SuspendKind.NONE, suspendKind(0L, 0L))
    }

    @Test
    fun justBelowThresholdIsNone() {
        assertEquals(SuspendKind.NONE, suspendKind(threshold - 1, threshold - 1))
    }

    @Test
    fun exactlyThresholdWithBothClocksMovingIsFreezeHint() {
        // 两钟同步推进 ⇒ 设备没睡，进程很可能被冻/被饿死
        assertEquals(SuspendKind.FREEZE_HINT, suspendKind(threshold, threshold))
    }

    @Test
    fun sleepAtFreezeSlackBoundaryIsFreezeHint() {
        assertEquals(SuspendKind.FREEZE_HINT, suspendKind(threshold, threshold - FREEZE_SLACK_MS))
    }

    @Test
    fun sleepOneMsAboveFreezeSlackIsMixed() {
        assertEquals(SuspendKind.MIXED, suspendKind(threshold, threshold - FREEZE_SLACK_MS - 1))
    }

    @Test
    fun sleepOneMsBelowHalfIsMixed() {
        assertEquals(SuspendKind.MIXED, suspendKind(threshold, threshold - (threshold / 2 - 1)))
    }

    @Test
    fun sleepExactlyHalfIsSleepHint() {
        assertEquals(SuspendKind.SLEEP_HINT, suspendKind(threshold, threshold - threshold / 2))
    }

    @Test
    fun deepSleepDominatedGapIsSleepHint() {
        // 深睡 9 分钟 + 进程没被冻 1 分钟：uptimeMillis 只推进 1 分钟
        assertEquals(SuspendKind.SLEEP_HINT, suspendKind(10 * 60_000L, 60_000L))
    }

    // ---- suspendKind：null 不得按 0 处理 ----

    @Test
    fun nullUptimeAtThresholdIsFreezeHintNotSleep() {
        assertEquals(
            "null = 无联立证据(进程重建/重启)，走 FREEZE_HINT 兜底",
            SuspendKind.FREEZE_HINT,
            suspendKind(threshold, null),
        )
    }

    @Test
    fun nullUptimeOnHugeGapIsStillFreezeHint() {
        assertEquals(SuspendKind.FREEZE_HINT, suspendKind(6 * 60 * 60_000L, null))
    }

    @Test
    fun nullUptimeBelowThresholdIsStillNone() {
        assertEquals(SuspendKind.NONE, suspendKind(threshold - 1, null))
    }

    // ---- shouldRecoverInProcess：单调时钟 + 阈值边界 ----

    @Test
    fun inProcessWithoutMemoryStateNeverTriggers() {
        assertFalse("lastSeenElapsed = 0 = 本进程还没记录过 ⇒ 交给跨进程分支", shouldRecoverInProcess(0L, threshold, threshold))
    }

    @Test
    fun inProcessOneMsBelowThresholdIsFalse() {
        assertFalse(shouldRecoverInProcess(1_000L, 1_000L + threshold - 1, threshold))
    }

    @Test
    fun inProcessExactlyAtThresholdIsTrue() {
        assertTrue(shouldRecoverInProcess(1_000L, 1_000L + threshold, threshold))
    }

    @Test
    fun inProcessDeepSleepWithTinyUptimeGapStillTriggers() {
        // 整夜深睡：uptimeMillis 几乎不推进，但 elapsedRealtime 已推进 ≥ 阈值 ⇒ 必须触发。
        // 判据只能是 elapsedRealtime；gapUptime 只用来把 kind 粗标成 SLEEP_HINT。
        val lastSeenElapsed = 1_000_000L
        val nowElapsed = lastSeenElapsed + threshold
        val gapUptime = 3_000L
        assertTrue("深睡也必须补(gapUptime 小不构成不触发理由)", shouldRecoverInProcess(lastSeenElapsed, nowElapsed, threshold))
        assertEquals("同一组数字的 kind 是 SLEEP_HINT，但不影响触发", SuspendKind.SLEEP_HINT, suspendKind(threshold, gapUptime))
    }

    // ---- shouldRecoverAcrossRestart：墙钟首次/回拨/前跳/边界 ----

    @Test
    fun acrossRestartFreshInstallNeverTriggers() {
        assertFalse("lastSeenAtMs = 0(无记录)不得触发", shouldRecoverAcrossRestart(0L, threshold, threshold))
    }

    @Test
    fun acrossRestartClockRollbackDoesNotTrigger() {
        val last = 1_700_000_000_000L
        assertFalse("墙钟回拨(now < lastSeen)不得触发", shouldRecoverAcrossRestart(last, last - 60_000L, threshold))
        assertFalse(shouldRecoverAcrossRestart(last, last, threshold))
    }

    @Test
    fun acrossRestartOneMsBelowThresholdIsFalse() {
        val last = 1_700_000_000_000L
        assertFalse(shouldRecoverAcrossRestart(last, last + threshold - 1, threshold))
    }

    @Test
    fun acrossRestartExactlyAtThresholdIsTrue() {
        val last = 1_700_000_000_000L
        assertTrue(shouldRecoverAcrossRestart(last, last + threshold, threshold))
    }

    @Test
    fun acrossRestartWallClockForwardJumpIsToleratedAsOneExtraBackfill() {
        val last = 1_700_000_000_000L
        assertTrue("墙钟前跳按「多补一次」容忍(受 D2 限流约束)", shouldRecoverAcrossRestart(last, last + 30L * 24 * 60 * 60 * 1000, threshold))
    }
}
