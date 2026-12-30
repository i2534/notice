package com.notice.android.ui.markdown

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 超长正文渲染成本守卫(2026-10-17 立;2026-10-18 依代码评审 F1/F6 重修)。
 *
 * ## 为什么有这条用例
 *
 * 修复前 [BareUrlLinker.link] 对**每个字符位置**都做 `src.substring(i)`(O(n) 拷贝)+ 对整条尾巴跑正则;
 * [MessageSegmenter.bareResourceAt] 同样(仅按首字符 h/H// 剪枝,英文正文里 'h' 遍地都是)⇒ 整条管线 O(n²)。
 *
 * ## ⚠ fixture 形状必须**覆盖"不含资源 URL"**的长正文(评审 F1,2026-10-18)
 *
 * 旧实现的代价是 `Σ_i (i 到下一个资源命中的距离)`:正文里**每 ~90 字符就有一条 /api/res/ 命中**时,
 * 它会退化成近线性 —— 用这种 fixture 量出的"修复前"耗时(某次复刻实测 60 KB=619 ms)甚至低于预算,守卫会**假绿**。
 * 只有整段没有资源命中时旧代码才是真 O(n²)。故本类同时守两种形状:
 *  - **无资源 URL**(主力:旧实现最坏的形状)—— 评审独立实测旧 `link` 60 KB≈38.8 s、120 KB≈155.9 s;
 *  - **含资源 URL**(贴近真实带链接正文)—— 本仓**真实 pre-fix 代码**(`1502d1f^` worktree)跑同形管线
 *    60 KB=**24 343 ms**(RED,断言原文见提交说明)。
 *
 * ## 守的形态(每条都有"修复前必然超预算"的实测/评审数字)
 *
 * | 形态 | 修复前 | 修复 |
 * |---|---|---|
 * | 无资源 URL 长正文 | 60 KB≈38.8 s(评审) | [BareUrlLinker] 零拷贝游标(2026-10-17) |
 * | 含资源 URL 长正文 | 60 KB=24.3 s(本仓 RED) | 同上 |
 * | 重复 `<a`(标签剥离) | 60 KB=8.1 s / 120 KB=36.1 s(评审 F2) | [MarkdownNormalizer.stripTags] 按 '>' 切窗口 |
 * | 重复 `[`(未闭合链接) | 120 KB=5.0 s(评审 F3) | [MessageSegmenter] 终结符预判 |
 * | 重复 `![`(未闭合图片) | 120 KB=9.3 s(评审 F3) | 同上 |
 *
 * 预算留 **10~100 倍余量**(修复后实测个位数~几十 ms)⇒ 不是脆弱的计时断言。
 * 语义正确性由既有 BareUrlLinkerTest / MessageSegmenterTest / MarkdownNormalizerTest / ResourceUrlTest 守,本类只管成本。
 */
class LongContentRenderCostTest {

    /** 单位文本:中英混排 + 大量 'h' + 裸 URL + 换行,**不含** /api/res/ 资源命中。 */
    private val noResUnit =
        "这是一条很长的通知正文，包含中文说明与 English words like the theory of this thing，" +
            "以及 https://example.com/path 这样的链接。\n"

    /** 单位文本:在上一版基础上**再加一条资源 URL**(命中密集形状)。 */
    private val withResUnit = noResUnit +
        "资源 https://example.com/api/res/abcdefghijklmnopqrstuv/uvwxyz/ABCDEFGHIJKLMNOPQRSTUV.png 链接。\n"

    private fun rep(chars: Int, unit: String): String {
        val sb = StringBuilder(chars + unit.length)
        while (sb.length < chars) sb.append(unit)
        return sb.substring(0, chars)
    }

    /** 生产同形三步:normalize → link → split。 */
    private fun pipeline(src: String): Long {
        val t0 = System.nanoTime()
        MessageSegmenter.split(BareUrlLinker.link(MarkdownNormalizer.normalize(src)))
        return (System.nanoTime() - t0) / 1_000_000
    }

    /** 先预热一遍再计时(消除类加载/JIT 噪声)。 */
    private fun msOf(body: String, run: (String) -> Any?): Long {
        run(body)
        val t0 = System.nanoTime()
        run(body)
        return (System.nanoTime() - t0) / 1_000_000
    }

    @Test
    fun longContentPipelineStaysWithinBudget() {
        pipeline(rep(2_000, noResUnit)) // 全局预热

        val noRes60 = msOf(rep(60_000, noResUnit), ::pipeline)
        assertTrue("无资源 URL 60 KB 耗时 ${noRes60}ms,超出 1200ms(O(n²) 回归?)", noRes60 < 1_200)

        val noRes240 = msOf(rep(240_000, noResUnit), ::pipeline)
        assertTrue("无资源 URL 240 KB 耗时 ${noRes240}ms,超出 4800ms(O(n²) 回归?)", noRes240 < 4_800)
        // 相对口径(评审 F6):内容 4×,线性应约 4×(修复后实测 ~3×);二次实现约 16× ⇒
        // 挡得住"常数很小但仍是 O(n²)"的实现(绝对预算对它无效)。
        assertTrue(
            "4 倍内容耗时 ${noRes240}ms 相对 60 KB ${noRes60}ms 增长过快(疑似仍是 O(n²))",
            noRes240 < 6 * noRes60 + 200,
        )

        val withRes60 = msOf(rep(60_000, withResUnit), ::pipeline)
        assertTrue("含资源 URL 60 KB 耗时 ${withRes60}ms,超出 1200ms(O(n²) 回归?)", withRes60 < 1_200)
    }

    /** 评审 F2:标签剥离对"有 '<' 但其后没有 '>'"的长文本不得二次方。 */
    @Test
    fun tagStripStaysWithinBudgetOnUnclosedAngleBrackets() {
        val ms = msOf(rep(60_000, "<a")) { MarkdownNormalizer.normalize(it) }
        assertTrue("重复 <a 60 KB 的 normalize 耗时 ${ms}ms,超出 1200ms(标签剥离二次方回归?)", ms < 1_200)
    }

    /** 评审 F3:未闭合的 [ / ![ 不得让链接/图片匹配二次方。 */
    @Test
    fun unclosedBracketMatchingStaysWithinBudget() {
        val bracket = msOf(rep(120_000, "[待定")) { MessageSegmenter.split(MarkdownNormalizer.normalize(it)) }
        assertTrue("重复 [ 120 KB 的 split 耗时 ${bracket}ms,超出 1200ms", bracket < 1_200)

        val bang = msOf(rep(120_000, "![待定")) { MessageSegmenter.split(MarkdownNormalizer.normalize(it)) }
        assertTrue("重复 ![ 120 KB 的 split 耗时 ${bang}ms,超出 1200ms", bang < 1_200)
    }

    /**
     * 评审 F2 追补(2026-10-18 自测发现):只有**开标签**、没有闭合标签的长文本不得二次方。
     * 本机修复前实测 60 KB:重复 "<b>"=5126ms、"<i>"=5135ms、"<code>"=2487ms(惰性 (.*?) 每次都扫到串尾)。
     */
    @Test
    fun unclosedPairedTagsStayWithinBudget() {
        for (unit in listOf("<b>", "<i>", "<code>")) {
            val ms = msOf(rep(60_000, unit)) { MarkdownNormalizer.normalize(it) }
            assertTrue("重复 $unit 60 KB 的 normalize 耗时 ${ms}ms,超出 1200ms(闭合标签否证缺失?)", ms < 1_200)
        }
    }

    /** 非空跑守卫:长正文里的裸 URL 仍必须被包成 autolink(修复不得改变语义)。 */
    @Test
    fun bareUrlStillWrappedOnLongContent() {
        val out = BareUrlLinker.link(
            MarkdownNormalizer.normalize(rep(20_000, noResUnit) + "\n见 https://example.com/only-here"),
        )
        assertTrue("长正文里的裸 URL 未被包装", out.contains("<https://example.com/only-here>"))
    }
}
