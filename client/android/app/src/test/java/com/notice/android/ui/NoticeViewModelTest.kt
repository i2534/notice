package com.notice.android.ui

import com.notice.android.data.NoticeMessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NoticeViewModel 纯逻辑 JVM 单测(纯函数层;ViewModel 的 StateFlow 派生/action 转发
 * 依赖主线程与 repository,属集成范围,走 instrumentation/真机)。
 *
 * 覆盖顶层纯函数:
 * - [groupSessions]:按 topic 分组取最后一条、按最新消息 timestamp 降序、unreadCount 精确统计
 * - [filterUnread]:单列表未读过滤(排除已读/本机发出)
 * - [sessionsFilter]:会话列表过滤(ALL 全量 / UNREAD 仅未读会话)
 * - [shouldCollapse]:折叠判定(换行数 ≥ maxLines 或长度 > 200)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeViewModelTest {
    private fun msg(
        id: String,
        topic: String,
        ts: Long,
        isRead: Boolean = false,
        isOutgoing: Boolean = false,
    ) = NoticeMessageEntity(
        id = id, topic = topic, title = "t", content = "c",
        timestamp = ts, isRead = isRead, isOutgoing = isOutgoing,
    )

    @Test
    fun groupTakesLatestPerTopicSortedByLatestDesc() {
        val s = groupSessions(
            listOf(
                msg("a", "t1", 1), msg("b", "t2", 5), msg("c", "t1", 3), msg("d", "t3", 2),
            ),
        )
        // 按组内最新消息 timestamp 降序:t2(5) > t1(3) > t3(2)
        assertEquals(listOf("t2", "t1", "t3"), s.map { it.topic })
        assertEquals(3L, s.first { it.topic == "t1" }.timestamp)   // t1 组内最后一条(ts=3)是 c
    }

    @Test
    fun sessionMovesToFrontWhenNewestMessageArrives() {
        val existing = listOf(
            msg("a", "t1", 1), msg("b", "t2", 5), msg("c", "t3", 2),
        )
        val before = groupSessions(existing)
        assertEquals(listOf("t2", "t3", "t1"), before.map { it.topic })
        // 追加一条「最新时间」的新消息(t1):应把 t1 顶到首位,摘要随之更新。
        val after = groupSessions(existing + msg("d", "t2", 100))
        assertEquals(100L, after.first { it.topic == "t2" }.timestamp)
        assertEquals("t2", after.first().topic)
        assertEquals(listOf("t2", "t3", "t1"), after.map { it.topic })
    }

    @Test
    fun sessionOrderIsByLatestDescWithSlashTopics() {
        // 时间戳与名称序相反:降序应按最新时间而非字母序(防假绿)。
        val s = groupSessions(
            listOf(
                msg("a", "notice/quark", 100), msg("b", "notice", 200), msg("c", "notice/opencode", 300),
            ),
        )
        assertEquals(listOf("notice/opencode", "notice", "notice/quark"), s.map { it.topic })
    }

    @Test
    fun groupSessionSummaryUsesLatestEntryFields() {
        val s = groupSessions(
            listOf(
                NoticeMessageEntity(
                    id = "a", topic = "t1", title = "旧标题", content = "旧内容", timestamp = 1,
                ),
                NoticeMessageEntity(
                    id = "b", topic = "t1", title = "新标题", content = "新内容", timestamp = 9,
                ),
            ),
        )
        assertEquals(1, s.size)
        assertEquals("t1", s[0].topic)
        assertEquals("新标题", s[0].title)
        assertEquals("新内容", s[0].content)
    }

    @Test
    fun hasUnreadFlag() {
        val s = groupSessions(
            listOf(
                msg("a", "t1", 1, isRead = true), msg("b", "t2", 2, isOutgoing = true),
            ),
        )
        assertFalse(s.first { it.topic == "t1" }.hasUnread)
        assertFalse(s.first { it.topic == "t2" }.hasUnread)
        assertEquals(0, s.first { it.topic == "t1" }.unreadCount)
        assertEquals(0, s.first { it.topic == "t2" }.unreadCount)
    }

    @Test
    fun hasUnreadTrueWhenAnyUnreadIncomingInTopic() {
        val s = groupSessions(
            listOf(
                msg("a", "t1", 1, isRead = true), msg("b", "t1", 2, isOutgoing = true), msg("c", "t1", 3),
            ),
        )
        assertTrue(s.first { it.topic == "t1" }.hasUnread)
        assertEquals(1, s.first { it.topic == "t1" }.unreadCount)
    }

    @Test
    fun unreadCountCountsMultipleUnreadPerTopicExcludingReadAndOutgoing() {
        val s = groupSessions(
            listOf(
                msg("a", "t1", 1), msg("b", "t1", 2), msg("c", "t1", 3, isRead = true),
                msg("d", "t1", 4, isOutgoing = true), msg("e", "t1", 5),
                msg("f", "t2", 6, isRead = true),
            ),
        )
        assertEquals("t1 未读 = a/b/e 三条(已读与本机发出不计)", 3, s.first { it.topic == "t1" }.unreadCount)
        assertTrue(s.first { it.topic == "t1" }.hasUnread)
        assertEquals(0, s.first { it.topic == "t2" }.unreadCount)
        assertFalse(s.first { it.topic == "t2" }.hasUnread)
    }

    @Test
    fun groupSessionsOrdersByLatestEvenWhenUnreadCountDiffers() {
        val s = groupSessions(
            listOf(
                msg("a", "old", 1), msg("b", "old", 2), msg("c", "old", 3),
                msg("d", "new", 10, isRead = true),
            ),
        )
        // new 的最新消息更晚 ⇒ 在前,即便它已读且 old 有 3 条未读。
        assertEquals(listOf("new", "old"), s.map { it.topic })
        assertEquals(0, s[0].unreadCount)
        assertEquals(3, s[1].unreadCount)
    }

    @Test
    fun filterUnreadExcludesReadAndOutgoing() {
        val r = filterUnread(
            listOf(
                msg("a", "t", 1, isRead = true), msg("b", "t", 2), msg("c", "t", 3, isOutgoing = true),
            ),
        )
        assertEquals(listOf("b"), r.map { it.id })
    }

    @Test
    fun sessionsFilterAllReturnsEverything() {
        val items = listOf(
            SessionItem("t1", "a", "c", 1, hasUnread = false, unreadCount = 0),
            SessionItem("t2", "b", "c", 2, hasUnread = true, unreadCount = 2),
        )
        assertEquals(items, sessionsFilter(items, FilterMode.ALL))
    }

    @Test
    fun sessionsFilterUnreadKeepsOnlyHasUnread() {
        val items = listOf(
            SessionItem("t1", "a", "c", 1, hasUnread = false, unreadCount = 0),
            SessionItem("t2", "b", "c", 2, hasUnread = true, unreadCount = 2),
        )
        val r = sessionsFilter(items, FilterMode.UNREAD)
        assertEquals(listOf("t2"), r.map { it.topic })
    }

    @Test
    fun shouldCollapseShortContentStaysExpanded() {
        assertFalse(shouldCollapse("单行短内容"))
        assertFalse(shouldCollapse("a\nb\nc\nd\ne"))   // 4 个换行 < 5
    }

    @Test
    fun shouldCollapseManyNewlines() {
        assertTrue(shouldCollapse("a\nb\nc\nd\ne\nf"))               // 5 个换行 ≥ COLLAPSE_LINES
        assertTrue(shouldCollapse("a\nb\nc\nd\ne", maxLines = 4))    // 4 个换行 + maxLines=4 参数生效
    }

    @Test
    fun shouldCollapseLongContent() {
        assertTrue(shouldCollapse("x".repeat(201)))
        assertFalse(shouldCollapse("x".repeat(200)))
    }
}
