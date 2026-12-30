package com.notice.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.list.MessageItemView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R1 守卫(2026-09-26,用户裁定形态 A):折叠提示 = 38dp 渐变遮罩,会话气泡与单列表卡片**同一份契约**。
 * 背景(台账 §1.2 / §1.2.1):气泡原先**完全没有**提示(截断处停在一整行完整文字上,看起来像消息结束),
 * 卡片有 38dp 遮罩但走 XML `bg_fade`,会话行又有「…」⇒ 三种口径。
 *
 * 本类钉四件事:①契约(几何 + 末端色 = 容器底色) ②两处**接线**(气泡画在正文 foreground、卡片画在遮罩 View,
 * 且末端色**按侧**取 —— 只断言 visibility 的话,两侧写反或写死一侧颜色仍会全绿)
 * ③两处几何同源 ④**气泡内不得新增整宽子 View**(本约束由结构断言守;`foreground` 载体零测量参与)
 * —— **双守卫**(Fix round 1):
 * [bubbleNeverHasAFullWidthChild](结构:`bubble` 直接子 View 不得 `MATCH_PARENT`、不得新增子 View,
 * 不依赖测量)+ [collapsedBubbleDoesNotWidenToTheWholeRow](量测:行宽取**设备屏宽**,短消息气泡必须
 * 显著窄于可用宽 + 折叠态 ≤88% 屏宽)。只留量测是**假信心**:`LinearLayout` 仅在**全部**子都是
 * `MATCH_PARENT` 时才被撑到可用整宽,有 `wrap_content` 兄弟时整宽子会被反向拉伸、父不变宽。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CollapseFadeTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun entity(content: String, isOutgoing: Boolean = false) = NoticeMessageEntity(
        id = "id-1", topic = "notice/test", title = "t", content = content,
        timestamp = 1_700_000_000_000L, isOutgoing = isOutgoing,
    )

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private companion object {
        /**
         * 光栅化容差:渐变的理论位置 `overlapPx/heightPx` 是"带底"处的值,而末行像素中心在带底上方
         * 半行(≈0.5/height ≈ 0.013 ⇒ ~3/255),再加取整 ⇒ 12/255 足够,同时又远小于"颜色对调"的偏差
         * (末行 alpha 会从 ~242 掉到 ~13)。
         */
        const val FADE_ALPHA_TOLERANCE = 12

        /** 通道容差:alpha 合成后 getPixel 反预乘的取整误差(±1~2)。 */
        const val FADE_CHANNEL_TOLERANCE = 6
    }

    @Test
    fun fadeSpecCarriesTheSharedGeometryAndTheContainerColor() {
        val spec = CollapseFade.spec(ctx, R.color.surface)
        assertEquals(ctx.getColor(R.color.surface), spec.endColor)
        assertEquals(
            "遮罩高度必须取设计令牌 msg_card_fade_h(38dp)",
            ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_h),
            spec.heightPx,
        )
        assertEquals(
            "覆盖量必须取 msg_card_fade_overlap(36dp)",
            ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_overlap),
            spec.overlapPx,
        )
        assertTrue(
            "渐变必须是 [透明, 容器底色](末端色写错会变成一条色带而不是淡出)",
            spec.colors.contentEquals(intArrayOf(Color.TRANSPARENT, spec.endColor)),
        )
    }

    /**
     * I1 守卫(终审 fix wave,2026-09-26):**实际绘制几何**的像素真值。
     *
     * 前 8 例只钉"契约值"(`heightPx`/`overlapPx`/`endColor`)与"接线"(`foreground is BottomFadeDrawable`、
     * tag 读回、childCount 不变)—— 把 `top` 的减号改成加号、把 `Color.TRANSPARENT` 与 `spec.endColor`
     * 对调、把 `drawRect` 的 left/right 写反,8 例**全绿**,而用户看到的气泡会变成"底部一条实色带"或
     * "渐变方向反了"。本用例把 [CollapseFade.BottomFadeDrawable] 画进一张**真 Bitmap** 再读回像素:
     *
     *  ① 遮罩带顶以上(`y < bounds.bottom - overlapPx`)**全透明**;
     *  ② 带内 alpha **单调不减**(渐隐方向不得反);
     *  ③ 最后一行 ≈ `endColor`(期望 alpha **由 spec 现算** = `255 * overlapPx / heightPx`,不写死魔数)。
     *
     * ⚠ harness 事实(fix wave 实测,原始输出见 final-fix-report):`@Config(sdk=[33])` **默认仍是
     * legacy graphics** —— `ShadowCanvas` 不真光栅化 shader(1px 宽时整条带被画成 `paint` 的默认黑、
     * 8px 宽时只剩带顶一行实色,`getPixel` 读回垃圾)⇒ 本用例**必须**显式 `@GraphicsMode(NATIVE)`
     * (实测开了之后 `LinearGradient` 才被真正光栅化:末行 alpha=238 ≈ 242)。用例开头的 harness 自检
     * 再证明 `Bitmap.getPixel` 真能读回已绘制像素 —— 否则①会空转,此处直接红。
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bottomFadeDrawablePaintsAGradientBandThatFadesTowardTheContainerColor() {
        val spec = CollapseFade.spec(ctx, R.color.surface)
        // 画布高度由 spec 现算:带顶恒为 y=64,与 density 无关(overlapPx 在 mdpi 下 = 36)。
        val h = spec.overlapPx + 64
        val w = 8
        val x = w / 2
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // harness 自检:先画一条实色并读回,证明 pixel 路线真的可用(读不回 ⇒ 退路,不能留恒真用例)。
        canvas.drawRect(0f, 0f, w.toFloat(), 1f, Paint().apply { color = spec.endColor })
        assertEquals(
            "harness 失效:Bitmap.getPixel 读不回已绘制的实色(Robolectric native graphics 不可用," +
                "须走 fadeBand 纯函数退路);实际读回=" + Integer.toHexString(bitmap.getPixel(x, 0)),
            spec.endColor,
            bitmap.getPixel(x, 0),
        )
        bitmap.eraseColor(Color.TRANSPARENT)

        val fade = CollapseFade.BottomFadeDrawable(spec)
        fade.setBounds(0, 0, w, h)
        fade.draw(canvas)

        val top = h - spec.overlapPx
        val bottom = top + spec.heightPx

        // ① 带顶以上必须全透明(`top` 的符号改反/渐变色对调都会在这里红)。
        for (y in 0 until top) {
            assertEquals(
                "y=$y 在遮罩带顶(top=$top = $h - overlap ${spec.overlapPx})以上,必须全透明",
                0,
                Color.alpha(bitmap.getPixel(x, y)),
            )
        }

        // ② 带内 alpha 单调不减(对调 TRANSPARENT/endColor 会变成单调递减 ⇒ 红)。
        var prevAlpha = -1
        for (y in top until h) {
            val alpha = Color.alpha(bitmap.getPixel(x, y))
            assertTrue(
                "带内 alpha 必须单调不减(渐隐方向不得反):y=$y alpha=$alpha prev=$prevAlpha",
                alpha >= prevAlpha,
            )
            prevAlpha = alpha
        }
        val firstAlpha = Color.alpha(bitmap.getPixel(x, top))
        val lastAlpha = Color.alpha(bitmap.getPixel(x, h - 1))
        assertTrue(
            "带顶($top)到末行(${h - 1})必须显著变不透明:first=$firstAlpha last=$lastAlpha bottom=$bottom",
            lastAlpha > firstAlpha,
        )

        // ③ 最后一行 ≈ endColor;期望值由 spec 现算(bounds.bottom 处渐变位置 = overlapPx/heightPx)。
        val expectedAlpha = Math.round(255f * spec.overlapPx / spec.heightPx)
        assertTrue(
            "末行 alpha 应 ≈ 255*overlap/height = 255*${spec.overlapPx}/${spec.heightPx} = $expectedAlpha," +
                "实际 $lastAlpha",
            Math.abs(lastAlpha - expectedAlpha) <= FADE_ALPHA_TOLERANCE,
        )
        val lastPixel = bitmap.getPixel(x, h - 1)
        assertTrue(
            "末行必须收敛到 endColor=#" + Integer.toHexString(spec.endColor) +
                ",实际=#" + Integer.toHexString(lastPixel),
            Math.abs(Color.red(lastPixel) - Color.red(spec.endColor)) <= FADE_CHANNEL_TOLERANCE &&
                Math.abs(Color.green(lastPixel) - Color.green(spec.endColor)) <= FADE_CHANNEL_TOLERANCE &&
                Math.abs(Color.blue(lastPixel) - Color.blue(spec.endColor)) <= FADE_CHANNEL_TOLERANCE,
        )
    }

    @Test
    fun collapsedShowsFadeOnTheViewCarrier() {
        val fade = View(ctx)
        val spec = CollapseFade.spec(ctx, R.color.surface)
        CollapseFade.applyToFadeView(fade, collapsed = true, spec = spec)
        assertEquals(View.VISIBLE, fade.visibility)
        assertEquals(GradientDrawable.Orientation.TOP_BOTTOM, (fade.background as GradientDrawable).orientation)
        assertEquals("守卫要能读回末端色", spec.endColor, CollapseFade.specOf(fade)?.endColor)

        CollapseFade.applyToFadeView(fade, collapsed = false, spec = spec)
        assertEquals(View.GONE, fade.visibility)
        assertNull("解除折叠必须同时清掉可读回标记,否则 specOf 无法区分'有没有遮罩'", CollapseFade.specOf(fade))
    }

    @Test
    fun bubbleEndColorIsTheSameSideBubbleColor() {
        assertEquals("本机气泡(蓝泡)的遮罩必须收在 bubbleMe 上", R.color.bubbleMe, bubbleFadeEndColorRes(true))
        assertEquals("收到气泡(灰泡)的遮罩必须收在 bubbleThem 上", R.color.bubbleThem, bubbleFadeEndColorRes(false))
    }

    @Test
    fun conversationBubblePutsTheFadeOnTheBodyWithoutAddingAChild() {
        val adapter = ConversationAdapter {}
        // 父容器用 FrameLayout(ctx) —— 与既有先例逐字一致(`MessageRenderPointsTest:165,191,217`)。
        val vh = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        val bubble = vh.itemView.findViewById<LinearLayout>(R.id.bubble)
        val body = vh.itemView.findViewById<View>(R.id.bubbleBody)
        val childrenBefore = bubble.childCount

        adapter.submit(listOf(entity("短消息,不应触发折叠。")))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(vh, 0)
        assertNull("短消息不得装遮罩", body.foreground)
        assertNull(CollapseFade.specOf(body))

        adapter.submit(listOf(entity("长".repeat(201), isOutgoing = true)))
        // 同尺寸替换:itemCount 不变,按内容等 diff 落地。
        adapter.awaitItem(0) { (it as com.notice.android.data.NoticeMessageEntity).isOutgoing }
        adapter.onBindViewHolder(vh, 0)
        val spec = CollapseFade.specOf(body)
        assertTrue("折叠时必须给正文装上遮罩 drawable", body.foreground is CollapseFade.BottomFadeDrawable)
        assertEquals(
            "末端色必须是**本侧**泡泡色(本机=蓝泡 bubbleMe)",
            ctx.getColor(R.color.bubbleMe),
            spec?.endColor,
        )
        assertEquals(
            "遮罩不得靠新增子 View 实现(气泡内不得新增整宽子 View;本约束由结构断言守,foreground 载体零测量参与)",
            childrenBefore,
            bubble.childCount,
        )

        adapter.submit(listOf(entity("长".repeat(201), isOutgoing = false)))
        adapter.awaitItem(0) { !(it as com.notice.android.data.NoticeMessageEntity).isOutgoing }
        adapter.onBindViewHolder(vh, 0)
        assertEquals(
            "换成本机/收到必须跟着换末端色(写死一侧会在这里红)",
            ctx.getColor(R.color.bubbleThem),
            CollapseFade.specOf(body)?.endColor,
        )
    }

    @Test
    fun cardItemViewUsesTheSameContractOnItsFadeView() {
        // `MessageItemView(ctx, null)` + `bind(m, showFade)` 是既有先例(`MessageRenderPointsTest:232-237`)。
        val item = MessageItemView(ctx, null)
        item.bind(entity("短消息,不应触发折叠。"), showFade = false)
        assertEquals(View.GONE, item.findViewById<View>(R.id.itemMessageFade).visibility)

        item.bind(entity("长".repeat(201)), showFade = true)
        val fade = item.findViewById<View>(R.id.itemMessageFade)
        assertEquals(View.VISIBLE, fade.visibility)
        assertTrue("卡片遮罩也必须走 CollapseFade 的渐变背景", fade.background is GradientDrawable)
        assertEquals(
            "卡片遮罩末端色 = 卡片底色 surface",
            ctx.getColor(R.color.surface),
            CollapseFade.specOf(fade)?.endColor,
        )
    }

    @Test
    fun cardAndBubbleUseTheSameFadeGeometry() {
        val cardRoot = LayoutInflater.from(ctx).inflate(R.layout.item_message, FrameLayout(ctx), false)
        val cardFade = cardRoot.findViewById<View>(R.id.itemMessageFade)
        val heightPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_h)
        val overlapPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_overlap)

        assertEquals("卡片遮罩高度必须用设计令牌", heightPx, cardFade.layoutParams.height)
        assertEquals(
            "卡片遮罩的 -36dp 覆盖量必须与 msg_card_fade_overlap 相等(两处几何同源)",
            -overlapPx,
            (cardFade.layoutParams as LinearLayout.LayoutParams).topMargin,
        )
        assertNull(
            "卡片遮罩不得再走 XML bg_fade(已统一到 CollapseFade 代码绘制)",
            cardFade.background,
        )

        val bubbleView = View(ctx)
        CollapseFade.applyToBody(bubbleView, collapsed = true, spec = CollapseFade.spec(ctx, R.color.bubbleThem))
        val bubbleSpec = CollapseFade.specOf(bubbleView)
        assertEquals("气泡遮罩必须与卡片同高", heightPx, bubbleSpec?.heightPx)
        assertEquals("气泡遮罩必须与卡片同覆盖量", overlapPx, bubbleSpec?.overlapPx)
    }

    /**
     * 结构断言(Fix round 1):`bubble` 的**直接子 View 不得有 `layout_width=MATCH_PARENT`**,
     * 且折叠绑定**不得新增子 View**(`bubble.childCount` 不变)。
     *
     * 为什么不靠测量:`bubble` 是 `wrap_content`,而 `LinearLayout`(vertical) 只在**全部**子都是
     * `MATCH_PARENT` 时才被撑到父给的可用整宽;只要有一个内容驱动的 `wrap_content` 兄弟(气泡里的
     * 标题行/正文/meta 就是),`MATCH_PARENT` 子会被**反向拉伸到内容宽**、父宽度不变
     * (Fix round 1 实测:忠实变异下气泡仍 43/225;只有把 `bubble` 自身换成 `match_parent` 才变 296)。
     * ⇒ "整宽 overlay" 这种机制必须直接钉在结构上,量测守卫单独守不住。
     */
    @Test
    fun bubbleNeverHasAFullWidthChild() {
        val adapter = ConversationAdapter {}
        val vh = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        val bubble = vh.itemView.findViewById<LinearLayout>(R.id.bubble)
        val childrenBefore = bubble.childCount

        // XML 静态结构:折叠与否都不允许整宽直接子 View(忠实变异正是往 XML 里塞 match_parent 的 View)。
        assertNoMatchParentChild(bubble)

        adapter.submit(listOf(entity("长".repeat(201))))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(vh, 0)
        assertNoMatchParentChild(bubble)
        assertEquals(
            "折叠遮罩不得靠新增子 View 实现(childCount 不得因 bind 变化)",
            childrenBefore,
            bubble.childCount,
        )
    }

    /** `bubble` 的每个直接子 View 都不得是 `MATCH_PARENT` 宽(整宽遮罩 = 结构违规)。 */
    private fun assertNoMatchParentChild(bubble: LinearLayout) {
        for (i in 0 until bubble.childCount) {
            val child = bubble.getChildAt(i)
            assertTrue(
                "bubble 的直接子 View 不得为 layout_width=MATCH_PARENT(气泡内不得新增整宽子 View;" +
                    "本约束由结构断言守,foreground 载体零测量参与;" +
                    " child[" + i + "] id=" + childIdName(child) + " lpW=" + child.layoutParams.width + ")",
                child.layoutParams.width != ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
    }

    private fun childIdName(v: View): String = try {
        if (v.id == View.NO_ID) "<no-id>" else v.resources.getResourceEntryName(v.id)
    } catch (e: Exception) {
        "id=" + v.id
    }

    @Test
    fun collapsedBubbleDoesNotWidenToTheWholeRow() {
        // Fix round 1:行宽取**设备自身屏宽**,不再用 dp(360) —— Robolectric 默认屏宽只有 320px(mdpi),
        // 旧口径下"整行"(360)比屏还宽 ⇒ 余量被人为放大,"气泡被撑到可用宽"也可能 < 360 而放行。
        val rowWidth = ctx.resources.displayMetrics.widthPixels
        val adapter = ConversationAdapter {}
        val vh = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        val bubble = vh.itemView.findViewById<LinearLayout>(R.id.bubble)
        // 阈值不能直接用 `rowWidth - dp(24)`:`bubble` 实际能拿到的最大宽 = 行宽 - 根容器左右 padding
        // (12+12dp),而整宽气泡量得正是这个可用宽;mdpi 下 320-24 == 296 == 可用宽,用 `<=` 会把
        // **真整宽(296)**放行。故阈值 = 可用宽 - dp(24)。
        val bubbleAvailable = rowWidth - vh.itemView.paddingLeft - vh.itemView.paddingRight

        // 短消息:气泡必须**显著**窄于行宽。余量 dp(24) 依据:实测短消息气泡仅 43px
        // (标题行 19 + 气泡水平 padding 24),折叠态长 201 字为 225px,设计上限 88% 屏宽 = 281px;
        // 阈值 272px 远高于合法短消息、又严格低于"被撑到可用宽"(296)⇒ 只对短消息生效、不误伤。
        adapter.submit(listOf(entity("短")))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(vh, 0)
        measureRow(vh.itemView, rowWidth)
        assertTrue(
            "短消息气泡必须显著窄于行宽(实测 " + bubble.measuredWidth + " vs 阈值 " +
                (bubbleAvailable - dp(24)) + " [行宽 " + rowWidth + " - 根 padding " +
                (vh.itemView.paddingLeft + vh.itemView.paddingRight) + " - 余量 " + dp(24) + "])",
            bubble.measuredWidth <= bubbleAvailable - dp(24),
        )

        // 折叠态(长消息):气泡仍受 88% 屏宽上限约束(与 ConversationAdapter 的 maxBody 同源)。
        adapter.submit(listOf(entity("长".repeat(201))))
        adapter.awaitItem(0) { (it as com.notice.android.data.NoticeMessageEntity).content.length == 201 }
        adapter.onBindViewHolder(vh, 0)
        measureRow(vh.itemView, rowWidth)
        val maxBubble = (ctx.resources.displayMetrics.widthPixels * 0.88f).toInt()
        assertTrue(
            "折叠态气泡宽度必须 <= 88% 屏宽(实测 " + bubble.measuredWidth + " vs " + maxBubble + ")",
            bubble.measuredWidth <= maxBubble + dp(1),   // 0.88f 取整的 1px 容差
        )
    }

    private fun measureRow(root: View, rowWidth: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(2000), View.MeasureSpec.AT_MOST),
        )
    }
}
