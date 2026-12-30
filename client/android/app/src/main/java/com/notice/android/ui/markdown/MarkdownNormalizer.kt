package com.notice.android.ui.markdown

/**
 * 正文规范化(纯函数,只做文本变换):
 *  HTML → Markdown(代码区不动,br → hard break)。
 *
 * A2-0 契约修订:资源 URL 不再在这里折成 `![](...)` / 占位文本,也不再插"图片独占段落"。
 * 块级语义由切分器([MessageSegmenter])把正文切成 Text / Image / Notice 段、再由容器用真 View
 * 承载(A2-2);本对象只剩"文本变换"一件事。
 */
object MarkdownNormalizer {

    /** 代码区:围栏代码块(优先)或行内反引号。切分器复用同一个判断,不再各写一份。 */
    private val CODE_REGION = Regex("\u0060\u0060\u0060[\\s\\S]*?\u0060\u0060\u0060|\u0060[^\u0060]*\u0060")

    /**
     * CommonMark 的"真 autolink"形态,供通用去标签做负向前瞻(D1"既有 <...> 不动"):
     *  - 绝对 URI:scheme = [a-zA-Z][a-zA-Z0-9.+-]{1,31} 后紧跟 ':',到 '>' 前无空白/尖括号;
     *  - email:local@domain,同样整段到 '>' 无空白(防止回退 `[^>]*` 时把裸 email autolink 吞掉)。
     * 命中 => 原样保留;未命中 => 按"其余未知标签一律解包去标签"删除。
     */
    private const val AUTOLINK =
        "[a-zA-Z][a-zA-Z0-9.+-]{1,31}:[^\\s<>]*>|[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+>"

    // 2026-10-18(评审 F2 附带):下面 6 个正则原先**每次调用都重新编译**;提为常量(常量级收益,语义不变)。
    private val BR = Regex("(?is)<br\\s*/?>")
    private val BOLD = Regex("(?is)<(b|strong)>(.*?)</\\1>")
    private val ITALIC = Regex("(?is)<(i|em)>(.*?)</\\1>")
    private val CODE = Regex("(?is)<code>(.*?)</code>")
    private val ANCHOR = Regex("(?is)<a\\s+href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>")

    /** 其余标签解包(唯一豁免:真 autolink,见 [AUTOLINK])。 */
    private val TAG = Regex("(?is)<(?!$AUTOLINK)/?[a-z][a-z0-9-]*[^>]*>")

    /** 管线唯一入口:HTML → Markdown(分段处理,代码区不动,br → hard break)。 */
    fun normalize(src: String): String = htmlToMarkdown(src)

    /** 一段被切成原始内容或代码区的片段。所有 chunk 的 text 顺序拼接后与原 src 逐字相等。 */
    internal data class CodeRegion(val isCode: Boolean, val text: String)

    /**
     * 按代码区把 src 切成**有序**的 (isCode, chunk) 列表:逐块拼接后与 src 逐字相等。
     * 这是"什么算代码区"的唯一实现,[outsideCode] 与 [MessageSegmenter] 都基于它。
     */
    internal fun codeRegions(src: String): List<CodeRegion> {
        val out = ArrayList<CodeRegion>()
        var last = 0
        for (m in CODE_REGION.findAll(src)) {
            if (m.range.first > last) out += CodeRegion(false, src.substring(last, m.range.first))
            out += CodeRegion(true, m.value)
            last = m.range.last + 1
        }
        if (last < src.length) out += CodeRegion(false, src.substring(last))
        return out
    }

    /**
     * 只对代码区之外的片段做转换(代码区原样保留)。
     * 基于 [codeRegions]:空片段不会调用 transform,而 transform("") 恒为 ""(既有调用点均如此),
     * 故对外行为与旧的逐区间实现逐字一致。
     */
    internal inline fun outsideCode(src: String, transform: (String) -> String): String {
        val sb = StringBuilder(src.length)
        for (region in codeRegions(src)) {
            if (region.isCode) sb.append(region.text) else sb.append(transform(region.text))
        }
        return sb.toString()
    }

    fun htmlToMarkdown(src: String): String = outsideCode(src) { seg ->
        var s = seg
        s = BR.replace(s, "  \n")
        // 2026-10-18(评审 F2 追补):这四个"成对标签"的匹配**必须**有对应闭合标签,否则一段只有开标签的
        // 长文本会让惰性 (.*?) 每次都扫到串尾再失败 ⇒ O(n²)(本机实测 60 KB:重复 "<b>"=5126ms、
        // "<i>"=5135ms、"<code>"=2487ms;而"有闭合标签"的重复 "<a href=x>" 只有 6ms,因为首个匹配就吃掉整段)。
        // 先各做一次 indexOf 否证:没有闭合标签 ⇒ 该 replace 必然无命中,跳过**逐字等价**。
        if (s.indexOf("</b>") >= 0 || s.indexOf("</strong>") >= 0) s = BOLD.replace(s, "**$2**")
        if (s.indexOf("</i>") >= 0 || s.indexOf("</em>") >= 0) s = ITALIC.replace(s, "*$2*")
        if (s.indexOf("</code>") >= 0) s = CODE.replace(s, "\u0060$1\u0060")
        if (s.indexOf("</a>") >= 0) s = ANCHOR.replace(s, "[$2]($1)")
        stripTags(s)
    }

    /**
     * 其余标签解包(含 .img 装饰 div、Word/剪贴板 XML 的 <o:p> / <v:shape> / <m:oMath> 等命名空间前缀
     * 标签),唯一豁免是"真 autolink"(见 [AUTOLINK] 负向前瞻)。不能退回"标签名后必须空白或直接收尾":
     * <o:p> 这类标签名后紧跟 ':' 会被漏删(修复轮 1 的回归)。
     *
     * ## 2026-10-18(评审 F2):为什么按 '>' 切窗口
     *
     * [TAG] 以 '>' 收尾、且中间 [^>]* 不含 '>' ⇒ **一次匹配不可能跨过 '>'**:按 '>' 切出的窗口逐个 apply
     * 与整串 apply **逐字等价**。旧写法对「有 '<' 但其后没有 '>'」的文本(如 x<y、重复的 '<a')会在每个
     * 这样的 '<' 上把 [^>]* 扫到串尾再回溯 ⇒ O(n²)(评审实测重复 "<a":60KB=8.1s / 120KB=36.1s /
     * 240KB=149.4s,并用隔离正则证明是 [^>]* 而非 lookahead)。切窗口后每个窗口只被扫一遍 ⇒ 线性;
     * 整串没有任何 '>' 时直接原样返回(标签不可能成立)。
     */
    internal fun stripTags(s: String): String {
        if (s.indexOf('>') < 0) return s
        val sb = StringBuilder(s.length)
        var start = 0
        while (true) {
            val gt = s.indexOf('>', start)
            if (gt < 0) { sb.append(s, start, s.length); return sb.toString() }
            sb.append(TAG.replace(s.substring(start, gt + 1), ""))
            start = gt + 1
        }
    }
}
