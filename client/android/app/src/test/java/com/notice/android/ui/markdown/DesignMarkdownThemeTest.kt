package com.notice.android.ui.markdown

import android.content.Context
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import androidx.test.core.app.ApplicationProvider
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonSpansFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MarkwonTheme 的链接色/代码字号等**没有公开 getter**(spec F21),
 * 因此断言方式是:渲染后取 span,调 updateDrawState(paint),再读 Paint 属性。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
open class DesignMarkdownThemeTest {
    protected val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** 当前 Case 是否处于夜间限定符;子类覆写为 true。 */
    protected open fun isNight(): Boolean = false

    /**
     * 夜间子类不是"换个限定符再跑一遍"就自动有效:若 qualifiers 没生效,夜间类会静默
     * 回落白天资源,而 linkColorIsDesignBrand 两边都走 R.color.colorPrimary,照样变绿
     * (恒真)。这里钉住限定符本身,让"夜间配置丢失"必然变红。
     */
    @Test
    fun qualifiersMatchTheCase() {
        val q = org.robolectric.RuntimeEnvironment.getQualifiers()
        // 必须按 '-' 精确分段:白天串里含 "notnight",朴素 contains("night") 会误判成夜间。
        val night = q.split('-').contains("night")
        assertEquals("isNight=" + isNight() + " but qualifiers=" + q, isNight(), night)
    }

    protected fun markwon(): Markwon = Markwon.builder(ctx)
        .usePlugin(DesignMarkdownTheme(ctx))
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
                DesignSpans.install(builder, ctx)
            }
        })
        .build()

    /** 按 simpleName 取 span(不绑包路径)。 */
    protected fun spanNamed(sp: Spanned, simpleName: String): Any {
        val all = sp.getSpans(0, sp.length, Any::class.java).filter { it.javaClass.simpleName == simpleName }
        assertTrue("没有找到 " + simpleName, all.isNotEmpty())
        return all.first()
    }

    @Test
    fun linkColorIsDesignBrand() {
        val sp = markwon().toMarkdown("[文案](https://example.com/a)")
        val link = spanNamed(sp, "LinkSpan") as android.text.style.CharacterStyle
        // 直接用 TextPaint:Robolectric 下 new TextPaint(paint) 是**拷贝**(改的是包装器,
        // 原 paint.color 始终为 0),读包装器会把这条断言变成永久假红。见 task-5-report.md。
        val paint = TextPaint()
        link.updateDrawState(paint)
        assertEquals(ctx.getColor(com.notice.android.R.color.colorPrimary), paint.color)
    }

    @Test
    fun codeChipUsesDesignBackground() {
        val sp = markwon().toMarkdown("看 `git branch` 一眼")
        val code = spanNamed(sp, "CodeSpan") as android.text.style.CharacterStyle
        val paint = TextPaint()
        code.updateDrawState(paint)
        assertEquals(ctx.getColor(com.notice.android.R.color.colorCodebg), paint.bgColor)
        assertEquals(ctx.resources.getDimensionPixelSize(com.notice.android.R.dimen.md_code_text), paint.textSize.toInt())
    }

    @Test
    fun quoteUsesDesignTextColorAndPadding() {
        val sp = markwon().toMarkdown("> 引用一行")
        val fg = spanNamed(sp, "ForegroundColorSpan") as ForegroundColorSpan
        assertEquals(ctx.getColor(com.notice.android.R.color.textSecondary), fg.foregroundColor)
        val lm = spanNamed(sp, "QuoteLeadingMarginSpan") as LeadingMarginSpan
        // 竖线 3dp + 内边距 8dp => 文字缩进 11dp
        assertEquals(
            ctx.resources.getDimensionPixelSize(com.notice.android.R.dimen.md_quote_width) +
                ctx.resources.getDimensionPixelSize(com.notice.android.R.dimen.md_quote_pad),
            lm.getLeadingMargin(true),
        )
        // 列表缩进不受影响(F22 已确认 blockMargin 默认 24dp)
        val list = markwon().toMarkdown("- 一项")
        val lm2 = list.getSpans(0, list.length, LeadingMarginSpan::class.java).first()
        assertEquals((24 * ctx.resources.displayMetrics.density).toInt(), lm2.getLeadingMargin(true))
    }
}

/** 夜间限定符下重跑同一组断言(values-night 覆盖 colorPrimary/colorCodebg/textSecondary)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "night")
class DesignMarkdownThemeNightTest : DesignMarkdownThemeTest() {
    override fun isNight(): Boolean = true
}
