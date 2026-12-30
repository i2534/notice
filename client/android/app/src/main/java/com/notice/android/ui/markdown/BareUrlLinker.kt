package com.notice.android.ui.markdown

/**
 * 把裸 URL 包成尖括号 autolink(CommonMark 原生,渲染后即 Markwon 的 LinkSpan),
 * 从而复用既有链接管线(linkColor / LinkMovementMethod),零新增依赖。
 *
 * 跳过:围栏代码块、行内代码、既有 `<...>`、既有链接目标 `](...)`、资源 URL(由资源管线接管)。
 * 幂等:包好之后再次进入会落到 `<` 分支而原样复制。
 */
object BareUrlLinker {

    private const val FENCE = "```"
    private const val TRAILING = ".,;:!?，。；！？、"
    private const val TRAILING_BRACKETS = ")]}"

    // 右括号 -> 左括号的显式配对表(取代 last()-1 字符算术:只对 ')' 成立,']'/ '}' 会算错)。
    private val BRACKET_PAIRS = mapOf(')' to '(', ']' to '[', '}' to '{')

    fun link(src: String): String {
        if (src.isEmpty()) return src
        val out = StringBuilder(src.length + 16)
        // 2026-10-17(修「消息内容过长时点开卡死」):资源判定改走**零拷贝游标 + 首字符剪枝**。
        // 旧实现对**每个字符位置**都 src.substring(i)(O(n) 拷贝)、再对整条尾巴跑一遍正则 ⇒ O(n²)
        // (实测 60 KB 正文的渲染准备 24.3 s、100 KB 单次 link ≈7.2 s、累计拷贝 4.7 GB 字符)。
        // 资源 raw 只可能以 h/H(https?://)或 /(相对路径)开头 ⇒ 先按首字符剪枝,再就地 matchAt(零拷贝)。
        val resources = ResourceUrl.cursor(src)
        var i = 0
        while (i < src.length) {
            i = when {
                src.startsWith(FENCE, i) -> copyThrough(out, src, i, FENCE, FENCE.length)
                src[i] == '\u0060' -> copyThrough(out, src, i, "\u0060", 1)
                src[i] == '<' && isAngleTagAt(src, i) -> copyThrough(out, src, i, ">", 1)
                src.startsWith("](", i) -> copyLinkTarget(out, src, i)
                else -> {
                    val ref = resourceAt(src, i, resources)
                    when {
                        ref != null -> copyResource(out, ref, i)
                        hasSchemeAt(src, i) -> copyBareUrl(out, src, i)
                        else -> { out.append(src[i]); i + 1 }
                    }
                }
            }
        }
        return out.toString()
    }

    /**
     * 只有当 '<' 与下一个 '>' 之间的内容不含空白时,才把它当作既有 autolink/标签整段跳过。
     * 否则(无 '>',或中间含空白,如 `a < b 见 https://x > c`)只把这一个 '<' 当普通字符,
     * 后续裸 URL 仍能被包装。
     */
    private fun isAngleTagAt(src: String, i: Int): Boolean {
        val end = src.indexOf('>', i + 1)
        if (end < 0) return false
        for (k in i + 1 until end) {
            if (src[k].isWhitespace()) return false
        }
        return true
    }

    private fun copyThrough(out: StringBuilder, src: String, from: Int, token: String, tokenLen: Int): Int {
        val end = src.indexOf(token, from + tokenLen)
        val stop = if (end < 0) src.length else end + tokenLen
        out.append(src, from, stop)
        return stop
    }

    private fun copyLinkTarget(out: StringBuilder, src: String, from: Int): Int {
        var depth = 0
        var j = from + 1
        while (j < src.length) {
            when (src[j]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) { j++; return copyRange(out, src, from, j) } }
            }
            j++
        }
        return copyRange(out, src, from, src.length)
    }

    private fun copyRange(out: StringBuilder, src: String, from: Int, to: Int): Int {
        out.append(src, from, to)
        return to
    }

    /**
     * 首字符剪枝后就地问一次:此处是否**恰好**是一条资源 URL。
     *
     * 语义与旧实现(findAll(tail).first() 且要求 tail.startsWith(m.raw))等价 ——
     * first() 若不在 i 处则 startsWith 为假;反之命中即起于 i。
     */
    private fun resourceAt(src: String, i: Int, resources: ResourceUrl.Cursor): ResourceRef? {
        val c = src[i]
        if (c != 'h' && c != 'H' && c != '/') return null
        return resources.matchAt(i)
    }

    private fun copyResource(out: StringBuilder, ref: ResourceRef, from: Int): Int {
        out.append(ref.raw)
        return from + ref.raw.length
    }

    private fun hasSchemeAt(src: String, i: Int): Boolean =
        src.startsWith("http://", i, ignoreCase = true) || src.startsWith("https://", i, ignoreCase = true)

    /** 当前位置 scheme 的实际长度(已知 hasSchemeAt 为真时调用),用于判定"后面再无内容"。 */
    private fun schemeLengthAt(src: String, i: Int): Int =
        if (src.startsWith("https://", i, ignoreCase = true)) 8 else 7

    private fun copyBareUrl(out: StringBuilder, src: String, from: Int): Int {
        var j = from
        while (j < src.length && !src[j].isWhitespace() && src[j] != '<' && src[j] != '>' && src[j] != '"') j++
        var url = src.substring(from, j)
        url = url.trimEnd { it in TRAILING }
        while (url.length > 1 && url.last() in TRAILING_BRACKETS &&
            url.count { it == url.last() } > url.count { it == BRACKET_PAIRS.getValue(url.last()) }
        ) url = url.dropLast(1)
        if (url.length <= schemeLengthAt(src, from)) { // 只有 scheme,不是 URL
            out.append(src, from, j)
            return j
        }
        out.append('<').append(url).append('>')
        return from + url.length
    }
}
