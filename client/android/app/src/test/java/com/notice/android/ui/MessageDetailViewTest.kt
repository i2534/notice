package com.notice.android.ui

import android.view.ViewGroup
import android.widget.TextView
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailViewTest {

    private fun host() = Robolectric.buildActivity(LogsActivity::class.java).setup().get()

    /** 接线守卫:本页是 R.id.root 的兄弟,必须自己调 padRoot(原守卫针对 Fragment,迁移后针对本 View)。 */
    @Test
    fun padsItsOwnRoot() {
        val activity = host()
        val overlay = MessageDetailView(activity)
        activity.addContentView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        ViewCompatDispatch.dispatchTopBottom(overlay, top = 126, bottom = 130)
        assertEquals("返回条必须让开状态栏/刘海", 126, overlay.paddingTop)
        assertEquals("回复栏必须让开导航栏", 130, overlay.paddingBottom)
    }

    /** 返回按钮必须走注入的 onBack(不再直连 MainActivity.showList)。 */
    @Test
    fun backButtonInvokesInjectedCallback() {
        var backed = 0
        val overlay = MessageDetailView(host())
        overlay.bind(null, onBack = { backed++ })
        overlay.findViewById<TextView>(R.id.detailMimeBack).performClick()
        assertEquals(1, backed)
    }

    /**
     * R10a/R10b:来源文案的**唯一**构造点。补洞拿不到 client 时必须是「来源 -」,
     * 不能是「来源 」半截(台账 §1.10 R10b 实测:补洞消息显示「来源 - · 3 分钟前」)。
     */
    @Test
    fun sourceLineShowsDashWhenClientMissing() {
        assertTrue(
            "client=null 必须是「来源 - · <时间>」,实际: " + messageSourceLine(null, 0L),
            messageSourceLine(null, 0L).startsWith("来源 - · "),
        )
    }

    @Test
    fun sourceLineTreatsBlankClientAsMissing() {
        assertTrue(
            "空白 client 不能渲染成空半截,实际: " + messageSourceLine("   ", 0L),
            messageSourceLine("   ", 0L).startsWith("来源 - · "),
        )
    }

    @Test
    fun sourceLineShowsClientVerbatim() {
        assertTrue(
            "有 client 时逐字展示,实际: " + messageSourceLine("crons", 0L),
            messageSourceLine("crons", 0L).startsWith("来源 crons · "),
        )
    }
}
