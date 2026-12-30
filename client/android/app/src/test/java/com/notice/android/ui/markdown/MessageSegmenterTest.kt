package com.notice.android.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A2-1 切分器回归(纯 JVM,不碰任何 Android API)。
 *
 * 每条规则至少一个用例,规则编号见 [MessageSegmenter] 的 KDoc 与计划 A2-1 表:
 *  1 代码区不切;2 ![](资源URL) 整条吃掉;3 裸 image;4 裸 audio/other;
 *  5 [文案](资源URL) audio/other;6 [文案](资源URL) image kind 保持链接;
 *  7 非资源图片/链接留 Text;8 Text 段做 autolink + 空段丢弃。
 */
class MessageSegmenterTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"
    private val img = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
    private val aud = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a"
    private val other = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.pdf"

    // ---------- 规则 1:代码区不切 ----------

    @Test
    fun resourceUrlInsideCodeIsNotSegmented() {
        val src = "示例 \u0060$img\u0060 与\n\u0060\u0060\u0060\n$aud\n\u0060\u0060\u0060\n完"
        val segs = MessageSegmenter.split(src)
        assertEquals(1, segs.size)
        assertEquals(MessageSegment.Text(src), segs[0])
    }

    @Test
    fun imageSyntaxInsideFencedCodeIsNotSegmented() {
        val src = "示例:\n\u0060\u0060\u0060\n先 ![](x) 后\n\u0060\u0060\u0060\n结束"
        assertEquals(listOf(MessageSegment.Text(src)), MessageSegmenter.split(src))
    }

    @Test
    fun imageSyntaxInsideInlineCodeIsNotSegmented() {
        val src = "写法 \u0060先 ![](x) 后\u0060 即可"
        assertEquals(listOf(MessageSegment.Text(src)), MessageSegmenter.split(src))
    }

    // ---------- 规则 2:![](资源URL) 吃掉整个 ![](...) ----------

    @Test
    fun markdownImageSyntaxIsConsumedWhole() {
        val segs = MessageSegmenter.split("前![]($img)后")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("前"), segs[0])
        assertEquals(MessageSegment.Text("后"), segs[2])
        assertEquals(img, (segs[1] as MessageSegment.Image).url)
    }

    @Test
    fun existingMarkdownImageTargetBecomesSingleImageSegment() {
        val segs = MessageSegmenter.split("![]($img)")
        assertEquals(1, segs.size)
        val image = segs[0] as MessageSegment.Image
        assertEquals(img, image.url)
        assertEquals(ResourceKind.IMAGE, image.ref?.kind)
    }

    /** 控制方裁定:type 由 ref.kind 决定 —— ![](audioUrl) 也是 Notice,且不丢 URL。 */
    @Test
    fun markdownImageOfAudioResourceBecomesNotice() {
        val segs = MessageSegmenter.split("![]($aud)")
        assertEquals(1, segs.size)
        val notice = segs[0] as MessageSegment.Notice
        assertEquals(ResourceKind.AUDIO, notice.kind)
        assertEquals(aud, notice.url)
    }

    // ---------- 规则 3:裸 image 资源 ----------

    @Test
    fun bareImageResourceBecomesImageSegment() {
        val segs = MessageSegmenter.split("看图 $img 完")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("看图 "), segs[0])
        assertEquals(MessageSegment.Text(" 完"), segs[2])
        val img0 = segs[1] as MessageSegment.Image
        assertEquals(img, img0.url)
        assertEquals(ResourceKind.IMAGE, img0.ref?.kind)
    }

    // ---------- 规则 4:裸 audio/other 资源 ----------

    @Test
    fun audioResourceBecomesNoticeSegment() {
        val segs = MessageSegmenter.split("听 $aud")
        assertEquals(2, segs.size)
        assertEquals(ResourceKind.AUDIO, (segs[1] as MessageSegment.Notice).kind)
    }

    @Test
    fun otherResourceBecomesNoticeSegment() {
        val segs = MessageSegmenter.split("下 $other")
        assertEquals(2, segs.size)
        assertEquals(MessageSegment.Text("下 "), segs[0])
        val notice = segs[1] as MessageSegment.Notice
        assertEquals(ResourceKind.OTHER, notice.kind)
        assertEquals(other, notice.url)
    }

    // ---------- 规则 5:[文案](资源URL) audio/other ----------

    @Test
    fun audioLinkFormBecomesNoticeAndIsConsumedWhole() {
        val segs = MessageSegmenter.split("下载 [音频]($aud) 吧")
        assertEquals(3, segs.size)
        assertEquals(ResourceKind.AUDIO, (segs[1] as MessageSegment.Notice).kind)
        assertEquals(MessageSegment.Text("下载 "), segs[0])
        assertEquals(MessageSegment.Text(" 吧"), segs[2])
    }

    @Test
    fun audioLinkLeavesNoRawUrlOrLinkSyntaxInTextSegments() {
        val segs = MessageSegmenter.split("听 [点这里]($aud)")
        assertEquals(2, segs.size)
        val notice = segs[1] as MessageSegment.Notice
        assertEquals(ResourceKind.AUDIO, notice.kind)
        assertEquals(aud, notice.url)
        val texts = segs.filterIsInstance<MessageSegment.Text>().map { it.markdown }
        assertTrue("不得保留指向裸媒体 URL 的链接: $texts", texts.none { it.contains("/api/res/") })
        assertTrue("不得残留链接语法: $texts", texts.none { it.contains("](") })
    }

    @Test
    fun otherLinkLeavesNoRawUrlOrLinkSyntaxInTextSegments() {
        val segs = MessageSegmenter.split("下 [附件]($other)")
        assertEquals(2, segs.size)
        val notice = segs[1] as MessageSegment.Notice
        assertEquals(ResourceKind.OTHER, notice.kind)
        assertEquals(other, notice.url)
        val texts = segs.filterIsInstance<MessageSegment.Text>().map { it.markdown }
        assertTrue("不得保留指向裸媒体 URL 的链接: $texts", texts.none { it.contains("/api/res/") })
        assertTrue("不得残留链接语法: $texts", texts.none { it.contains("](") })
    }

    // ---------- 规则 6:[文案](资源URL) image kind 保持链接 ----------

    @Test
    fun imageKindLinkStaysText() {
        val segs = MessageSegmenter.split("[看图]($img)")
        assertEquals(1, segs.size)
        assertEquals(MessageSegment.Text("[看图]($img)"), segs[0])
    }

    // ---------- 规则 7:非资源图片/链接留 Text,不成段 ----------

    @Test
    fun nonResourceImageStaysInTextSegment() {
        val src = "![](https://other/x.png)"
        val segs = MessageSegmenter.split(src)
        assertEquals(1, segs.size)
        assertEquals(MessageSegment.Text(src), segs[0])
        assertTrue("非资源图片不得产出 Image 段: $segs", segs.none { it is MessageSegment.Image })
    }

    @Test
    fun nonResourceLinkStaysInTextSegment() {
        val src = "[x](https://other/x.png)"
        val segs = MessageSegmenter.split(src)
        assertEquals(1, segs.size)
        assertEquals(MessageSegment.Text(src), segs[0])
    }

    // ---------- 规则 8:Text 段 autolink + 空段丢弃 ----------

    @Test
    fun bareNonResourceUrlGetsAutolinkedInsideTextSegment() {
        val segs = MessageSegmenter.split("见 https://e.com/a 与 $img 完")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("见 <https://e.com/a> 与 "), segs[0])
        assertEquals(MessageSegment.Text(" 完"), segs[2])
    }

    @Test
    fun emptyTextSegmentsAreDropped() {
        assertEquals(1, MessageSegmenter.split(img).size)
        val two = MessageSegmenter.split("$img$aud")
        assertEquals(2, two.size)
        assertTrue(two[0] is MessageSegment.Image)
        assertTrue(two[1] is MessageSegment.Notice)
    }

    /** 相邻文本(含夹在中间的代码区)必须合并成一个 Text 段。 */
    @Test
    fun textAroundCodeMergesIntoSingleSegment() {
        val segs = MessageSegmenter.split("前 \u0060code\u0060 后 $img 完")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("前 \u0060code\u0060 后 "), segs[0])
        assertEquals(MessageSegment.Text(" 完"), segs[2])
    }

    // ---------- 性能:密集 '[' 不得回溯 O(n²)(Wave 2 Batch 3)----------

    /**
     * 60 KB 密集 `[` + 远处 `](x)`:旧正则实现每个 `[` 都把 `[^\]]*` 扫到远处 `]`
     * (本机实测 60 KB ≈ 7.5s);线性扫描必须在 100ms 内完成且结果正确(非资源 URL 不成段)。
     */
    @Test
    fun denseBracketsScanLinearlyWithin100Ms() {
        val input = "[".repeat(60_000) + "](x)"
        val start = System.nanoTime()
        val segs = MessageSegmenter.split(input)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("密集 '[' 扫描必须在 100ms 内完成,实际 ${elapsedMs}ms", elapsedMs < 100)
        assertEquals(1, segs.size)
        assertEquals(MessageSegment.Text(input), segs[0])
    }

    /**
     * 密集 `[` 紧跟资源链接:`[^\]]*` 取第一个 `]`,故**第一个** `[` 即构成链接
     * (文案为其余 `[`),整串吃成一个 Notice —— 与旧正则实现逐字一致。
     */
    @Test
    fun denseBracketsBeforeResourceLinkStillSegmentsCorrectly() {
        val segs = MessageSegmenter.split("[".repeat(5) + "]($aud)")
        assertEquals(1, segs.size)
        val notice = segs[0] as MessageSegment.Notice
        assertEquals(ResourceKind.AUDIO, notice.kind)
        assertEquals(aud, notice.url)
    }
}
