package com.notice.android.ui.markdown

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.noties.markwon.Markwon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MarkdownNormalizerTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"
    private val img = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"

    @Test
    fun htmlTagsBecomeMarkdown() {
        val out = MarkdownNormalizer.htmlToMarkdown("这是一条 <b>很长</b> 的 <i>消息</i> 与 <code>git branch</code>")
        assertTrue(out, out.contains("**很长**"))
        assertTrue(out, out.contains("*消息*"))
        assertTrue(out, out.contains("\u0060git branch\u0060"))
    }

    @Test
    fun htmlAnchorBecomesExplicitLink() {
        assertEquals("点 [这里](https://example.com/a) 看", MarkdownNormalizer.htmlToMarkdown("点 <a href=\"https://example.com/a\">这里</a> 看"))
    }

    /**
     * 控制方补充的交互用例:Task 3 的 BareUrlLinker 只把"尖括号内含空白"视为标签,
     * 所以若 htmlToMarkdown 没先把标签(含属性里的 URL)剥掉,属性 URL 会被误包成
     * 尖括号 autolink。这里钉住"先剥标签"这一步。
     */
    @Test
    fun anchorUrlIsNotWrappedAsAutolink() {
        val out = MarkdownNormalizer.htmlToMarkdown("<a href=\"https://example.com/x\">link</a>")
        assertEquals("[link](https://example.com/x)", out)
        assertTrue("URL 不得被包成尖括号 autolink: " + out, !out.contains("<https://example.com/x>"))
        val piped = MarkdownNormalizer.normalize("<a href=\"https://example.com/x\">link</a>")
        assertTrue("管线产物不得含 <http: " + piped, !piped.contains("<http"))
    }

    @Test
    fun htmlBrBecomesHardBreak() {
        // F23:core 的 SoftLineBreak 只追加空格 => 必须落成 hard break(行尾两空格 + 换行)
        val out = MarkdownNormalizer.htmlToMarkdown("第一行<br>第二行")
        assertEquals("第一行  \n第二行", out)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val rendered = Markwon.create(ctx).toMarkdown(out).toString()
        assertTrue("渲染后必须真的换行: " + rendered, rendered.contains("\n"))
    }

    @Test
    fun htmlIsNotTouchedInsideCode() {
        val src = "说明:\n\u0060\u0060\u0060\nList<String> x = a < b;\n\u0060\u0060\u0060\n结束"
        assertEquals(src, MarkdownNormalizer.htmlToMarkdown(src))
    }

    /**
     * A2-0 新契约:normalize 只做 HTML → Markdown,资源 URL **一个字都不动**。
     * 旧的"资源 URL 折成 ![](url) + 图片独占段落"已删除(A2 由块级 View 表达块级语义)。
     * 有牙:实现若还把资源 URL 折成 ![](url)(或给它插空行),本用例立刻变红。
     */
    @Test
    fun normalizeOnlyTransformsHtmlAndLeavesResourceUrlsUntouched() {
        assertEquals("**图**$img", MarkdownNormalizer.normalize("<b>图</b>$img"))
    }

    // ---------- 修复轮 1 新增(C 尖括号不丢)----------

    /**
     * Finding C:`<https://e.com/a>` 这类**既有尖括号 autolink** 必须原样保留(D1"既有 <...> 不动")。
     * 旧通用去标签正则 `</?[a-z][a-z0-9]*[^>]*>` 会把 `https` 当标签名、`://e.com/a` 落进
     * `[^>]*`,整段删成 "",URL 文本不可恢复。
     */
    @Test
    fun existingAngleAutolinkIsNotStripped() {
        for (src in listOf("见 <https://e.com/a> 结尾", "mail <mailto:a@b.c> 结束")) {
            assertEquals("htmlToMarkdown 不得吞掉既有尖括号: " + src, src, MarkdownNormalizer.htmlToMarkdown(src))
        }
    }

    /**
     * Finding C 的组合断言:真正打到 Task 3/4 交互 —— 规范化后再交给 BareUrlLinker,
     * 既有尖括号 autolink 必须原地通过(既不被 MarkdownNormalizer 吞,也不被 linker 重包)。
     */
    @Test
    fun existingAngleAutolinkSurvivesBareUrlLinker() {
        for (src in listOf("见 <https://e.com/a> 结尾", "mail <mailto:a@b.c> 结束")) {
            val normalized = MarkdownNormalizer.normalize(src)
            assertEquals("normalize 后必须原样: " + src, src, normalized)
            assertEquals("link(normalize(...)) 后必须原样: " + src, src, BareUrlLinker.link(normalized))
        }
    }

    // ---------- 修复轮 2:命名空间前缀标签(Word/剪贴板 XML)漏删回归 ----------

    /**
     * Finding(round 2):`<o:p>` / `</v:shape>` / `<m:oMath>` 这类**命名空间前缀标签**
     * (标签名后紧跟 ':' 再接非空白、非斜杠、非 '>')必须按 D1"其余未知标签一律解包去标签"删掉。
     * 修复轮 1 把通用去标签正则收紧成"标签名后必须是空白/属性或直接收尾",漏删它们 ⇒ 字面量残留。
     */
    @Test
    fun wordNamespacePrefixedTagsAreStripped() {
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a<o:p>b"))
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a</v:shape>b"))
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a<m:oMath>b"))
    }

    /** Finding(round 2):未知标签既有的删除面(无属性/有属性/自闭合)不得回退。 */
    @Test
    fun unknownTagsWithAttributesAreStillStripped() {
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a<b>b"))
        assertEquals("xy", MarkdownNormalizer.htmlToMarkdown("x</b>y"))
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a<div class=\"img\">b"))
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a<img src=\"x\" />b"))
        assertEquals("ab", MarkdownNormalizer.htmlToMarkdown("a<span style=\"a:b\">b"))
    }

    /**
     * Finding(round 2)对照面:收紧去标签时,`[^>]*` 那类"吃到 '>' 为止"的放宽不得吞掉
     * **真 autolink**(CommonMark 规则):scheme([a-zA-Z][a-zA-Z0-9.+-]{1,31})紧跟 ':' 的绝对
     * URI,含带端口的 http;裸 email autolink 也不能因本轮回退 `[^>]*` 而新退化为被删除。
     */
    @Test
    fun trueAutolinksAreNotStrippedByTagRegex() {
        for (src in listOf(
            "见 <https://e.com/a> 尾",
            "见 <http://h:9090/x> 尾",
            "寄 <mailto:a@b.c> 尾",
            "寄 <a@b.c> 尾",
        )) {
            assertEquals("不得吞掉既有尖括号 autolink: " + src, src, MarkdownNormalizer.htmlToMarkdown(src))
        }
    }
}
