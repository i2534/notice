package com.notice.android.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class BareUrlLinkerTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"
    private val res = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"

    // brief 第 3 条断言引用了未定义的 `src`(plan/brief 缺陷,见 report)。
    // 这里补一个"围栏 + 行内代码混合"的代码区样本,让该断言可编译且仍检验"代码区原样照抄"。
    private val src = "用法:\n\u0060\u0060\u0060\ncurl https://example.com/c\n\u0060\u0060\u0060\n或 \u0060https://example.com/d\u0060"

    @Test
    fun wrapsBareUrlInAngleBrackets() {
        assertEquals("见 <https://example.com/a> 结尾", BareUrlLinker.link("见 https://example.com/a 结尾"))
        assertEquals("<http://h:9090/x>", BareUrlLinker.link("http://h:9090/x"))
    }

    @Test
    fun trimsTrailingPunctuationAndUnpairedBrackets() {
        assertEquals("结束 <https://example.com/a>。", BareUrlLinker.link("结束 https://example.com/a。"))
        assertEquals("(<https://example.com/a>)", BareUrlLinker.link("(https://example.com/a)"))
        assertEquals("见 <https://example.com/a>?", BareUrlLinker.link("见 https://example.com/a?"))
    }

    @Test
    fun neverTouchesCodeRegions() {
        val inline = "这是 \u0060https://example.com/a\u0060 结尾"
        val fenced = "前\n\u0060\u0060\u0060\nhttps://example.com/b\n\u0060\u0060\u0060\n后"
        assertEquals(inline, BareUrlLinker.link(inline))
        assertEquals(fenced, BareUrlLinker.link(fenced))
        assertEquals(src, BareUrlLinker.link(src))
    }

    @Test
    fun skipsExistingAutolinksAndLinkTargets() {
        assertEquals("<https://example.com/a>", BareUrlLinker.link("<https://example.com/a>"))
        assertEquals("[文案](https://example.com/a)", BareUrlLinker.link("[文案](https://example.com/a)"))
    }

    @Test
    fun skipsResourceUrls() {
        assertEquals("图 $res", BareUrlLinker.link("图 $res"))
        // 绝对形式(scheme+host)也必须被资源管线接管(spec §8/F17)。
        // 只断言相对形式时,删掉 hasResourceAt 分支不会让本用例变红 —— 负向对照无牙。
        assertEquals("图 https://h$res", BareUrlLinker.link("图 https://h$res"))
    }

    @Test
    fun doesNotBreakAngleBracketsInPlainText() {
        assertEquals("若 a < b 且 b > c 则", BareUrlLinker.link("若 a < b 且 b > c 则"))
    }

    @Test
    fun isIdempotent() {
        val once = BareUrlLinker.link("见 https://example.com/a 结尾")
        assertEquals(once, BareUrlLinker.link(once))
    }

    // --- fix round 1:三处边界 ---

    @Test
    fun wrapsBareUrlAfterUnpairedAngleBracket() {
        // 反例 A:没有配对 '>' 的孤立 '<' 后面仍有裸 URL,该 URL 必须仍被包(spec G8/F17)。
        assertEquals(
            "若 count < 10 见 <https://example.com/x>",
            BareUrlLinker.link("若 count < 10 见 https://example.com/x")
        )
    }

    @Test
    fun wrapsBareUrlWhenAngleBracketSpanHasWhitespace() {
        // 反例 B:有 '>' 但 '<' 与 '>' 之间含空白 => 不是 autolink/标签,不得整段跳过,其后的 URL 仍要包。
        assertEquals(
            "a < b 见 <https://example.com/x> > c",
            BareUrlLinker.link("a < b 见 https://example.com/x > c")
        )
    }

    @Test
    fun keepsPairedSquareAndCurlyBracketsInUrl() {
        // ']' / '}' 结尾的成对括号必须保留(旧实现用 last()-1 字符算术,只对 ')' 成立)。
        assertEquals("见 <https://example.com/arr[0]>", BareUrlLinker.link("见 https://example.com/arr[0]"))
        assertEquals("见 <https://example.com/map{a}>", BareUrlLinker.link("见 https://example.com/map{a}"))
    }

    @Test
    fun wrapsHttpSchemeOnlyBareUrl() {
        // 'http://'(7 字符)后只要还有字符就是 URL;旧阈值 url.length <= 8 漏掉了 8 字符的 http://x。
        assertEquals("<http://x>", BareUrlLinker.link("http://x"))
    }

    @Test
    fun isIdempotentOnBracketAndAngleEdgeCases() {
        // 新样本同样必须幂等:link(link(s)) == link(s)。
        val samples = listOf(
            "若 count < 10 见 https://example.com/x",
            "a < b 见 https://example.com/x > c",
            "见 https://example.com/arr[0]",
            "见 https://example.com/map{a}",
            "http://x",
        )
        for (s in samples) {
            val once = BareUrlLinker.link(s)
            assertEquals("not idempotent for: $s", once, BareUrlLinker.link(once))
        }
    }
}
