package com.notice.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.notice.android.R

/** 折叠提示的几何 + 取色规格(纯数据;两类载体都把它记在 `tag` 上 ⇒ 守卫能读回"该侧色/该几何")。 */
data class CollapseFadeSpec(
    val endColor: Int,
    val heightPx: Int,
    val overlapPx: Int,
) {
    /** 渐变停靠色:上透明 → 下 = 容器底色。 */
    val colors: IntArray get() = intArrayOf(Color.TRANSPARENT, endColor)
}

/**
 * 折叠提示的**唯一契约**(R1,2026-09-26 用户裁定形态 A:统一 38dp 渐变遮罩)。
 *
 * 两条不变量:
 *  1. **几何** = 高 [R.dimen.msg_card_fade_h](38dp) + 覆盖量 [R.dimen.msg_card_fade_overlap](36dp);
 *  2. **末端色必须等于承载它的容器底色** —— 卡片 = `surface`;气泡 = **该侧** `bubbleMe`/`bubbleThem`。
 *     末端色写错时遮罩不会"淡出",而会变成一条横跨容器的色带。
 *
 * **两类载体不是随意选的**:
 *  - [applyToFadeView]:独立遮罩 View —— **卡片**用(卡片根是 `match_parent`,放 View 不影响测量);
 *  - [applyToBody]:正文自己的 `foreground` —— **气泡**用。`bubble` 是 `wrap_content`,且折叠这一件事
 *    不必再往容器里加 View;`foreground` 载体在测量上**零参与**,`View.draw` 又在 `dispatchDraw`
 *    **之后**画它 ⇒ 盖在正文上、宽度 = 正文宽,行为与气泡宽度无关。
 *
 * ⚠ 结构性风险(仅此形态成立,别读成"加了整宽子就一定撑宽"):`LinearLayout`(vertical) **当且仅当
 *    全部直接子 View 都是 `layout_width="match_parent"`** 时,才把 `wrap_content` 容器撑到父给的可用
 *    整宽 —— 这正是 [com.notice.android.ui.markdown.MessageBodyView] 需要自实现 `setMaxWidth` 的形态
 *    (它的三类块 `textBlock` / `imageBlock` / `noticeRow` **全部**是 `MATCH_PARENT`);气泡里则始终有
 *    `wrap_content` 的标题行/正文/meta,**单个**整宽子只会被反向拉伸到内容宽、气泡宽度不变(实测
 *    19/201、225,气泡不变)。正因"加了就撑宽"并不成立,本条约束靠 `CollapseFadeTest` 的**结构断言**
 *    直接钉死:`bubble` 的直接子 View 不得为 `MATCH_PARENT`。
 *
 * ⚠ 提示 ≠ 截断:多段(含资源 URL)正文的折叠本身仍走"夹高度"近似(台账 §1.3 R2、渲染 spec §15.3),
 * 遮罩只是盖在硬裁边上的渐隐。**不得**因此声称"折叠已完备"。
 */
object CollapseFade {

    fun spec(ctx: Context, endColorRes: Int): CollapseFadeSpec = CollapseFadeSpec(
        endColor = ctx.getColor(endColorRes),
        heightPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_h),
        overlapPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_overlap),
    )

    /** 载体一:独立遮罩 View(卡片)。折叠时给背景,不折叠时 GONE **并清掉标记**。 */
    fun applyToFadeView(fade: View, collapsed: Boolean, spec: CollapseFadeSpec) {
        if (!collapsed) {
            fade.tag = null
            fade.visibility = View.GONE
            return
        }
        fade.tag = spec
        fade.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, spec.colors)
        fade.visibility = View.VISIBLE
    }

    /** 载体二:正文 `foreground`(气泡)。不折叠时清空 drawable **并清掉标记**。 */
    fun applyToBody(body: View, collapsed: Boolean, spec: CollapseFadeSpec) {
        if (!collapsed) {
            body.tag = null
            body.foreground = null
            return
        }
        body.tag = spec
        body.foreground = BottomFadeDrawable(spec)
    }

    /** 守卫用读回:折叠态才有值(`null` == 当前没有遮罩);两类载体都把 spec 记在 `tag`,不参与渲染。 */
    fun specOf(carrier: View): CollapseFadeSpec? = carrier.tag as? CollapseFadeSpec

    /**
     * 只画正文底部那一段渐变:渐变覆盖 `[bottom-overlap, bottom-overlap+height]`
     * (= 与卡片遮罩 View 的 `-overlap` / `+height` 同几何),画布裁在视图内
     * ⇒ 可见部分与卡片**逐像素同款**(在正文底边处 alpha = overlap/height = 36/38)。
     */
    internal class BottomFadeDrawable(private val spec: CollapseFadeSpec) : Drawable() {
        private val paint = Paint()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val top = b.bottom - spec.overlapPx
            val bottom = top + spec.heightPx
            paint.shader = LinearGradient(
                0f, top.toFloat(), 0f, bottom.toFloat(),
                Color.TRANSPARENT, spec.endColor, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(b.left.toFloat(), top.toFloat(), b.right.toFloat(), bottom.toFloat(), paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

/**
 * 气泡侧 → 遮罩末端色。必须与 `ConversationAdapter` 给气泡设的底色同源
 * (气泡底色是 adapter 用 GradientDrawable 代码设的,分 `bubbleMe`/`bubbleThem` 两色,
 *  XML 里的静态单色遮罩在蓝泡上必然错)。
 */
internal fun bubbleFadeEndColorRes(isOutgoing: Boolean): Int =
    if (isOutgoing) R.color.bubbleMe else R.color.bubbleThem
