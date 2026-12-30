package com.notice.android.ui

import android.app.Application
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.notify.NotificationHelper
import com.notice.android.ui.list.MessageItemView
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.PreviewText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A1 三处长文截断**接线**的守卫(列表气泡 / 会话摘要 / 通知正文),外加 Task 6 评审提出的两条
 * 预览面边界(S1 顺序契约 / S2 阈值边界)。
 *
 * ## 为什么必须走真实绑定路径
 *
 * 纯函数 [PreviewText] 的语义已由 `PreviewTextTest` 钉住;本类守的是"调用点真的用了它"。
 * 若测试自己写 `MessageSegmenter.split(PreviewText.markdown(...))` 再喂容器,把接线改回
 * `Markdown.normalize(m.content)` 也照样绿 —— 那是假守卫。故 ① 必须 `MessageItemView.bind`
 * (范式见 `MessageRenderPointsTest`)与 `ConversationAdapter.onBindViewHolder`,断言**渲染后的文本**。
 *
 * ## 断言口径(裁定:不要用 `length <= 2001` 这种硬上界)
 *
 * `Markdown.normalize` 会把裸 URL 包成 `<url>`、`<b>`→`**`,长文经归一化后可能略超 limit+1。
 * 故:
 *  - 确定性相等:`text == PreviewText.markdown(原文)`;
 *  - 确实截断了:`text.length < 原文.length`;
 *  - 只有**不含 URL/HTML/换行**的纯文本 fixture 才额外断言 `text.length <= limit + 1`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PreviewWiringTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        // Markwon 单例按 uiMode 缓存;每条用例从干净状态起(同 MessageRenderPointsTest)。
        Markdown.resetForTest()
    }

    /** 240 KB 纯文本:不含 URL / HTML / 换行 ⇒ 归一化不引入任何增量,可逐字断言。 */
    private val huge = "正".repeat(240_000)

    /**
     * **摘要专用** 240 KB fixture(后段带标记串)。与 [huge] 的区别不止是标记:
     * 从第 100 字起是一个**行内代码段**,它的闭合反引号在 20 万字符之后。
     *
     * 为什么必须这么造(而不是"随便在尾部塞个标记"):纯文本下 `plainSummary(全文)` 与
     * `plainSummary(截断到 500)` 的输出**逐字相同**(它最后只留 120 字),任何纯尾标记都区分不出
     * "适配器传的是全文还是截断串"。这里靠截断点处的**未闭合反引号**把两条路径分开:
     * - 走 `preview.plain`(500 截断):未闭合 ⇒ `PreviewText.stripUnclosed` 从反引号处截掉 ⇒ 摘要 = 前 100 字;
     * - 直接对全文跑 `plainSummary`:反引号成对 ⇒ 行内代码被解开、其 20 万字填满前 120 字 ⇒ 摘要 = 前 120 字。
     * 两条路径**长度不同**,"把适配器改回 `plainSummary(s.content)`"才会真的转红。
     */
    private val hugeWithMarker: String =
        "正".repeat(100) + "`" + "正".repeat(199_000) + "尾部标记QWE" + "`" + "正".repeat(40_000)

    private fun message(content: String): NoticeMessageEntity =
        NoticeMessageEntity(
            id = "id-1",
            topic = "notice",
            title = "标题",
            content = content,
            timestamp = 1_700_000_000_000L,
        )

    /** 第 1 个文本子 View 的渲染文本(容器子视图按段生成,单一文本段时它就是第 0 个)。 */
    private fun firstText(body: MessageBodyView): String {
        assertTrue("bind 管线必须真的跑过:容器应至少有 1 个段", body.childCount > 0)
        return (body.getChildAt(0) as TextView).text.toString()
    }

    // ---- ① 列表气泡:真实绑定路径(MessageItemView)------------------------

    @Test
    fun listBubbleRendersTruncatedPreview() {
        val item = MessageItemView(ctx, null)
        item.bind(message(huge), showFade = false)

        val text = firstText(item.findViewById(R.id.itemMessageBody))
        assertEquals(
            "列表气泡正文必须 == PreviewText.markdown(原文)(接线:先截断、再归一化、再切段)",
            PreviewText.markdown(huge),
            text,
        )
        assertTrue("240 KB 正文必须被截断,实际长度 " + text.length, text.length < huge.length)
        // 纯文本 fixture:归一化无增量 ⇒ 上界就是 limit + 「…」。
        assertTrue(
            "纯文本预览长度应 <= limit+1,实际 " + text.length,
            text.length <= PreviewText.MARKDOWN_LIMIT + 1,
        )
    }

    // ---- ①b 会话气泡:同一套接线(ConversationAdapter)------------------

    @Test
    fun conversationBubbleRendersTruncatedPreview() {
        val adapter = ConversationAdapter {}
        val h = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.submit(listOf(message(huge)))
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(h, 0)

        val text = firstText(h.itemView.findViewById(R.id.bubbleBody))
        assertEquals(
            "会话气泡正文必须 == PreviewText.markdown(原文)(与列表气泡同一刻度)",
            PreviewText.markdown(huge),
            text,
        )
        assertTrue("240 KB 正文必须被截断,实际长度 " + text.length, text.length < huge.length)
        assertTrue(
            "纯文本预览长度应 <= limit+1,实际 " + text.length,
            text.length <= PreviewText.MARKDOWN_LIMIT + 1,
        )
    }

    // ---- ② 会话摘要:绑定真实 holder,读真实的 sessionSummary --------------

    /**
     * 摘要侧的口径(终审 F4:**真接线守卫**,照气泡那条的范式)= **先截到 500(纯文本),再做
     * plainSummary(120)**;断言的是 `R.id.sessionSummary` 的**实际文本**,不是接缝函数自己。
     *
     * 旧版只断言 `summaryOf(huge) == plainSummary(PreviewText.plain(huge))` —— 把
     * `SessionListAdapter` 改回 `plainSummary(s.content)` 仍然全绿(假守卫)。现在:
     * ① 绑定真实 holder、读真实 TextView;② fixture 的 [hugeWithMarker] 跨截断点带结构
     * ⇒ 传全文与传截断串的摘要**长度不同**,改回全量就跑红;③ 后段标记串不得出现(输入确实被截断)。
     */
    @Test
    fun sessionSummaryUsesTruncatedPreview() {
        val adapter = SessionListAdapter {}
        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.submit(
            listOf(
                SessionItem(
                    topic = "notice",
                    title = "标题",
                    content = hugeWithMarker,
                    timestamp = 1_700_000_000_000L,
                    hasUnread = false,
                )
            )
        )
        adapter.awaitCurrentListSize(1)
        adapter.onBindViewHolder(holder, 0)

        val text = holder.itemView.findViewById<TextView>(R.id.sessionSummary).text.toString()
        assertEquals(
            "会话摘要行的文本必须 == plainSummary(PreviewText.plain(原文))(适配器真的走了截断)",
            plainSummary(PreviewText.plain(hugeWithMarker)),
            text,
        )
        assertFalse(
            "后段标记串不得出现在摘要里(输入确实被截断),实际:" + text,
            text.contains("尾部标记QWE"),
        )
        assertTrue("摘要必须很短,实际长度 " + text.length, text.length <= PreviewText.PLAIN_LIMIT + 1)
        assertTrue("摘要不得包含 240 KB 的后半段", text.length < hugeWithMarker.length)
    }

    // ---- ③ 通知正文:抽出的具名接缝 [bodyPreview] + 第二处保留 200 ------

    @Test
    fun notificationBodyUsesTruncatedPreview() {
        assertEquals(
            "通知正文必须 == plainSummary(PreviewText.plain(原文))(默认 120)",
            plainSummary(PreviewText.plain(huge)),
            NotificationHelper.bodyPreview(huge),
        )

        // 真实通知出口:内容行走 bodyPreview,BigText 保留 200 限额(**不得**复用它,否则先被 120 吃掉)。
        val n = NotificationHelper.messageNotification(ctx, message(huge))
        assertEquals("单条消息通知 number 恒 1(不取全局未读)", 1, n.number)
        assertEquals(
            "通知内容行必须走 bodyPreview(120)",
            NotificationHelper.bodyPreview(huge),
            n.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString(),
        )
        val big = n.extras.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString() ?: ""
        val want200 = plainSummary(PreviewText.plain(huge), 200)
        assertEquals("BigText 必须是 200 限额那一版", want200, big)
        // plainSummary 的截断是 take(maxChars) 之后再补「…」⇒ 上界 = maxChars + 1(201),
        // 而 120 那一版是 121:用**下界**才能真正抓住"200 被 120 先吃掉"。
        assertTrue(
            "BigText 长度必须超过 120 版(证明 200 限额没被 bodyPreview 的 120 吃掉),实际 " + big.length,
            big.length > NotificationHelper.bodyPreview(huge).length,
        )
        assertTrue("BigText 上界应为 maxChars + 1,实际 " + big.length, big.length <= 201)
    }

    // ---- S1:顺序契约 —— 先截断再归一化 ---------------------------------

    /**
     * Task 6 评审 S1:`PreviewText.markdown` 的正确序是"先截断、再 normalize"。
     *
     * 反序(先 normalize 再截断)会把 `<b>AB</b>` 先变成 `**AB**`,再在 2000 处硬切到
     * `**AB*` ⇒ 剥未闭合 `**` 后剩 `x*1995 + "…"`(AB 被整段吃掉)。
     * 正确序则先切出 `x*1995 + "<b>AB"`,归一化把它解包成 `AB` ⇒ `x*1995 + "AB…"`。
     */
    @Test
    fun markdownPreviewTruncatesBeforeNormalizing() {
        val content = "x".repeat(1995) + "<b>AB</b>"
        assertEquals(
            "必须先截断再 normalize(反序会把 <b>AB</b> 变成 **AB** 再被切掉)",
            "x".repeat(1995) + "AB…",
            PreviewText.markdown(content),
        )
    }

    // ---- S2:阈值边界 —— 换行恰在 limit/2 时回退 ------------------------

    /**
     * Task 6 评审 S2:KDoc 第 3 条是"换行不过近才回退",判据 `newline >= limit / 2`。
     * 既有用例只覆盖了 150(远)与 10(近),这里钉**恰好等于**边界:100 >= 200/2 ⇒ 回退。
     */
    @Test
    fun newlineExactlyAtHalfTheLimitStillBacktracks() {
        val content = "A".repeat(100) + "\n" + "B".repeat(200)
        assertEquals(
            "换行位置恰为 limit/2 时必须回退到换行处(边界含等号)",
            "A".repeat(100) + "…",
            PreviewText.truncate(content, 200),
        )
    }
}
