package com.notice.android.ui

import android.content.Context
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R10a 守卫(2026-09-25):详情页「来源 · 时间」必须排在正文**之前**。
 *
 * 背景(台账 §1.10 R10a):`detailMimeMeta` 原先在正文之后,长消息的正文把 ScrollView 撑满后
 * 它被推到折叠线以下 —— 真机实测打开 notice/llama 详情页时该节点**根本不在可访问树里**,
 * 连续上滑 6 次才看到「来源 crons · 2 小时前」⇒ 用户报「详情中来源一直缺失」。
 *
 * 位置断言用**父容器里的次序**而不是坐标:Robolectric 下 inflate 不测量,坐标恒为 0;
 * 而「meta 的 index < body 的 index」恰好就是「长正文无法把它顶出首屏」这个语义。
 * 与 MainTopBarLayoutTest 同款口径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailLayoutTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View =
        LayoutInflater.from(ctx).inflate(R.layout.fragment_message_detail, null, false)

    @Test
    fun sourceMetaComesBeforeBodySoLongContentCannotPushItOffScreen() {
        val root = inflate()
        val meta = root.findViewById<View>(R.id.detailMimeMeta)
        val body = root.findViewById<View>(R.id.detailMimeBody)
        val card = body.parent as ViewGroup

        assertTrue(
            "来源行与正文必须在同一个卡片容器里(card=" + card.javaClass.simpleName + ")",
            meta.parent === card,
        )
        val metaIdx = card.indexOfChild(meta)
        val bodyIdx = card.indexOfChild(body)
        assertTrue(
            "来源行必须排在正文之前,否则长正文会把它顶出首屏: meta=$metaIdx body=$bodyIdx",
            metaIdx in 0 until bodyIdx,
        )
        val topicRow = root.findViewById<View>(R.id.detailMimeTopicRow)
        val topicIdx = card.indexOfChild(topicRow)
        assertTrue(
            "来源行必须排在主题行之后(而不是被挪进卡片头部),Task 4 的落点验收依赖它: " +
                "topic=$topicIdx meta=$metaIdx",
            topicIdx in 0 until metaIdx,
        )
    }

    @Test
    fun sourceMetaIsSingleLineEllipsized() {
        val root = inflate()
        val meta = root.findViewById<TextView>(R.id.detailMimeMeta)
        assertEquals("来源行必须单行", 1, meta.maxLines)
        assertEquals("来源行必须尾部省略", TextUtils.TruncateAt.END, meta.ellipsize)
    }

    /**
     * Task 10:头部「删除」入口必须在**返回条内**,且排在「复制」之后。
     *
     * 为什么用兄弟次序而不是坐标:Robolectric 下 inflate 不测量、坐标恒 0;
     * 而"与 ‹ 同一个父容器 + 在复制之后"恰好就是"它没有跑出返回条、也没有抢在复制前面"。
     * 颜色用 colorPrimary(仓内无危险色 token;新增颜色资源会破坏主题一致性)。
     */
    @Test
    fun deleteEntrySitsInTheReturnBarRightAfterTheCopyEntry() {
        val root = inflate()
        val del = root.findViewById<View>(R.id.detailMimeDelete)
        val copy = root.findViewById<View>(R.id.detailMimeCopy)
        val back = root.findViewById<View>(R.id.detailMimeBack)

        assertNotNull("详情页头部必须有「删除」入口", del)
        assertTrue(
            "「删除」必须在返回条内(与 ‹ 同一个父容器),实际父=" + del.parent,
            del.parent === back.parent,
        )
        val bar = del.parent as ViewGroup
        assertTrue(
            "「删除」必须排在「复制」之后: copy=" + bar.indexOfChild(copy) +
                " delete=" + bar.indexOfChild(del),
            bar.indexOfChild(del) > bar.indexOfChild(copy),
        )
        assertEquals(
            "删除文案走 strings.xml 的 action_delete",
            ctx.getString(R.string.action_delete),
            (del as TextView).text.toString(),
        )
        assertEquals(
            "删除入口用 colorPrimary(不新增危险色资源)",
            ContextCompat.getColor(ctx, R.color.colorPrimary),
            del.currentTextColor,
        )
    }
}
