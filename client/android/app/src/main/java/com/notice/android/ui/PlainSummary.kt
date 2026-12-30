package com.notice.android.ui

import com.notice.android.ui.markdown.ResourceKind
import com.notice.android.ui.markdown.ResourceUrl

/**
 * 会话列表摘要行的**纯文本化**(设计稿 .conv .csum 是纯净摘要, 不应出现 Markdown 标记)。
 *
 * 为什么不用 Markdown.render:摘要只有一行、需要的是"去标记的文本"而不是带样式的 Span;
 * 且本函数是纯函数, 可被 JVM 单测直接覆盖(见 PlainSummaryTest)。
 *
 * 处理:裸资源 URL/图片/链接/围栏代码块/行内代码/标题/引用/列表标记/强调标记 -> 折叠空白 -> 超长截断。
 *
 * 裸资源 URL 必须**最先**折叠(先于下方所有 Markdown 标记正则):
 * 资源 id/exp/sig 是 base64url,可含 `_`;下面的强调标记正则 `\*\*|__|~~|\*|_` 会把 `_`
 * 当强调标记**剥掉** ⇒ 签名段长度不再等于 22/6/22,资源正则再也匹配不上,整条签名 URL 会留在摘要里。
 * 由 PlainSummaryTest#bareResourceUrlWithUnderscoresStillCollapses(含 `_` 的 id/exp/sig)看守这个顺序。
 */
fun plainSummary(src: String, maxChars: Int = 120): String {
    var s = src
    s = ResourceUrl.replaceAll(s) { ref ->
        when (ref.kind) {
            ResourceKind.IMAGE -> "图片"
            ResourceKind.AUDIO -> "音频"
            ResourceKind.OTHER -> "文件"
        }
    }
    s = s.replace(Regex("""!\[[^\]]*\]\([^)]*\)"""), "图片")
    s = s.replace(Regex("""\[([^\]]*)\]\([^)]*\)"""), "\$1")
    s = s.replace(Regex("""`{3}[\s\S]*?`{3}"""), " ")
    s = s.replace(Regex("""`([^`]*)`"""), "\$1")
    s = s.replace(Regex("""(?m)^\s{0,3}#{1,6}\s*"""), "")
    s = s.replace(Regex("""(?m)^\s{0,3}>\s?"""), "")
    s = s.replace(Regex("""(?m)^\s{0,3}[-*+]\s+"""), "")
    s = s.replace(Regex("""(?m)^\s{0,3}\d+\.\s+"""), "")
    s = s.replace(Regex("""\*\*|__|~~|\*|_"""), "")
    s = s.replace(Regex("""\s+"""), " ").trim()
    return if (s.length > maxChars) s.take(maxChars).trimEnd() + "…" else s
}
