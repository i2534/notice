package com.notice.android.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Task 5(spec 3.4):提醒候选 / 未来最早到期 / 未读重要计数 / 计数写回 四条 SQL。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDaoReminderTest {

    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private val now = 1_800_000_000_000L
    private val min = 60_000L
    private val importantUp = listOf("important", "urgent")

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java).allowMainThreadQueries().build()
        dao = db.dao()
    }

    @After
    fun tearDown() = db.close()

    /** ageMs = 未读起点距今;0 表示 firstUnreadAtMs = 0(迁移后的老行/本机发出)。 */
    private fun row(
        id: String,
        priority: String? = "important",
        isRead: Boolean = false,
        isOutgoing: Boolean = false,
        ageMs: Long = 20 * min,
        remindCount: Int = 0,
        lastRemindAgoMs: Long = 0,
    ) = NoticeMessageEntity(
        id = id, topic = "notice/x", title = "T", content = "c" + id,
        timestamp = now, isOutgoing = isOutgoing, isRead = isRead,
        fingerprint = "notice/x|c" + id, priority = priority,
        firstUnreadAtMs = if (ageMs > 0) now - ageMs else 0L,
        remindCount = remindCount,
        lastRemindAtMs = if (lastRemindAgoMs > 0) now - lastRemindAgoMs else 0L,
    )

    private fun seed(vararg rows: NoticeMessageEntity) = runBlocking { dao.upsertAll(rows.toList()) }

    private fun candidates(
        delayMs: Long = 15 * min,
        repeatMs: Long = 30 * min,
        max: Int = 3,
        allowed: List<String> = importantUp,
        limit: Int = REMINDER_CANDIDATE_LIMIT,
    ) = runBlocking { dao.dueReminderCandidates(now, allowed, delayMs, repeatMs, max, limit) }

    @Test
    fun candidatesExcludeZeroStartRows() {
        seed(row("old", ageMs = 0), row("new", ageMs = 20 * min))
        assertEquals(listOf("new"), candidates().map { it.id })
    }

    @Test
    fun candidatesRespectThresholdSet() {
        seed(row("n", priority = "normal"), row("i", priority = "important"), row("u", priority = "urgent"), row("x", priority = null))
        assertEquals(listOf("i", "u"), candidates(allowed = importantUp).map { it.id }.sorted())
        assertEquals(listOf("u"), candidates(allowed = listOf("urgent")).map { it.id })
        assertEquals(listOf("i", "n", "u"), candidates(allowed = listOf("normal", "important", "urgent")).map { it.id }.sorted())
    }

    @Test
    fun candidatesRespectFirstDelayAndRepeatWindow() {
        seed(row("young", ageMs = 10 * min), row("mature", ageMs = 20 * min))
        assertEquals("未满首次延迟不得入选", listOf("mature"), candidates().map { it.id })

        seed(row("repeatTooEarly", remindCount = 1, lastRemindAgoMs = 10 * min))
        seed(row("repeatDue", remindCount = 1, lastRemindAgoMs = 40 * min))
        assertEquals(listOf("mature", "repeatDue"), candidates().map { it.id }.sorted())
    }

    @Test
    fun candidatesExcludeExhaustedRows() {
        seed(row("maxed", remindCount = 3), row("notMaxed", remindCount = 2))
        assertEquals(listOf("notMaxed"), candidates(max = 3).map { it.id })
    }

    @Test
    fun candidatesIgnoreReadAndOutgoing() {
        seed(row("read", isRead = true), row("out", isOutgoing = true), row("live"))
        assertEquals(listOf("live"), candidates().map { it.id })
    }

    @Test
    fun unreadImportantCountIgnoresCounters() {
        seed(row("maxedUnread", remindCount = 9), row("read", isRead = true), row("out", isOutgoing = true), row("normal", priority = "normal"), row("noPriority", priority = null))
        assertEquals("次数用尽但仍未读仍要计入(否则 1003 永不退场)", 1, runBlocking { dao.unreadImportantCount(importantUp) })
    }

    @Test
    fun markRemindedIncrementsAndStamps() {
        seed(row("a"), row("b"))
        val n = runBlocking { dao.markReminded(listOf("a", "b"), now) }
        assertEquals(2, n)
        val a = runBlocking { dao.findById("a")!! }
        assertEquals(1, a.remindCount)
        assertEquals(now, a.lastRemindAtMs)
    }

    @Test
    fun unlimitedMaxRemindersKeepsReturningCandidates() {
        seed(row("forever", remindCount = 99))
        assertEquals("maxReminders = 0 表示不限 ⇒ 用尽判定不得命中", listOf("forever"), candidates(max = 0).map { it.id })
    }

    @Test
    fun nextReminderAtMsPicksEarliestFutureDue() {
        assertNull("无行 ⇒ null", runBlocking { dao.nextReminderAtMs(importantUp, 15 * min, 30 * min, 3) })

        seed(row("first", ageMs = 10 * min))
        assertEquals("未到期行也要参与排期", now + 5 * min, runBlocking { dao.nextReminderAtMs(importantUp, 15 * min, 30 * min, 3) }!!)

        seed(row("repeat", remindCount = 1, lastRemindAgoMs = 10 * min))
        assertEquals("取最早", now + 5 * min, runBlocking { dao.nextReminderAtMs(importantUp, 15 * min, 30 * min, 3) }!!)

        seed(row("old", ageMs = 0), row("maxed", remindCount = 3))
        assertEquals("老行与用尽行都不参与", now + 5 * min, runBlocking { dao.nextReminderAtMs(importantUp, 15 * min, 30 * min, 3) }!!)
    }

    @Test
    fun candidateLimitIsAppliedAndPinned() {
        assertEquals("上限常量钉死", 50, REMINDER_CANDIDATE_LIMIT)
        seed(row("late", ageMs = 5 * min), row("early", ageMs = 20 * min), row("middle", ageMs = 12 * min))
        assertEquals("按未读起点升序取前 limit 条", listOf("early"), candidates(limit = 1).map { it.id })
        assertTrue("nextReminderAtMs 不受候选 limit 影响", runBlocking { dao.nextReminderAtMs(importantUp, 15 * min, 30 * min, 3) } != null)
    }
}
