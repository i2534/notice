package com.notice.android.ui

import android.app.Application
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 会话角标真实未读数守卫:绑定真实 holder,读 [R.id.sessionUnread] 的实际文本/可见性。
 * 旧实现写死 "1" —— 本类用多条未读与 >99 边界区分新旧实现。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionListAdapterBadgeTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    private fun bind(unreadCount: Int, hasUnread: Boolean = unreadCount > 0): TextView {
        val adapter = SessionListAdapter {}
        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.submit(
            listOf(
                SessionItem(
                    topic = "notice",
                    title = "标题",
                    content = "内容",
                    timestamp = 1_700_000_000_000L,
                    hasUnread = hasUnread,
                    unreadCount = unreadCount,
                ),
            ),
        )
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(holder, 0)
        return holder.itemView.findViewById(R.id.sessionUnread)
    }

    @Test
    fun badgeShowsExactUnreadCount() {
        val badge = bind(unreadCount = 3)
        assertEquals(View.VISIBLE, badge.visibility)
        assertEquals("3", badge.text.toString())
    }

    @Test
    fun badgeCapsAt99Plus() {
        assertEquals("99", bind(unreadCount = 99).text.toString())
        assertEquals("99+", bind(unreadCount = 100).text.toString())
        assertEquals("99+", bind(unreadCount = 250).text.toString())
    }

    @Test
    fun badgeHiddenWhenNoUnread() {
        val badge = bind(unreadCount = 0, hasUnread = false)
        assertEquals(View.GONE, badge.visibility)
    }

    @Test
    fun badgeLabelPureFunctionBoundaries() {
        assertNull(unreadBadgeLabel(0, hasUnread = false))
        assertEquals("1", unreadBadgeLabel(1))
        assertEquals("99", unreadBadgeLabel(99))
        assertEquals("99+", unreadBadgeLabel(100))
        assertEquals("1", unreadBadgeLabel(0, hasUnread = true))
    }
}
