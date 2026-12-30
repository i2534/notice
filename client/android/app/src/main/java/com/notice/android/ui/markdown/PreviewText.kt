package com.notice.android.ui.markdown

import com.notice.android.ui.Markdown

/**
 * 长文预览截断(纯函数,不做任何渲染/IO)。
 *
 * ## 为什么需要它
 *
 * 通知正文最长可以到 240 KB。列表气泡与会话摘要只需要"开头几百字 + 省略号",但只要把整篇交给下游,
 * 代价就按全文结算:Markdown 会被整篇解析(Markwon 的解析/span 构建与字符数成正比),摘要还会对整篇
 * 跑 11 个正则 ⇒ 列表滚动与摘要卡片卡顿。故在**渲染之前**先截断到预览长度。
 * 本对象只负责"截",接线点(气泡/摘要)不在本任务。
 *
 * ## 两个入口,契约不同(不能合并)
 *
 * - [markdown] —— 列表/详情的 Markdown 正文。**截断发生在 [Markdown.normalize] 之前**,
 *   且截断后**仍然调用** normalize:HTML 标签、裸 URL 的 autolink 是渲染契约的一部分,
 *   跳过 normalize 会丢这些行为(属回归)。注意 limit 量的是**原始正文**,
 *   normalize 可能把 `<b>x</b>` 变成 `**x**`、把裸 URL 包成 `<url>` 而**略微变长**,
 *   所以入口长度是"≤ limit + 常数级归一化增量",不是精确上限。
 * - [plain] —— 会话摘要等纯文本场景,**不**走 normalize(摘要要的是原文截断,
 *   normalize 会把 HTML 源码变成 markdown 记号,反而更难读)。
 *
 * ## [truncate] 的算法与取舍
 *
 * 1. 长度 ≤ limit ⇒ 原样返回(不补省略号)。
 * 2. 硬切点取 limit,但**不切断 UTF-16 代理对**(emoji 等补充平面字符占两个 char,
 *    切在两半之间会渲染成"�")——落单高代理时回退一个 char。
 * 3. 回退到**最后一个换行**:断在段落边界比断在句子中间好看得多。
 *    **阈值取舍**:若回退到的换行位置 < limit / 2,说明为了找换行要把内容砍掉一半以上,
 *    预览会短得没有信息量 ⇒ 保留硬切。即"换行不过近才回退"。
 * 4. 剥掉**未闭合**的 Markdown 记号:三个反引号的围栏、行内反引号、`**` 加粗。
 *    判据 = 截断后该记号的出现次数为**奇数**(必然是最后一个没有配对);此时从**最后一个**
 *    出现处(含)截掉,因为未闭合的那一个就是"从这里开始、截断点之前还没结束"的段落。
 *    偶数 ⇒ 成对完整,原样保留(否则会把正文里正常的代码块/加粗吃掉)。
 *    注意判据只看计数 —— 截断点前的文本不认识"围栏内部不解析行内记号",这里刻意不做完整
 *    CommonMark 状态机(YAGNI:预览只需要"别露一个孤零零的标记")。
 * 5. 末尾空白(含第 3 步可能留下的断行残留)先 trimEnd,再补「…」:
 *    省略号永远在**截断 + 清理之后**加,不会出现"…前面空一行"的观感。
 *
 * limit 是 char 数(UTF-16 单元),与 TextView 的字符口径一致,不涉及字素簇/显示宽度。
 */
object PreviewText {

    /** 列表/详情 Markdown 正文的预览上限(原始正文的 char 数)。 */
    const val MARKDOWN_LIMIT = 2000

    /** 会话摘要等纯文本预览的上限(char 数)。 */
    const val PLAIN_LIMIT = 500

    private const val ELLIPSIS = "…"
    private const val FENCE = "\u0060\u0060\u0060"
    private const val INLINE_CODE = "\u0060"
    private const val BOLD = "**"

    /** Markdown 正文预览:先截断,再归一化(顺序不可交换,见类 KDoc)。 */
    fun markdown(content: String): String = Markdown.normalize(truncate(content, MARKDOWN_LIMIT))

    /** 纯文本预览:只截断,不归一化。 */
    fun plain(content: String): String = truncate(content, PLAIN_LIMIT)

    /** 截断算法本体,单独暴露给测试;语义见类 KDoc 的 5 步。 */
    internal fun truncate(content: String, limit: Int): String {
        if (content.length <= limit) return content

        var end = limit.coerceAtLeast(0)
        // ① 不切断代理对:切点前一个 char 若是高代理,说明配对的是切点后的低代理 ⇒ 回退。
        if (end > 0 && end < content.length && Character.isHighSurrogate(content[end - 1])) end--

        // ② 回退到最后一个换行(不含换行本身);过近则保留硬切(阈值见类 KDoc 第 3 条)。
        val newline = content.lastIndexOf('\n', end - 1)
        if (newline >= 0 && newline >= limit / 2) end = newline

        var out = content.substring(0, end)
        // ③ 剥未闭合记号:围栏 → 行内反引号 → 加粗(围栏先处理,避免它贡献的反引号被误算)。
        out = stripUnclosed(out, FENCE)
        out = stripUnclosed(out, INLINE_CODE)
        out = stripUnclosed(out, BOLD)
        // ④ 末尾空白不留到省略号之前,然后补「…」。
        return out.trimEnd() + ELLIPSIS
    }

    /**
     * 记号出现次数为奇数 ⇒ 从最后一个出现处(含)截掉;偶数 ⇒ 原样返回。
     * 只做一次线性扫描,不构造正则(正文已截断,但 2000 字符也要避免无谓分配)。
     */
    private fun stripUnclosed(src: String, marker: String): String {
        var count = 0
        var last = -1
        var at = src.indexOf(marker)
        while (at >= 0) {
            count++
            last = at
            at = src.indexOf(marker, at + marker.length)
        }
        return if (count % 2 == 1) src.substring(0, last) else src
    }
}
