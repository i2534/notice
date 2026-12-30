package com.notice.android.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.text.method.LinkMovementMethod
import android.widget.TextView
import com.notice.android.R
import androidx.test.core.app.ApplicationProvider
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.MessageSegment
import com.notice.android.ui.markdown.MessageSegmenter
import com.notice.android.ui.markdown.ResourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 详情页复制(2026-10-19,bounded):长按选择 + 复制全文两种口径(纯文本 / Markdown 源文)。
 *
 * 口径边界(写进注释,避免以后混用):
 * - **纯文本** = 正文**渲染后**的可见文本(标记已被 Markdown 消化,不带 `**`/`#`);
 * - **原文** = 存储的 `content`(Markdown 源文,标记**保留**)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailCopyTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    private fun bodyWith(md: String): MessageBodyView =
        MessageBodyView(ctx).apply { bind(MessageSegmenter.split(Markdown.normalize(md))) { } }

    @Test
    fun textSegmentsBecomeSelectableWhenEnabled() {
        val body = MessageBodyView(ctx).apply { textSelectable = true }
        body.bind(MessageSegmenter.split(Markdown.normalize("可选中的正文"))) { }
        val tv = (0 until body.childCount).map { body.getChildAt(it) }.filterIsInstance<TextView>().first()
        assertTrue("详情页正文必须能长按选段", tv.isTextSelectable)
    }

    @Test
    fun plainTextKeepsNoMarkdownMarkers() {
        val body = bodyWith("**粗体** 与 `code`")
        val plain = DetailCopy.plainText(body.renderedText())
        assertTrue("纯文本不得带 Markdown 标记,实际:" + plain, !plain.contains("**"))
        assertTrue("正文内容要保留,实际:" + plain, plain.contains("粗体"))
    }

    @Test
    fun sourceTextKeepsMarkdownMarkers() {
        val src = DetailCopy.sourceText("**粗体** 与 `code`")
        assertEquals("原文必须原样保留标记", "**粗体** 与 `code`", src)
    }

    @Test
    fun emptyContentIsNotCopyable() {
        assertNull(DetailCopy.sourceText("   "))
        assertTrue(DetailCopy.plainText("   ").isBlank())
    }

    @Test
    fun copyMenuOffersBothEntries() {
        val menu = MessageDetailView(ctx).buildCopyMenu()
        assertEquals(2, menu.menu.size())
        assertEquals(DetailCopy.LABEL_PLAIN, menu.menu.getItem(0).title.toString())
        assertEquals(DetailCopy.LABEL_SOURCE, menu.menu.getItem(1).title.toString())
    }

    /** 守卫:列表/会话详情的气泡**不得**被顺带打开选择(默认关),只有详情页开。 */
    @Test
    fun bubblesKeepSelectionOffByDefault() {
        val bubble = bodyWith("列表里的正文")
        val tv = (0 until bubble.childCount).map { bubble.getChildAt(it) }.filterIsInstance<TextView>().first()
        assertFalse("默认必须关(否则长按会与卡片点击打架)", tv.isTextSelectable)
    }

    /** 守卫:详情页(真实 MessageDetailView)**必须**自己打开正文选择(删掉 init 那行会失败)。 */
    @Test
    fun detailPageEnablesSelectionOnItsBody() {
        val view = MessageDetailView(ctx)
        val body = view.findViewById<MessageBodyView>(R.id.detailMimeBody)
        assertTrue("详情页 init 必须打开 textSelectable", body.textSelectable)
    }

    /** 守卫(评审阻断项):选中态下必须仍是 LinkMovementMethod,否则链接点不动。 */
    @Test
    fun selectableTextKeepsLinkMovementMethod() {
        val body = MessageBodyView(ctx).apply { textSelectable = true }
        body.bind(MessageSegmenter.split(Markdown.normalize("[链接](https://example.com)"))) { }
        val tv = (0 until body.childCount).map { body.getChildAt(it) }.filterIsInstance<TextView>().first()
        assertTrue("必须是 LinkMovementMethod,实际:" + tv.movementMethod, tv.movementMethod is LinkMovementMethod)
    }

    /** 守卫:纯文本只取文本段,音频/文件占位行不得混进剪贴板。 */
    @Test
    fun plainRenderedTextSkipsMediaPlaceholders() {
        val body = MessageBodyView(ctx)
        body.bind(
            listOf(
                MessageSegment.Text("听"),
                MessageSegment.Notice(ResourceKind.AUDIO, "https://example.com/a.m4a", null),
                MessageSegment.Text("完"),
            ),
        ) { }
        val plain = body.renderedText()
        assertEquals("只应有正文两段", "听\n\n完", plain)
        assertFalse("占位行不得进纯文本,实际:" + plain, plain.contains("音频"))
    }

    /** 守卫:菜单点「复制纯文本」→ 剪贴板拿到渲染文本(接线,不只是函数)。 */
    @Test
    fun menuClickCopiesPlainText() {
        val view = MessageDetailView(ctx)
        view.findViewById<MessageBodyView>(R.id.detailMimeBody)
            .bind(MessageSegmenter.split(Markdown.normalize("**粗** 正文"))) { }
        val menu = view.buildCopyMenu()
        menu.menu.performIdentifierAction(menu.menu.getItem(0).itemId, 0)
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val got = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
        assertTrue("剪贴板应是渲染文本,实际:" + got, got.contains("粗") && !got.contains("**"))
    }

    /** 守卫:菜单点「复制原文」→ 剪贴板拿到 shownContent 原文(接线)。 */
    @Test
    fun menuClickCopiesSourceText() {
        val view = MessageDetailView(ctx)
        view.shownContent = "**原** 文`code`"
        val menu = view.buildCopyMenu()
        menu.menu.performIdentifierAction(menu.menu.getItem(1).itemId, 0)
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("**原** 文`code`", cm.primaryClip?.getItemAt(0)?.text?.toString())
    }

    /** 守卫:空原文**不得**覆盖剪贴板(空值分支真的 return)。 */
    @Test
    fun blankSourceDoesNotTouchClipboard() {
        DetailCopy.writeClipboard(ctx, "哨兵", "t")
        val view = MessageDetailView(ctx)
        view.shownContent = "   "
        view.copySourceText()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("哨兵", cm.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun writeClipboardPutsTextOnSystemClipboard() {
        DetailCopy.writeClipboard(ctx, "拿到剪贴板了吗", "正文")
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("拿到剪贴板了吗", cm.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
