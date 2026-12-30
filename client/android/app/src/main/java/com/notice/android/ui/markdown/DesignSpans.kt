package com.notice.android.ui.markdown

import android.content.Context
import android.text.style.ForegroundColorSpan
import com.notice.android.R
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.RenderProps
import io.noties.markwon.SpanFactory
import org.commonmark.node.BlockQuote

/** core 的引用块只画竖线、不改文字色(全 jar 无 ForegroundColorSpan),这里补上。 */
object DesignSpans {

    fun install(builder: MarkwonSpansFactory.Builder, ctx: Context) {
        builder.setFactory(BlockQuote::class.java, PaddedQuoteSpanFactory(ctx))
    }

    private class PaddedQuoteSpanFactory(private val ctx: Context) : SpanFactory {

        override fun getSpans(configuration: MarkwonConfiguration, props: RenderProps): Any {
            val pad = ctx.resources.getDimensionPixelSize(R.dimen.md_quote_pad)
            return arrayOf(
                QuoteLeadingMarginSpan(
                    lineWidth = ctx.resources.getDimensionPixelSize(R.dimen.md_quote_width),
                    pad = pad,
                    lineColor = ctx.getColor(R.color.textSecondary),
                ),
                ForegroundColorSpan(ctx.getColor(R.color.textSecondary)),
            )
        }
    }

    /** 竖线 3dp + 内边距 8dp => 文字整体缩进 11dp;竖线用 --mut 自绘(不改 paint,不影响正文颜色)。 */
    private class QuoteLeadingMarginSpan(
        private val lineWidth: Int,
        private val pad: Int,
        lineColor: Int,
    ) : android.text.style.LeadingMarginSpan {
        private val linePaint = android.graphics.Paint().apply { color = lineColor }
        private val rect = android.graphics.Rect()

        override fun getLeadingMargin(first: Boolean): Int = lineWidth + pad

        override fun drawLeadingMargin(
            canvas: android.graphics.Canvas, paint: android.graphics.Paint, x: Int, dir: Int,
            top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int,
            first: Boolean, layout: android.text.Layout,
        ) {
            val left = if (dir > 0) x else x - lineWidth
            rect.set(left, top, left + lineWidth, bottom)
            canvas.drawRect(rect, linePaint)
        }
    }
}
