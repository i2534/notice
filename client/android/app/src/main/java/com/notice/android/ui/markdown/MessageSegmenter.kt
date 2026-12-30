package com.notice.android.ui.markdown

/**
 * 把已归一化的正文切成 Text / Image / Notice 段(A2-1,纯函数,JVM 可直测)。
 *
 * 切分规则(逐条可测,顺序即优先级):
 *  1. 代码区内(围栏块 / 行内反引号)出现资源 URL 或图片语法 -> 原样留在 Text 段里,**不切**;
 *  2. ![](资源URL) -> 吃掉整个 ![](...),段的类型由 ref.kind 决定(IMAGE -> Image,AUDIO/OTHER -> Notice);
 *  3. 裸资源 URL(image kind) -> Image;前后文本各成 Text 段;
 *  4. 裸资源 URL(audio/other) -> Notice;前后文本各成 Text 段;
 *  5. [文案](资源URL) audio/other -> Notice,吃掉整个 [文案](...);
 *  6. [文案](资源URL) image kind -> 保留为 Text(仍是一个 Markdown 链接);
 *  7. 非资源图片 ![](https://other/x.png) -> **保留为 Text,不成段**(非资源链接同理);
 *  8. 每段 Text 应用 BareUrlLinker.link(幂等),空段丢弃(只丢长度 0 的 Text 段)。
 *
 * 代码区判断复用 [MarkdownNormalizer.codeRegions],不另写一份。
 */
object MessageSegmenter {

    /** 把**已归一化**的正文切成段;文本段内部已应用 BareUrlLinker。 */
    fun split(normalized: String): List<MessageSegment> {
        val out = ArrayList<MessageSegment>()
        val text = StringBuilder()
        // 规则 1:代码区整体并入相邻 Text,不扫描;非代码区逐块扫描。
        for (region in MarkdownNormalizer.codeRegions(normalized)) {
            if (region.isCode) text.append(region.text) else scan(region.text, out, text)
        }
        emitText(out, text)
        return out
    }

    /** 扫描一段非代码区文本:遇到资源就切段,否则累积进 text。 */
    private fun scan(chunk: String, out: MutableList<MessageSegment>, text: StringBuilder) {
        // 2026-10-17(修「消息内容过长时点开卡死」):裸资源判定改用零拷贝游标,不再 chunk.substring(i)
        // (旧实现每个候选位置都拷一份剩余全文 + 跑全尾正则 ⇒ O(n²);本函数按 h/H// 剪枝后仍会命中大量位置)。
        val resources = ResourceUrl.cursor(chunk)
        // Wave 2 Batch 3:消除 `[^\]]*` 正则在密集 '[' 上的 O(n²) 回溯。
        // 预计算每个位置**下一个** ']' 与 ')' 的下标(一次 O(n) 逆序扫描),主循环里每次
        // 候选匹配只做 O(1) 查表 + 一次 URL 子串提取,与旧 `![^\]]*]\(([^)]*)\)` /
        // `\[^\]]*]\(([^)]*)\)` 的语义**逐字等价**:文案取第一个 ']' 之前、URL 取紧随的
        // '(' 与第一个 ')' 之间;任一终结符缺失 / ']' 后不是 '(' 即不构成匹配,逐字符推进。
        // 密集 '[' + 远处 '](' 时每个 '[' 都只查表一次,不再扫到远处终结符 ⇒ 线性。
        val n = chunk.length
        val nextClose = IntArray(n + 1) { -1 }
        val nextParen = IntArray(n + 1) { -1 }
        var close = -1
        var paren = -1
        for (idx in n - 1 downTo 0) {
            if (chunk[idx] == ']') close = idx
            if (chunk[idx] == ')') paren = idx
            nextClose[idx] = close
            nextParen[idx] = paren
        }
        var i = 0
        while (i < n) {
            if (chunk.startsWith("![", i)) {
                val j = if (i + 2 <= n) nextClose[i + 2] else -1
                val p = if (j >= 0 && j + 1 < n && chunk[j + 1] == '(') nextParen[j + 2] else -1
                if (j >= 0 && p >= 0) {
                    val ref = resourceOf(chunk.substring(j + 2, p))
                    if (ref != null) { // 规则 2:吃掉整个 ![](...),类型由 kind 决定
                        emitText(out, text)
                        out += segmentOf(ref)
                        i = p + 1
                        continue
                    }
                    // 规则 7:非资源图片不消费,继续逐字符扫描(结果仍原样留在 Text)
                }
            }
            if (chunk[i] == '[') {
                val j = if (i + 1 <= n) nextClose[i + 1] else -1
                val p = if (j >= 0 && j + 1 < n && chunk[j + 1] == '(') nextParen[j + 2] else -1
                if (j >= 0 && p >= 0) {
                    val ref = resourceOf(chunk.substring(j + 2, p))
                    if (ref != null) {
                        // 规则 5/6:目标是资源时整条链接一起处理(只动 URL 会留下 ]( 残片)
                        if (ref.kind == ResourceKind.IMAGE) {
                            text.append(chunk, i, p + 1) // 规则 6:image kind 保持为一个 Markdown 链接
                        } else {
                            emitText(out, text)
                            out += MessageSegment.Notice(ref.kind, ref.raw, ref)
                        }
                        i = p + 1
                        continue
                    }
                    // 规则 7 的链接面:非资源链接不整体消费,继续逐字符扫描
                }
            }
            val bare = bareResourceAt(chunk, i, resources)
            if (bare != null) { // 规则 3/4:裸资源 URL
                emitText(out, text)
                out += segmentOf(bare)
                i += bare.raw.length
                continue
            }
            text.append(chunk[i])
            i++
        }
    }

    /**
     * 规则 8:空 Text 段丢弃;BareUrlLinker 幂等。
     *
     * ⚠ 2026-10-18(评审 F5):生产入口 [Markdown.normalize] 已经 link 过一次,这里是**第二次**遍历
     * (只剩常数级 ~2x,不再是 O(n²))。**不能直接删**:本函数的契约是"段内自行 link",而既有用例
     * (MessageSegmenterTest#bareNonResourceUrlGetsAutolinkedInsideTextSegment)直接对**未归一化**输入调
     * split ⇒ 删了会改语义并弄红它。真要省,应另加"已归一化"入口,而不是砍掉这个兜底。
     */
    private fun emitText(out: MutableList<MessageSegment>, text: StringBuilder) {
        if (text.isEmpty()) return
        out += MessageSegment.Text(BareUrlLinker.link(text.toString()))
        text.setLength(0)
    }

    /** 按 ref.kind 分派:IMAGE -> Image;AUDIO/OTHER -> Notice。规则 2/3/4 共用。 */
    private fun segmentOf(ref: ResourceRef): MessageSegment = when (ref.kind) {
        ResourceKind.IMAGE -> MessageSegment.Image(ref.raw, ref)
        ResourceKind.AUDIO, ResourceKind.OTHER -> MessageSegment.Notice(ref.kind, ref.raw, ref)
    }

    /**
     * 规则 2/5/6 的目标判定:![](url) / [文案](url) 里的 url 必须**整段**就是一条资源命中。
     * 带标题、含多余空白的形态不认(原样留 Text),避免把非资源目标误当资源。
     */
    private fun resourceOf(url: String): ResourceRef? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val ref = ResourceUrl.findAll(trimmed).firstOrNull() ?: return null
        return if (ref.raw == trimmed) ref else null
    }

    /**
     * 当前位置是否恰有一条**裸**资源命中。资源 raw 只可能以 h/H(http)或 /(相对路径)开头,
     * 先按首字符剪枝(英文正文里 'h' 极多,剪枝本身不足以救 O(n²),故同时改走零拷贝的就地匹配)。
     *
     * 语义与旧实现(findAll(chunk.substring(i)).first() 且要求 chunk.startsWith(raw, i))等价。
     */
    private fun bareResourceAt(chunk: String, i: Int, resources: ResourceUrl.Cursor): ResourceRef? {
        val c = chunk[i]
        if (c != 'h' && c != 'H' && c != '/') return null
        return resources.matchAt(i)
    }
}
