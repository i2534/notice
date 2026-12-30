package com.notice.android.ui

import android.content.Context
import android.text.Spanned
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.list.MessageItemView
import com.notice.android.ui.markdown.MessageBodyView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A2-3 接线回归:三处渲染点必须真的把正文接到 [MessageBodyView],而不是"能编译就算接上了"。
 *
 * 本用例覆盖两个可以在 JVM 里驱动的渲染点 —— 列表卡片 [MessageItemView] 与
 * 会话气泡 [ConversationAdapter](详情页 MessageDetailFragment 需要 MainActivity 的 ViewModel,
 * 无法在本单测里构造;它的接线由 :app:compileDebugKotlin 强制 —— findViewById<MessageBodyView>
 * 类型错就编不过 —— 并在 A2-6 真机复核中验证)。
 *
 * 每条断言针对一个"改错了会静默退化"的点:
 *  a. 正文视图确实是容器:由**编译期类型强制**(本类的 bodyOf / 详情页的 findViewById<MessageBodyView>
 *     类型错就编不过),故本文件不再单设装饰性断言;
 *  b. bind 管线真的跑了:子视图非空 + 文本段是 Markwon 渲染过的 Spanned(而不是空 TextView);
 *  c. F20 点击链路:文本段的点击经容器转发到卡片点击(不设监听者 ⇒ 点卡片进不了详情);
 *  d. 折叠:R2 起单一文本段走 `TextView.maxLines`(**行盒边界**截断),`showFade=false` 显式解除;
 *     多段仍走容器夹高度(未修);
 *  e. 气泡的 88% 屏宽约束作用在容器的**测量宽度**上,且必须是上限而不是固定宽(经 adapter 绑定后实测);
 *  f. 列表复用安全:重 bind 必须先清空旧段(否则旧子视图与折叠预算一起留下)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageRenderPointsTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        // Markwon 单例按 uiMode 缓存;每条用例从干净状态起,避免用例间相互影响。
        Markdown.resetForTest()
    }

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /** 20 行正文:硬换行才是设计稿意义上的换行(Markwon 会把软换行折成空格)。 */
    private fun longContent(lines: Int = 20): String =
        (1..lines).joinToString("  \n") { "第 " + it + " 行正文内容" }

    private fun message(content: String, topic: String = "notice"): NoticeMessageEntity =
        NoticeMessageEntity(
            id = "id-1",
            topic = topic,
            title = "标题",
            content = content,
            timestamp = 1_700_000_000_000L,
        )

    /** 循环测量到布局请求被消耗为止(同 MessageBodyViewTest.measure 的理由)。 */
    private fun measure(view: View): Int {
        val w = MeasureSpec.makeMeasureSpec(dp(360), MeasureSpec.EXACTLY)
        val h = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var guard = 0
        do {
            view.measure(w, h)
        } while (view.isLayoutRequested && ++guard < 8)
        return view.measuredHeight
    }

    /**
     * 与 [measure] 同款循环,但返回**测量宽度**并允许指定宽度 spec(参考 MessageBodyViewTest.measureWidth):
     * 宽度上限只能在 AT_MOST 下测(EXACTLY 会让父布局直接定宽,测不出上限)。
     */
    private fun measureWidth(view: View, widthSpec: Int): Int {
        val h = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var guard = 0
        do {
            view.measure(widthSpec, h)
        } while (view.isLayoutRequested && ++guard < 8)
        return view.measuredWidth
    }

    /** 与 ConversationAdapter 同源的 88% 屏宽上限(不写死像素)。 */
    private fun bubbleMaxBodyPx(): Int {
        val dm = ctx.resources.displayMetrics
        return (dm.widthPixels * 0.88f).toInt() - (24 * dm.density).toInt()
    }

    private fun bodyOf(item: MessageItemView): MessageBodyView =
        item.findViewById(R.id.itemMessageBody)

    // ---- 1. 列表卡片:容器 + bind 管线 + F20 点击链路 -------------------------

    @Test
    fun listItemBodyIsContainerAndRendersSegments() {
        val item = MessageItemView(ctx, null)
        item.bind(message("**粗体** 与 [链接](https://example.com/a)"), showFade = false)

        val body = bodyOf(item)
        assertTrue("bind 管线必须真的跑过:容器至少应有一个段的子视图", body.childCount > 0)
        val tv = body.getChildAt(0) as TextView
        assertTrue("文本段必须是非空 Spanned(Markwon 真的生效): " + tv.text, tv.text is Spanned && tv.text.isNotEmpty())
        val names = (tv.text as Spanned).getSpans(0, tv.text.length, Any::class.java).map { it.javaClass.simpleName }
        assertTrue("**粗体** 应产出 StrongEmphasisSpan,实际 " + names, names.contains("StrongEmphasisSpan"))
    }

    /**
     * F20:容器的文本段会吞掉落在正文上的点击(LinkMovementMethod),调用方必须给容器设
     * OnClickListener 才能让"点正文进详情"恢复;MessageItemView 把它转发到自己的 performClick。
     */
    @Test
    fun listItemBodyClickForwardsToCardClick() {
        val item = MessageItemView(ctx, null)
        var cardClicked = false
        item.setOnClickListener { cardClicked = true }
        item.bind(message("正文一段"), showFade = false)

        val body = bodyOf(item)
        (body.getChildAt(0) as TextView).performClick()
        assertTrue("正文文本段点击必须经容器转发到卡片点击(F20:点正文进详情)", cardClicked)
    }

    // ---- 2. 列表卡片:折叠改为**行盒边界**截断(R2,单文本段走 maxLines)------

    /**
     * R2(2026-09-25):列表卡片的折叠必须落在**行盒边界**上。
     *
     * 唯一一个文本段走该 TextView 的 `maxLines`(`StaticLayout` 只排到第 N 行),不再靠容器夹高度;
     * `showFade=false` 必须**显式解除** `maxLines`。重 bind 后 `removeAllViews()` 会换掉子 TextView,
     * 故第二次断言必须**重取** `getChildAt(0)`(旧引用是已摘除的实例,断言它恒红)。
     */
    @Test
    fun listItemCollapseUsesMaxLinesForSingleTextSegment() {
        val item = MessageItemView(ctx, null)

        item.bind(message(longContent()), showFade = true)
        val tv = bodyOf(item).getChildAt(0) as TextView
        assertEquals("单一文本段必须靠 maxLines 在行盒边界截断", COLLAPSE_LINES, tv.maxLines)
        val collapsed = measure(bodyOf(item))
        assertTrue("折叠后高度必须 > 0,实际 " + collapsed, collapsed > 0)

        item.bind(message(longContent()), showFade = false)
        assertEquals(
            "showFade=false 必须解除 maxLines",
            Int.MAX_VALUE,
            (bodyOf(item).getChildAt(0) as TextView).maxLines,
        )
        val full = measure(bodyOf(item))
        assertTrue("不折叠必须不矮于折叠态: full=" + full + " collapsed=" + collapsed, full > collapsed)
    }

    // ---- 3. 会话气泡:同一套容器接线 + 88% 屏宽上限实测 ----------------------

    @Test
    fun conversationBubbleBodyIsContainerAndRendersSegments() {
        val adapter = ConversationAdapter {}
        val parent = FrameLayout(ctx)
        val h = adapter.onCreateViewHolder(parent, 0)
        adapter.submit(listOf(message("**粗体** 正文")))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(h, 0)

        val body = h.itemView.findViewById<MessageBodyView>(R.id.bubbleBody)
        assertTrue("bind 管线必须真的跑过:容器至少应有一个段的子视图", body.childCount > 0)
        val tv = body.getChildAt(0) as TextView
        assertTrue("文本段必须是非空 Spanned(Markwon 真的生效): " + tv.text, tv.text is Spanned && tv.text.isNotEmpty())
    }

    /**
     * 气泡的 88% 屏宽约束(设计稿 .msg{max-width:88%})必须真的作用在容器上,且是**上限**不是固定宽:
     * ConversationAdapter 对容器调 MessageBodyView.setMaxWidth(maxBody),只夹**测量宽度**、不改 LayoutParams,
     * 故这里经 adapter 绑定后**实测容器宽度**。
     *
     * 不能用 `body.layoutParams.width` 断言:item_bubble.xml 的 bubbleBody 是 wrap_content,其
     * layoutParams.width 恒为 -2,那条断言永真 —— 删掉 setMaxWidth 也照样绿(A2-3 修复轮 1 遗留的假守卫)。
     */
    @Test
    fun conversationBubbleWidthIsUpperBoundNotFixedWidth() {
        val maxBody = bubbleMaxBodyPx()
        // 宽度用 AT_MOST 且远大于上限,模拟气泡内 wrap_content 的实测入口(EXACTLY 会直接定宽、测不出上限)。
        val atMost = MeasureSpec.makeMeasureSpec(dp(10000), MeasureSpec.AT_MOST)

        val adapter = ConversationAdapter {}
        val parent = FrameLayout(ctx)
        val h = adapter.onCreateViewHolder(parent, 0)

        adapter.submit(listOf(message("很长的单段正文没有换行".repeat(30))))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(h, 0)
        val longWidth = measureWidth(h.itemView.findViewById<MessageBodyView>(R.id.bubbleBody), atMost)
        assertTrue(
            "长消息测得宽度必须 <= maxBody(" + maxBody + ") 的 88% 屏宽上限,实际 " + longWidth,
            longWidth <= maxBody,
        )

        adapter.submit(listOf(message("短")))
        // 同尺寸替换:按内容等 diff 落地(itemCount 恒为 1)。
        adapter.awaitItem(0) { (it as com.notice.android.data.NoticeMessageEntity).content == "短" }
        adapter.onBindViewHolder(h, 0)
        val shortWidth = measureWidth(h.itemView.findViewById<MessageBodyView>(R.id.bubbleBody), atMost)
        assertTrue(
            "短消息测得宽度必须 < maxBody(" + maxBody + "),证明它是上限不是固定宽;实际 " + shortWidth,
            shortWidth < maxBody,
        )
    }

    @Test
    fun conversationBubbleClickForwardsToItemClick() {
        // 走 adapter 的 onItemClick(adapter 自己在 onBindViewHolder 末尾设 itemView 监听者,
        // 若正文点击没有经容器转发到 itemView,onItemClick 不会被触发)。
        var clicked: NoticeMessageEntity? = null
        val adapter = ConversationAdapter { clicked = it }
        val parent = FrameLayout(ctx)
        val h = adapter.onCreateViewHolder(parent, 0)
        val m = message("正文一段")
        adapter.submit(listOf(m))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(h, 0)

        val body = h.itemView.findViewById<MessageBodyView>(R.id.bubbleBody)
        (body.getChildAt(0) as TextView).performClick()
        assertEquals("气泡正文点击必须转发到条目点击(F20)", m, clicked)
    }

    // ---- 4. 列表复用安全:重 bind 清空旧段 --------------------------------

    @Test
    fun rebindClearsPreviousSegments() {
        val item = MessageItemView(ctx, null)
        item.bind(message(longContent()), showFade = true)
        assertTrue("首次 bind 后应有子视图", bodyOf(item).childCount > 0)

        // 复用同一条目绑空内容:若不先 removeAllViews,旧段会留在容器里(旧消息串到新消息)。
        item.bind(message("", topic = "notice"), showFade = false)
        assertEquals("重 bind 必须先清空旧段(列表复用安全)", 0, bodyOf(item).childCount)
    }
}
