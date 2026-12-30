package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PlainSummary 纯文本化单测(回归:会话列表摘要曾把 Markdown 标记原样显示)。 */
class PlainSummaryTest {

    @Test fun stripsBoldMarkers() {
        assertEquals("下周三 10:00 线上发布会。", plainSummary("下周三 **10:00** 线上发布会。"))
    }

    @Test fun stripsBoldInMiddleOfSentence() {
        assertEquals("这是一条内容很长的消息。", plainSummary("这是一条**内容很长**的消息。"))
    }

    @Test fun stripsInlineCode() {
        assertEquals("执行 git pull origin master", plainSummary("执行 `git pull origin master`"))
    }

    @Test fun keepsLinkTextAndDropsUrl() {
        assertEquals("超链接", plainSummary("[超链接](https://example.com)"))
    }

    @Test fun replacesImageWithPlaceholder() {
        assertEquals("图片", plainSummary("![截图](https://example.com/a.png)"))
    }

    @Test fun dropsHeadingQuoteAndListMarkers() {
        assertEquals("标题 引用 一 二", plainSummary("## 标题\n> 引用\n- 一\n1. 二"))
    }

    @Test fun collapsesFencedCodeBlock() {
        val got = plainSummary("前\n```kotlin\nval x = 1\n```\n后")
        assertEquals("前 后", got)
    }

    @Test fun collapsesWhitespaceAndNewlines() {
        assertEquals("第一段 第二段", plainSummary("第一段\n\n\n第二段"))
    }

    @Test fun truncatesLongTextWithEllipsis() {
        val got = plainSummary("あ".repeat(200), maxChars = 10)
        assertEquals(11, got.length)
        assertTrue(got.endsWith("…"))
    }

    /** 裸资源 URL(/api/res/<22>/<6>/<22>.<ext>)折成短词, 避免摘要行显示 60+ 字符签名 URL。 */
    @Test fun bareResourceUrlsCollapseToWords() {
        val id = "9kQm2XvT4pR7sLbN3wYd6A"
        val img = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        val aud = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a"
        assertEquals("看图 图片", plainSummary("看图 $img"))
        assertEquals("听 音频", plainSummary("听 $aud"))
    }

    /** 负向对照:三种 kind 各自的词 + 带 scheme 的整条 URL 也要整段折掉(不能只折 path 留 https://host)。 */
    @Test fun resourceUrlKindsAndSchemeAreAllCollapsed() {
        val id = "9kQm2XvT4pR7sLbN3wYd6A"
        val tail = "Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F"
        assertEquals("图片", plainSummary("/api/res/$id/$tail.png"))
        assertEquals("音频", plainSummary("/api/res/$id/$tail.mp3"))
        assertEquals("文件", plainSummary("/api/res/$id/$tail.bin"))
        assertEquals("看图 图片", plainSummary("看图 https://notice.example.com/api/res/$id/$tail.webp"))
    }

    /**
     * 裸资源 URL 的折叠必须**最先**执行:资源 id/exp/sig 是 base64url,可含 `_`,而下方强调标记正则
     * `\*\*|__|~~|\*|_` 会把 `_` 当标记剥掉 ⇒ 段长不再等于 22/6/22、资源正则匹配失败,整条签名 URL
     * 残留(既有用例的 id 全是 [A-Za-z0-9],盖不到这个顺序)。
     */
    @Test fun bareResourceUrlWithUnderscoresStillCollapses() {
        val id = "9kQm2XvT4pR7sLbN3wYd6_"
        val exp = "Bq8fR_"
        val sig = "5tYh8KpQ2mZx4VnB7cLd9_"   // 22 位,末尾是 base64url 的 `_`
        assertEquals("看图 图片", plainSummary("看图 /api/res/$id/$exp/$sig.png"))
    }

    @Test fun noMarkdownMarkerSurvives() {
        val got = plainSummary("**粗** _斜_ ~~删~~ `码` [链接](http://x) ![图](http://y)")
        for (m in listOf("**", "__", "~~", "`", "](", "*")) {
            assertFalse("残留标记: $m -> $got", got.contains(m))
        }
    }
}
