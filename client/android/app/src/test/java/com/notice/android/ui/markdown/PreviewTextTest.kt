package com.notice.android.ui.markdown

import com.notice.android.ui.Markdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PreviewText] 的截断契约(纯 JVM,不碰任何 Android API)。
 *
 * ## 为什么有这一层
 *
 * 240 KB 正文的 Markdown 会被整篇交给 Markwon,会话摘要也会对整篇跑 11 个正则 ⇒
 * 列表滚动/摘要卡顿。列表与摘要只需要"前几百字 + 省略号",故在**渲染之前**先截断。
 * 本类只守纯函数语义,接线(MessageBodyView / 适配器)属 Task 7。
 *
 * ## 五条必须守住的用例(brief Step 1)
 *
 * 1. 短文本两函数原样,且 markdown 结果 == [Markdown.normalize](原文)(契约 I2:
 *    markdown() 必须仍走 normalize,否则丢 HTML/autolink 行为);
 * 2. 超长 ⇒ 结果长度 <= limit + 1、以「…」结尾;
 * 3. 切点回退到最后一个换行(回退后过短则保留硬切);
 * 4. 不切断 UTF-16 代理对;
 * 5. 未闭合 ``` 围栏在截断后被剥掉。
 *
 * ⑥/⑦ 是裁定里"行内 ` 与 ** 同理"的补充守卫(与本任务同一算法,不额外扩范围)。
 */
class PreviewTextTest {

    // ---------- ① 短文本原样 ----------

    @Test
    fun shortContentPassesThroughUnchanged() {
        // 含 HTML 与裸 URL:normalize 会把 <b> 变 **、裸 URL 变 autolink,故只断言
        // "markdown == normalize(原文)"(而不是等于原文),这才是 I2 的契约。
        val short = "**加粗** 与 <b>HTML</b> 与 https://example.com/a 结尾"
        assertEquals(Markdown.normalize(short), PreviewText.markdown(short))
        // plain 不归一化(摘要侧要的是"原文截断"),短文本必须逐字不变。
        assertEquals(short, PreviewText.plain(short))
    }

    @Test
    fun exactlyAtLimitIsNotTruncated() {
        // 边界:长度 == limit ⇒ 原样(不补「…」)。
        val exact = "a".repeat(PreviewText.PLAIN_LIMIT)
        assertEquals(exact, PreviewText.plain(exact))
        assertEquals(exact, PreviewText.truncate(exact, PreviewText.PLAIN_LIMIT))
    }

    // ---------- ② 超长截断 + 「…」 ----------

    @Test
    fun overlongContentIsTruncatedAndEndsWithEllipsis() {
        val long = "正".repeat(PreviewText.MARKDOWN_LIMIT * 2)
        val md = PreviewText.markdown(long)
        assertTrue("markdown 结果过长: ${md.length}", md.length <= PreviewText.MARKDOWN_LIMIT + 1)
        assertTrue("markdown 结果未以省略号结尾", md.endsWith("…"))

        // plain 侧同理:limit 是 PLAIN_LIMIT(500),markdown 侧是 2000。
        val plain = PreviewText.plain("x".repeat(PreviewText.PLAIN_LIMIT * 2))
        assertTrue("plain 结果过长: ${plain.length}", plain.length <= PreviewText.PLAIN_LIMIT + 1)
        assertTrue("plain 结果未以省略号结尾", plain.endsWith("…"))
        // 截断确实丢掉了后半段(不是原样返回)。
        assertFalse(plain.contains("x".repeat(PreviewText.PLAIN_LIMIT + 1)))
    }

    // ---------- ③ 回退到最后一个换行 ----------

    @Test
    fun cutBacktracksToLastNewlineWhenItIsNotTooClose() {
        // 切点(200)之前 5 个字符是 B(无换行);再往前 50 个字符处恰好是换行。
        // 期望:断在换行处(拼出 150 个 A + 「…」),而不是把 200 个字符硬切。
        val content = "A".repeat(150) + "\n" + "B".repeat(100)
        val out = PreviewText.truncate(content, 200)
        assertEquals("A".repeat(150) + "…", out)
        assertFalse("不应保留换行之后的 B 段", out.contains("B"))
    }

    @Test
    fun cutFallsBackToHardCutWhenNewlineIsBeforeHalfTheLimit() {
        // 唯一的换行在 limit/2 之前(< 100)⇒ 为找换行会把内容砍掉一半以上,
        // 按裁定的阈值保留硬切(KDoc 里写明了这个取舍)。
        val content = "A".repeat(10) + "\n" + "B".repeat(300)
        val out = PreviewText.truncate(content, 200)
        assertEquals("A".repeat(10) + "\n" + "B".repeat(189) + "…", out)
        assertEquals(201, out.length)
    }

    // ---------- ④ 不切断代理对 ----------

    @Test
    fun wideCharacterIsNotSlicedIntoHalfASurrogatePair() {
        // U+1F600 是代理对,占两个 UTF-16 单元。放在 199 处 ⇒ 硬切点(200)正好落在
        // 高/低代理之间,必须回退一个单元。
        val emoji = "\uD83D\uDE00"
        val content = "A".repeat(199) + emoji + "B".repeat(100)
        val out = PreviewText.truncate(content, 200)
        assertEquals("A".repeat(199) + "…", out)
        assertFalse("结果末尾不应是落单的高代理", hasUnpairedSurrogate(out))
    }

    @Test
    fun highSurrogateExactlyAtCutPointBacksOff() {
        // 切开后若以高代理收尾,任何等长断言都应失败;这里再从"结构"上守一遍。
        val content = "A".repeat(5) + "\uD83D\uDE00" + "B".repeat(100)
        val out = PreviewText.truncate(content, 6)
        // 6 落在低代理之前(高代理在 5)⇒ 回退到 5。
        assertEquals("A".repeat(5) + "…", out)
        assertFalse(hasUnpairedSurrogate(out))
    }

    // ---------- ⑤ 未闭合围栏 ----------

    @Test
    fun unclosedFenceTailIsStripped() {
        // 围栏开在截断点之前、闭合在截断点之后 ⇒ 截断后 ``` 计数为奇数 ⇒
        // 从最后一个 ``` 起(含)截掉,不留一个空的开围栏。
        val content = "前文\n\u0060\u0060\u0060kotlin\n" + "x".repeat(PreviewText.MARKDOWN_LIMIT)
        val out = PreviewText.plain(content)
        assertEquals("前文…", out)
        assertFalse("结果不应残留围栏", out.contains("\u0060\u0060\u0060"))
    }

    @Test
    fun closedFenceBeforeCutPointIsKept() {
        // 偶数个围栏(完整代码块)不剥 —— 否则会把正文里的正常代码块吃掉。
        val content = "前\u0060\u0060\u0060\nx\n\u0060\u0060\u0060后\n" + "y".repeat(600)
        val out = PreviewText.truncate(content, 530)
        assertTrue("完整代码块应原样保留", out.contains("\u0060\u0060\u0060\nx\n\u0060\u0060\u0060"))
        assertTrue(out.endsWith("…"))
    }

    // ---------- ⑥ 行内 ` 与 ** 同理 ----------

    @Test
    fun unclosedInlineCodeAndBoldAreStripped() {
        val inlineCode = "a".repeat(100) + "\u0060code" + "b".repeat(1000)
        assertEquals("a".repeat(100) + "…", PreviewText.truncate(inlineCode, 200))

        val bold = "a".repeat(100) + "**bold" + "b".repeat(1000)
        assertEquals("a".repeat(100) + "…", PreviewText.truncate(bold, 200))
    }

    @Test
    fun pairedInlineMarkersAreKept() {
        val paired = "a".repeat(50) + "\u0060code\u0060" + "**b**" + "c".repeat(1000)
        val out = PreviewText.truncate(paired, 300)
        assertTrue("成对标记不应被剥", out.contains("\u0060code\u0060"))
        assertTrue("成对标记不应被剥", out.contains("**b**"))
    }

    private fun hasUnpairedSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
                i += 2
            } else if (Character.isLowSurrogate(c)) {
                return true
            } else {
                i++
            }
        }
        return false
    }
}
