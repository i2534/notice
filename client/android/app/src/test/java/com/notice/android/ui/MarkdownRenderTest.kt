package com.notice.android.ui

import android.content.Context
import android.text.Spanned
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Markdown 渲染回归测试(JVM / Robolectric,不依赖设备与网络)。
 *
 * 依据:设计稿 docs/superpowers/design/notice-android-ui-mockup-b.html 里消息正文(.md)对
 * Markdown 元素只定义了 5 种样式 -- b(粗体)、code(行内代码)、a(链接色)、
 * .quote(左侧竖线引用)、.img(图片占位)。本测试钉住其中**当前已正确渲染**的部分:
 * 粗体 / 斜体 / 行内代码 / 引用块 / 链接 / 列表 / 标题 / 分隔线,以及"标记不得残留"。
 *
 * 本测试只覆盖核心样式与"标记不残留"。以下能力已由渲染管线补齐,分别由其它测试类看守,
 * 不在本文件断言:
 *  - 图片与资源网关签名 URL(/api/res/<id>/<exp>/<sig>.<ext>):A2 改走**块级 View**(不再是 Markwon
 *    的 AsyncDrawableSpan)—— 分段见 MessageSegmenterTest,块级渲染见 MessageBodyViewTest;
 *    资源 URL 的识别与折叠另见 ResourceUrlTest / MarkdownNormalizerTest;
 *  - 裸链接(autolink)可点:core 的 LinkMovementMethod + 自定义 LinkResolver(MarkdownWiringTest);
 *  - 内联 HTML → Markdown:MarkdownNormalizer(htmlToMarkdown);
 *  - GFM 扩展(表格 / 删除线 / 任务列表)仍未启用,按字面量原样输出。
 *
 * 断言用 span 的**简单类名**而非全限定名,避免与 markwon 内部包路径耦合。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MarkdownRenderTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** 反引号:避免在源码里直接写,免得被格式化/粘贴弄乱。 */
    private val bt: Char = 0x60.toChar()

    private fun render(md: String): Spanned = Markdown.render(ctx, md)

    private fun count(sp: Spanned, simpleName: String): Int =
        sp.getSpans(0, sp.length, Any::class.java).count { it.javaClass.simpleName == simpleName }

    /** 被指定简单类名 span 覆盖的文本片段(按起始位置排序)。 */
    private fun covered(sp: Spanned, simpleName: String): List<String> =
        sp.getSpans(0, sp.length, Any::class.java)
            .filter { it.javaClass.simpleName == simpleName }
            .sortedBy { sp.getSpanStart(it) }
            .map { sp.subSequence(sp.getSpanStart(it), sp.getSpanEnd(it)).toString() }

    // ---------- 设计稿 .md b / .md code / .md .quote / .md a ----------

    @Test
    fun boldRendersAsStrongEmphasisWithoutMarkers() {
        val sp = render("下周三 **10:00** 线上发布会。")
        assertEquals("下周三 10:00 线上发布会。", sp.toString())
        assertEquals(listOf("10:00"), covered(sp, "StrongEmphasisSpan"))
    }

    @Test
    fun italicRendersAsEmphasisWithoutMarkers() {
        val sp = render("这是 *斜体* 文本。")
        assertEquals("这是 斜体 文本。", sp.toString())
        assertEquals(listOf("斜体"), covered(sp, "EmphasisSpan"))
    }

    @Test
    fun inlineCodeRendersAsCodeSpanWithoutBackticks() {
        val sp = render("第二段是 ${bt}git branch${bt} 示例。")
        assertFalse("行内代码不应残留反引号: " + sp, sp.toString().contains(bt))
        assertTrue("行内代码文本应保留: " + sp, sp.toString().contains("git branch"))
        assertEquals(1, count(sp, "CodeSpan"))
    }

    @Test
    fun blockQuoteRendersAsQuoteSpanAndDropsPrefix() {
        val sp = render("> 长内容在列表统一折叠预览。")
        assertEquals("长内容在列表统一折叠预览。", sp.toString())
        // Task 5 把 BlockQuote 的 span factory 换成 DesignSpans.PaddedQuoteSpanFactory(设计稿要为
        // 引用块文字上 --mut 色,core 全 jar 无 ForegroundColorSpan),所以这里不再有 core 的
        // BlockQuoteSpan,而是自绘竖线的 QuoteLeadingMarginSpan + ForegroundColorSpan。
        // Task 8 接线后 Markdown.render 才真正用上 DesignSpans;此处断言随之对齐(非放水)。
        assertEquals(listOf("长内容在列表统一折叠预览。"), covered(sp, "QuoteLeadingMarginSpan"))
    }

    @Test
    fun linkRendersLabelOnlyAndKeepsBoldSibling() {
        val sp = render("第五段演示 **加粗** 与链接 [超链接](https://example.com/a)。")
        val text = sp.toString()
        assertTrue("应显示链接文案: " + text, text.contains("超链接"))
        assertFalse("不应残留链接语法: " + text, text.contains("](https"))
        assertEquals(listOf("超链接"), covered(sp, "LinkSpan"))
        assertEquals(listOf("加粗"), covered(sp, "StrongEmphasisSpan"))
    }

    // ---------- 结构元素 ----------

    @Test
    fun bulletListGetsItemSpanPerLine() {
        val sp = render("- 第一项\n- 第二项")
        assertEquals(2, count(sp, "BulletListItemSpan"))
        assertEquals("第一项\n第二项", sp.toString())
    }

    @Test
    fun orderedListGetsItemSpanPerLine() {
        val sp = render("1. 第一项\n2. 第二项")
        assertEquals(2, count(sp, "OrderedListItemSpan"))
    }

    @Test
    fun headingAndThematicBreakRenderAsSpans() {
        val h = render("# 一级标题\n正文")
        assertEquals(1, count(h, "HeadingSpan"))
        assertFalse("标题不应残留 # 标记: " + h, h.toString().contains("#"))

        val hr = render("---\n正文")
        assertEquals(1, count(hr, "ThematicBreakSpan"))
    }

    // ---------- 回归:标记不得泄漏到界面 ----------

    @Test
    fun designSampleLeavesNoMarkdownMarkers() {
        val md = "这是一条**内容很长**的消息,在**消息详情页**完整展示、不再折叠。" +
            "\n\n第一段:项目背景说明。" +
            "\n\n第二段:${bt}git branch${bt} 与操作示例。" +
            "\n\n> 详情页无折叠遮罩,完整 Markdown 全量渲染。" +
            "\n\n第五段:**加粗**、[链接](https://example.com)、![图片](https://example.com/p.png)。"
        val sp = render(md)
        val text = sp.toString()
        for (marker in listOf("**", bt.toString(), "](", "![", "> ")) {
            assertFalse("渲染后不应残留 Markdown 标记 '" + marker + "': " + text, text.contains(marker))
        }
        assertEquals(3, count(sp, "StrongEmphasisSpan"))
        assertEquals(1, count(sp, "CodeSpan"))
        // 同上:Task 5 之后引用块的 span 是 QuoteLeadingMarginSpan(不再有 core BlockQuoteSpan)。
        assertEquals(1, count(sp, "QuoteLeadingMarginSpan"))
        assertEquals(1, count(sp, "LinkSpan"))
    }

    @Test
    fun plainTextIsPassedThroughUnchanged() {
        val msg = "下周三 10:00 线上发布会。会议链接已发到群里,请提前 5 分钟进入。"
        assertEquals(msg, render(msg).toString())
    }
}
