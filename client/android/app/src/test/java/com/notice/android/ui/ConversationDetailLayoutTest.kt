package com.notice.android.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPopupMenu

/**
 * Task 10 守卫:会话详情返回条的「⋮ → 清空该会话」入口。
 *
 * 位置断言用**父容器里的次序**(Robolectric 下 inflate 不测量、坐标恒 0),口径与
 * MessageDetailLayoutTest / MainTopBarLayoutTest 一致:⋮ 必须与 ‹ 同一个父容器(返回条),
 * 且排在连接状态芯片之后 —— 否则它会被标题的 layout_weight 挤到别处,或跑出返回条。
 *
 * 兜底口径(spec):窄屏放不下时降级为返回条**下方**单独一行;当前实现先按返回条内交付,
 * 若真机实测宽度不足再降级 —— 那时本用例的"在返回条内"断言需同步修改。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ConversationDetailLayoutTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View =
        LayoutInflater.from(ctx).inflate(R.layout.view_conversation_detail, null, false)

    @Test
    fun moreEntrySitsInTheReturnBarAfterTheConnectionChip() {
        val root = inflate()
        val more = root.findViewById<View>(R.id.detailMoreBtn)
        val chip = root.findViewById<View>(R.id.detailConnChip)
        val back = root.findViewById<View>(R.id.detailBack)

        assertNotNull("会话详情返回条必须有「⋮」入口", more)
        assertTrue(
            "「⋮」必须在返回条内(与 ‹ 同一个父容器),实际父=" + more.parent,
            more.parent === back.parent,
        )
        val bar = more.parent as ViewGroup
        assertTrue(
            "「⋮」必须排在连接状态芯片之后: chip=" + bar.indexOfChild(chip) +
                " more=" + bar.indexOfChild(more),
            bar.indexOfChild(more) > bar.indexOfChild(chip),
        )
        assertEquals(
            "⋮ 是无文字图标,无障碍文案必须走 strings.xml 的 clear_topic",
            ctx.getString(R.string.clear_topic),
            more.contentDescription,
        )
    }

    /** 点「⋮」必须真的弹出一个含「清空该会话」单项的 PopupMenu(接线,不只是布局)。 */
    @Test
    fun tappingMoreOpensPopupMenuWithClearTopicEntry() {
        val view = ConversationDetailView(ctx)
        view.findViewById<View>(R.id.detailMoreBtn).performClick()

        val popup = requireNotNull(ShadowPopupMenu.getLatestPopupMenu()) { "点「⋮」必须弹 PopupMenu" }
        assertTrue("PopupMenu 必须真的 show", shadowOf(popup).isShowing)
        assertEquals("目前只有「清空该会话」一项", 1, popup.menu.size())
        assertEquals(
            "菜单项文案走 strings.xml 的 clear_topic",
            ctx.getString(R.string.clear_topic),
            popup.menu.getItem(0).title.toString(),
        )
    }
}
