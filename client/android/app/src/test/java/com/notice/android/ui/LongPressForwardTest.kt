package com.notice.android.ui

import android.app.Application
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.MessageSegment
import com.notice.android.ui.markdown.MessageSegmenter
import com.notice.android.ui.markdown.ResourceKind
import com.notice.android.ui.markdown.ResourceRef
import com.notice.android.ui.markdown.ResourceUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 列表侧**长按转发**契约(Task 8)。
 *
 * ## 为什么需要转发
 * [MessageBodyView] 的文本段 / 图片块 / 占位行都是**内部子 View**。落在正文上的长按由子 View 消费,
 * 容器的 OnLongClickListener 根本收不到;而 Task 9 是在**容器**上挂长按(点哪条消息都进多选)。
 * 所以三处子 View 在列表形态下必须把 performLongClick() 转发给容器 —— 与 F20 的点击转发同构,
 * 且同样必须用 this@MessageBodyView 限定(裸写在 apply 作用域里会解析成子 View 自己,无限递归)。
 *
 * ## 为什么不断言 isLongClickable(裁定 B5)
 * TextView.setTextIsSelectable(true) 内部会 setLongClickable(true),而 setOnLongClickListener(null)
 * 在部分实现里也会把 longClickable 置 true ⇒ 该断言恒真/恒假、**没有任何判别力**。
 * 正确判据是"容器上的长按监听是否被调用"(计数 lambda)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LongPressForwardTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()
    private val idA = "9kQm2XvT4pR7sLbN3wYd6A"
    private val relPath = "/api/res/" + idA + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"

    @Before
    fun setUp() {
        Markdown.resetForTest()
    }

    @After
    fun tearDown() {
        Markdown.resetForTest()
    }

    private fun ref(path: String): ResourceRef =
        ResourceUrl.findAll(path).firstOrNull() ?: error("路径不符合资源正则(样本写错): " + path)

    /** 正文绑定的统一入口:列表形态默认 textSelectable = false。 */
    private fun bodyWith(md: String, selectable: Boolean = false): MessageBodyView =
        MessageBodyView(ctx).apply {
            textSelectable = selectable
            bind(MessageSegmenter.split(Markdown.normalize(md))) { }
        }

    private fun textSegmentOf(body: MessageBodyView): TextView =
        (0 until body.childCount).map { body.getChildAt(it) }.filterIsInstance<TextView>().first()

    // ---- 1. 文本段:列表形态必须转发 -----------------------------------------

    @Test
    fun textSegmentForwardsLongPressToContainerWhenSelectionOff() {
        var longClicks = 0
        val body = bodyWith("列表里的正文一段")
        body.setOnLongClickListener {
            longClicks++
            true
        }
        val tv = textSegmentOf(body)
        tv.performLongClick()
        assertEquals("列表形态下,正文文本段的长按必须转发到容器的监听(Task 9 在多选入口挂它)", 1, longClicks)
    }

    // ---- 2. 详情页守卫:开启选段后**不得**转发 --------------------------------

    /**
     * 2026-10-19 交付的详情页"长按选段"必须保住:textSelectable = true 时若子 View 还装着长按转发,
     * 它与 Editor 的选区长按竞争(先到者赢),选段就退化。
     */
    @Test
    fun textSegmentDoesNotForwardLongPressWhenSelectionOn() {
        var longClicks = 0
        val body = bodyWith("详情页可长按选段的正文", selectable = true)
        body.setOnLongClickListener {
            longClicks++
            true
        }
        val tv = textSegmentOf(body)
        assertTrue("哨兵:详情页形态必须是可选中的 TextView", tv.isTextSelectable)
        tv.performLongClick()
        assertEquals("详情页形态不得转发长按(否则与 Editor 选区长按竞争)", 0, longClicks)
    }

    /** 先 bind(列表形态,已装转发)再切到详情页形态 ⇒ 已存在的子 View 必须被摘掉转发。 */
    @Test
    fun turningSelectionOnAfterBindStopsForwardingFromExistingChildren() {
        var longClicks = 0
        val body = bodyWith("先列表、后详情")
        body.setOnLongClickListener {
            longClicks++
            true
        }
        val tv = textSegmentOf(body)
        tv.performLongClick()
        assertEquals("哨兵:列表形态必须已能转发(否则本用例测不到摘除)", 1, longClicks)

        body.textSelectable = true
        tv.performLongClick()
        assertEquals("切到详情页形态后,已存在的子 View 不得再转发", 1, longClicks)
    }

    // ---- 3. 图片块 / 占位行:列表形态同样要转发 --------------------------------

    @Test
    fun imageBlockForwardsLongPressToContainerWhenSelectionOff() {
        var longClicks = 0
        val body = MessageBodyView(ctx).apply {
            textSelectable = false
            bind(listOf(MessageSegment.Image(relPath, ref(relPath)))) { }
        }
        body.setOnLongClickListener {
            longClicks++
            true
        }
        val frame = body.getChildAt(0) as FrameLayout
        frame.performLongClick()
        assertEquals("图片块也是正文的一部分,长按必须转发(落在图上不能变成死区)", 1, longClicks)
    }

    @Test
    fun noticeRowForwardsLongPressToContainerWhenSelectionOff() {
        var longClicks = 0
        var noticeClicks = 0
        val seg = MessageSegment.Notice(ResourceKind.AUDIO, relPath, ref(relPath))
        val body = MessageBodyView(ctx).apply {
            textSelectable = false
            bind(listOf(seg)) { noticeClicks++ }
        }
        body.setOnLongClickListener {
            longClicks++
            true
        }
        val row = body.getChildAt(0) as TextView
        row.performLongClick()
        assertEquals("音频/文件占位行同样要转发长按", 1, longClicks)
        assertEquals("长按不得被当成点击(占位行的 click 回调与长按是两条路)", 0, noticeClicks)
    }

    // ---- 4. setter 摘监听:必须逐个摘,不能只摘文本段(F1,2026-10-22 评审) ------

    /**
     * 切到详情页形态时,setter 必须摘掉**每一类**子 View 的转发,而不只是文本段。
     *
     * 为什么单独立这条:只摘文本段时,"文本段不再转发"的用例照样是绿的(它不看向图片块/占位行),
     * 于是图片块与占位行会留下"详情页长按还打到容器"的后门 —— 又和 Editor 的选区长按竞争。
     * 本用例把三类子 View 一起 bind,切形态后逐个长按,断言**一个都没留**。
     */
    @Test
    fun turningSelectionOnStopsForwardingFromEveryChildKindNotJustText() {
        var longClicks = 0
        val notice = MessageSegment.Notice(ResourceKind.AUDIO, relPath, ref(relPath))
        val body = MessageBodyView(ctx).apply {
            textSelectable = false
            bind(
                listOf(
                    MessageSegment.Text(Markdown.normalize("文本段")),
                    MessageSegment.Image(relPath, ref(relPath)),
                    notice,
                ),
            ) { }
        }
        // 与返回值用例同款前提:容器监听返回 false 时子 View 会走 showContextMenu() 兜底,
        // 未 attach 的 View(getParent() == null)在 Robolectric 下会 NPE。给个父容器让兜底正常返回。
        FrameLayout(ctx).addView(body)
        body.setOnLongClickListener {
            longClicks++
            true
        }

        assertEquals("哨兵:文本 + 图片 + 占位行应是三个并列子 View", 3, body.childCount)
        val text = body.getChildAt(0) as TextView
        val image = body.getChildAt(1) as FrameLayout
        val noticeRow = body.getChildAt(2) as TextView
        text.performLongClick()
        image.performLongClick()
        noticeRow.performLongClick()
        assertEquals("哨兵:列表形态下三处子 View 都必须已能转发(否则本用例测不到摘除)", 3, longClicks)

        body.textSelectable = true

        text.performLongClick()
        image.performLongClick()
        noticeRow.performLongClick()
        assertEquals(
            "切详情页形态后必须摘掉每个子 View 的转发:只摘文本段会让图片块/占位行留着后门",
            3,
            longClicks,
        )
    }

    // ---- 5. 返回值:必须是容器的结果,不得写死 --------------------------------

    @Test
    fun forwardedResultIsTheContainersResultNotHardcoded() {
        var containerResult = false
        var longClicks = 0
        val body = bodyWith("返回值来自容器")
        // 容器监听返回 false 时,performLongClick 会走到 showContextMenu() 兜底 —— 未 attach 的 View
        // getParent() == null 会 NPE(Robolectric 实测)。给它一个父容器,让兜底路径正常返回 false,
        // 这样"返回值是否写死"才是可判定的。
        FrameLayout(ctx).addView(body)
        body.setOnLongClickListener {
            longClicks++
            containerResult
        }
        val tv = textSegmentOf(body)

        assertFalse("容器监听返回 false 时,子 View 必须原样返回 false(写死 true 会在这里红)", tv.performLongClick())
        containerResult = true
        assertTrue("容器监听返回 true 时,子 View 必须返回 true(写死 false 会在这里红)", tv.performLongClick())
        assertEquals("两次长按都必须到达容器", 2, longClicks)
    }
}
