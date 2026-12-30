package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NoticeRepository 纯逻辑 JVM 单测(普通 JUnit,无需 Robolectric/内核)。
 *
 * 覆盖顶层纯函数:
 * - [fingerprint]:指纹 `"$topic|$content"`
 * - [isSameMessage]:同一条消息判定(同 id 行、已存行是本机发出,或同指纹行与来件的 |Δt| ≤ 5s 窗)
 * - [dedupAction]:SKIP / NOTIFY / STORE_ONLY 三态
 * - [isEcho]:60s 窗口 + 指纹命中
 * - [unreadDelta]:前台恒 0、后台 NOTIFY +1
 * - [shouldEmitNewMessage]:newMessages 发射门控(前台不发射/后台 NOTIFY 发射,Task 7 补 Task 6 遗留)
 * - [parseRfc3339ToMillis]:历史补洞的时间戳解析(UTC/带时区偏移)
 * - [shouldIncludeInHistory]:补洞 24h 时间窗
 *
 * Repository 的收发/补洞/未读集成走 instrumentation/真机(见 Task 4 brief)。
 */
class NoticeRepositoryTest {

    // ---------- fingerprint ----------

    @Test
    fun fingerprintJoinsTopicAndContent() {
        assertEquals("notice/alert|磁盘告警", fingerprint("notice/alert", "磁盘告警"))
        assertEquals("notice/#|", fingerprint("notice/#", ""))
        assertEquals("|", fingerprint("", ""))
    }

    @Test
    fun fingerprintMatchesEntityCompanion() {
        assertEquals(
            NoticeMessageEntity.fingerprintOf("notice/x", "hello"),
            fingerprint("notice/x", "hello"),
        )
    }

    // ---------- dedupAction ----------

    @Test
    fun dedupActionEchoStoresOnly() {
        // 回环:即使指纹已存在,也归 STORE_ONLY(不通知不计未读)
        assertEquals(DedupAction.STORE_ONLY, dedupAction(isDuplicate = true, isEcho = true))
        assertEquals(DedupAction.STORE_ONLY, dedupAction(isDuplicate = false, isEcho = true))
    }

    @Test
    fun dedupActionSkipsOnlyOnDuplicate() {
        // 只有「判为同一条消息」才算真重复
        assertEquals(DedupAction.SKIP, dedupAction(isDuplicate = true, isEcho = false))
    }

    /**
     * 回归测试(2026-09-18):服务端 **id 撞号**本身**不得**导致 SKIP。
     *
     * 旧实现为 `existsId || existsFp -> SKIP`。broker 存储被清理/从旧备份恢复后 id 会回退,
     * 与本地旧行撞号 → 新消息被静默丢弃。真机实测:App 日志有 6 条 `[MSG] recv`(id=12..17),
     * 但库里零新增、UI 无正文、E2E 第 5 步 FAIL;而本地已占用 id 恰为 0..27 连续区间。
     */
    @Test
    fun dedupActionDoesNotSkipOnIdCollisionAlone() {
        assertEquals(DedupAction.NOTIFY, dedupAction(isDuplicate = false, isEcho = false))
    }

    // ---------- isSameMessage(判重时间窗,与 Web server/web/src/lib/dedupe.js 同值) ----------

    @Test
    fun isSameMessageWithinWindowHitsBoundary() {
        // 边界 |Δt| == 5000ms 命中(与 server/web/src/lib/dedupe.js:36 的 `<=` 一致)
        assertTrue(isSameMessage(false, 1_000L, 6_000L))
    }

    @Test
    fun isSameMessageOutsideWindowIsNewMessage() {
        // 5001ms ⇒ 超出窗,跨天/跨小时同文不再被吞
        assertFalse(isSameMessage(false, 1_000L, 6_001L))
    }

    @Test
    fun isSameMessageTrueWhenSameIdRowEvenFarApart() {
        // 库里同 id 同指纹行 = 重投递/回灌 ⇒ 同一条,不看时间窗(计划 D1 取舍)
        assertTrue(isSameMessage(true, 1_000L, 1_000_000L))
    }

    @Test
    fun isSameMessageTrueWhenExistingRowIsOutgoing() {
        // 已存同指纹行是本机发出(isOutgoing)⇒ 自发消息的回环/补洞一律认领,不看时间窗(F1)
        assertTrue(isSameMessage(false, 1_000L, 1_000_000L, existingIsOutgoing = true))
    }

    @Test
    fun isSameMessageFalseWhenNoExistingRow() {
        // 库里没有同指纹行 ⇒ 必是新消息
        assertFalse(isSameMessage(false, null, 1L))
    }

    // ---------- storageId(id 撞号时派生唯一主键) ----------

    @Test
    fun storageIdKeepsServerIdWhenNoCollision() {
        assertEquals("28", storageId("28", existsId = false, timestampMs = 1_700_000_000_000L))
    }

    @Test
    fun storageIdDerivesDistinctKeyOnCollision() {
        val sid = storageId("28", existsId = true, timestampMs = 1_700_000_000_000L)
        assertEquals("28#1700000000000", sid)
        assertTrue("派生键必须区别于本地旧行的普通 id, 否则 REPLACE 会覆盖旧消息", sid != "28")
    }

    @Test
    fun storageIdIsDeterministicSoRedeliveryStillDedups() {
        // QoS1 重投同一条:派生键稳定 -> 入库后指纹判重命中 -> SKIP, 不会重复入库
        assertEquals(
            storageId("28", existsId = true, timestampMs = 42L),
            storageId("28", existsId = true, timestampMs = 42L),
        )
    }

    // ---------- isEcho ----------

    @Test
    fun isEchoTrueWithinWindowAndFingerprintMatch() {
        val now = 1_000_000_000L
        val fp = "notice|hello"
        assertTrue(isEcho(now, fp, fp, now))
        assertTrue(isEcho(now + 30_000, fp, fp, now))
        assertTrue(isEcho(now + 60_000, fp, fp, now)) // 边界=60s 命中
        assertTrue(isEcho(now - 30_000, fp, fp, now)) // 时钟回拨也容忍
    }

    @Test
    fun isEchoFalseWhenNoLastSent() {
        val now = 1_000_000_000L
        assertFalse(isEcho(now, "notice|hello", null, 0L))
    }

    @Test
    fun isEchoFalseWhenFingerprintMismatch() {
        val now = 1_000_000_000L
        assertFalse(isEcho(now, "notice|hello", "notice|world", now))
    }

    @Test
    fun isEchoFalseOutsideWindow() {
        val now = 1_000_000_000L
        val fp = "notice|hello"
        assertFalse(isEcho(now + 60_001, fp, fp, now)) // 超出 60s 上限
        assertFalse(isEcho(now - 60_001, fp, fp, now)) // 早于发送超 60s
    }

    // ---------- unreadDelta ----------

    @Test
    fun unreadDeltaForegroundAlwaysZero() {
        assertEquals(0, unreadDelta(isForeground = true, DedupAction.NOTIFY))
        assertEquals(0, unreadDelta(isForeground = true, DedupAction.SKIP))
        assertEquals(0, unreadDelta(isForeground = true, DedupAction.STORE_ONLY))
    }

    @Test
    fun unreadDeltaBackgroundOnlyNotifyCountsOne() {
        assertEquals(1, unreadDelta(isForeground = false, DedupAction.NOTIFY))
        assertEquals(0, unreadDelta(isForeground = false, DedupAction.SKIP))
        assertEquals(0, unreadDelta(isForeground = false, DedupAction.STORE_ONLY))
    }

    // ---------- shouldEmitNewMessage(Task 7 补 Task 6 遗留:newMessages 发射门控) ----------
    // 门控语义:前台不发射;后台仅 NOTIFY 发射(SKIP/STORE_ONLY 不发射);
    // 「未读先 +1」由上方 unreadDelta 覆盖(发射前 unreadDelta==1 已落库,宿主弹通知时读到最新未读)。

    @Test
    fun emitGateForegroundNeverEmits() {
        assertFalse(shouldEmitNewMessage(isForeground = true, DedupAction.NOTIFY))
        assertFalse(shouldEmitNewMessage(isForeground = true, DedupAction.SKIP))
        assertFalse(shouldEmitNewMessage(isForeground = true, DedupAction.STORE_ONLY))
    }

    @Test
    fun emitGateBackgroundNotifyEmits() {
        assertTrue(shouldEmitNewMessage(isForeground = false, DedupAction.NOTIFY))
    }

    @Test
    fun emitGateBackgroundNonNotifyDoesNotEmit() {
        assertFalse(shouldEmitNewMessage(isForeground = false, DedupAction.SKIP))
        assertFalse(shouldEmitNewMessage(isForeground = false, DedupAction.STORE_ONLY))
    }

    // ---------- parseRfc3339ToMillis(历史补洞时间戳) ----------

    @Test
    fun rfc3339UtcParsesToMillis() {
        // 2026-09-04T10:00:00Z = 1788516000000 ms
        assertEquals(1_788_516_000_000L, parseRfc3339ToMillis("2026-09-04T10:00:00Z"))
    }

    @Test
    fun rfc3339WithOffsetParsesToMillis() {
        // 2026-09-04T10:00:00+08:00 = 02:00Z = 1788487200000 ms
        assertEquals(1_788_487_200_000L, parseRfc3339ToMillis("2026-09-04T10:00:00+08:00"))
    }

    @Test
    fun rfc3339WithFractionalSecondsParses() {
        val base = parseRfc3339ToMillis("2026-09-04T10:00:00.123456789Z")
        assertEquals(1_788_516_000_123L, base)
    }

    @Test
    fun rfc3339InvalidReturnsNull() {
        assertNull(parseRfc3339ToMillis("not-a-date"))
        assertNull(parseRfc3339ToMillis(""))
        assertNull(parseRfc3339ToMillis("2026-09-04"))
    }

    // ---------- shouldIncludeInHistory(补洞 24h 时间窗) ----------

    @Test
    fun shouldIncludeInHistoryWithin24h() {
        val now = 1_000_000_000_000L
        assertTrue(shouldIncludeInHistory(now, now))                        // 当前
        assertTrue(shouldIncludeInHistory(now - 1, now))                    // 1ms 前
        assertTrue(shouldIncludeInHistory(now - 23 * 60 * 60 * 1000L, now)) // 23h
        assertTrue(shouldIncludeInHistory(now - HISTORY_WINDOW_MS, now))    // 边界 = 24h 整,包含
    }

    @Test
    fun shouldIncludeInHistoryOutside24h() {
        val now = 1_000_000_000_000L
        assertFalse(shouldIncludeInHistory(now - HISTORY_WINDOW_MS - 1, now))     // 24h+1ms
        assertFalse(shouldIncludeInHistory(now - 2 * 24 * 60 * 60 * 1000L, now))  // 48h
        assertFalse(shouldIncludeInHistory(0L, now))                              // 1970
    }
}
