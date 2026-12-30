package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BacklogSummaryTest {

    @Test
    fun countsOnlyWhenWeWereAwayAndInsideRecoveryWindow() {
        assertTrue(countsAsOfflineBacklog(true, msSinceConnected = 1, windowMs = 120_000, wasAway = true))
        assertTrue(countsAsOfflineBacklog(true, msSinceConnected = 120_000, windowMs = 120_000, wasAway = true))
        assertFalse("窗口外不计", countsAsOfflineBacklog(true, 120_001, 120_000, wasAway = true))
        assertFalse("后台时由实时通知负责,不计积压", countsAsOfflineBacklog(false, 5, 120_000, wasAway = true))
        assertFalse("还没连上过不计", countsAsOfflineBacklog(true, 0, 120_000, wasAway = true))
        assertFalse("一直在前台(只是网络抖动重连)不得误报(RF4)", countsAsOfflineBacklog(true, 5, 120_000, wasAway = false))
    }

    /** 三态(count<=0)一律不提示;挂起/离线分流在下一例。 */
    @Test
    fun textIsNullWhenNothingToReport() {
        assertNull(backlogText(0, suspended = false))
        assertNull(backlogText(0, suspended = true))
        assertNull(backlogText(-1, suspended = false))
    }

    /** G3/D3-C2 文案分流:挂起恢复与普通离线的措辞必须不同。 */
    @Test
    fun textDistinguishesSuspendedRecoveryFromPlainOffline() {
        assertEquals("后台挂起期间收到 3 条消息", backlogText(3, suspended = true))
        assertEquals("离线期间收到 3 条消息", backlogText(3, suspended = false))
    }

    /** G3:挂起判定 —— 无记录 / 窗口边界 / 墙钟回拨。 */
    @Test
    fun suspendedIsDecidedByLastResumeInsideTheWindow() {
        val now = 1_000_000L
        assertFalse("无记录(全新安装/数据被清)不得判挂起", isSuspendedRecovery(0L, now))
        assertTrue("刚恢复", isSuspendedRecovery(now - 1, now))
        assertTrue("窗口边界(含)", isSuspendedRecovery(now - RECOVERY_WINDOW_MS, now))
        assertFalse("窗口外", isSuspendedRecovery(now - RECOVERY_WINDOW_MS - 1, now))
        assertFalse("墙钟回拨不得误判挂起", isSuspendedRecovery(now + 1, now))
    }

    /**
     * G3/D3-C3 **关键守卫**:同日已提示 ⇒ 抑制 Toast,但**仍必须消费积压**
     * (否则 _backlog 跨天累积,次日提示会报出跨天累计数);零积压则既不提示也不消费。
     */
    @Test
    fun suppressedHintStillConsumesBacklogAndZeroDoesNot() {
        val suppressed = backlogHint(count = 5, suspended = true, alreadyShownToday = true)
        assertNull("同日已提示不得再弹", suppressed.text)
        assertTrue("抑制提示时仍必须调 consumeBacklog()", suppressed.consume)

        val shown = backlogHint(count = 5, suspended = true, alreadyShownToday = false)
        assertEquals("后台挂起期间收到 5 条消息", shown.text)
        assertTrue(shown.consume)

        val none = backlogHint(count = 0, suspended = false, alreadyShownToday = false)
        assertNull(none.text)
        assertFalse("零积压不得消费(否则会清掉 awaySinceLastConsume)", none.consume)
    }
}
