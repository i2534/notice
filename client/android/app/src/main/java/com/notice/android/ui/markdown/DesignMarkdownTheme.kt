package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Typeface
import com.notice.android.R
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.core.MarkwonTheme

/** 把设计稿(消息正文)的 token 写进 MarkwonTheme。 */
class DesignMarkdownTheme(private val ctx: Context) : AbstractMarkwonPlugin() {

    override fun configureTheme(builder: MarkwonTheme.Builder) {
        val res = ctx.resources
        builder
            .linkColor(ctx.getColor(R.color.colorPrimary))
            .isLinkUnderlined(false)
            .codeBackgroundColor(ctx.getColor(R.color.colorCodebg))
            .codeTypeface(Typeface.MONOSPACE)
            .codeTextSize(res.getDimensionPixelSize(R.dimen.md_code_text))
            .blockQuoteWidth(res.getDimensionPixelSize(R.dimen.md_quote_width))
            .blockQuoteColor(ctx.getColor(R.color.textSecondary))
            .listItemColor(ctx.getColor(R.color.textSecondary))
            .thematicBreakColor(ctx.getColor(R.color.colorLine))
            .thematicBreakHeight(res.getDimensionPixelSize(R.dimen.md_rule_h))
        // 刻意不设 headingBreakColor:默认透明;设成 --line 会在标题后凭空画一条设计稿没有的线
        // 刻意不设 codeTextColor:默认 0 时继承 TextView 的 --ink,设了反而多此一举
    }
}
