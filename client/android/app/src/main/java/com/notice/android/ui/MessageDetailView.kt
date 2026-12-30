package com.notice.android.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.notice.android.R
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.MessageSegmenter

/**
 * 消息详情页 —— 原 MessageDetailFragment 迁移为**覆盖层 View**(U5-P2 第二步)。
 *
 * 迁移理由:返回顺序以前由「Fragment 返回栈」+「Activity 里手写的 if 顺序」两套机制拼成 ——
 * 消息详情压住会话详情时,返回键会先去隐藏**被盖住**的会话详情(屏幕无变化,要按两次)。
 * 现在本页与设置页/会话详情同为覆盖层,返回顺序统一由 [OverlayStack] 决定。
 *
 * 用 FrameLayout 承载:布局根是 match_parent 的 LinearLayout,直接作为子 View 挂载 ——
 * 既保留既有布局与全部 id(单测/Espresso 依赖),也不改动布局根结构。
 */
class MessageDetailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private var viewModel: NoticeViewModel? = null
    private var onBack: (() -> Unit)? = null
    private var onReply: ((String, String) -> Unit)? = null

    /**
     * Task 10:删除动作的注入接缝(默认走 `vm.deleteMessages`;与 [onReply] 同款设计)。
     * 单测用它记录"先 onBack 再删除"的调用顺序 —— 顺序是裁定的硬要求,只能观察**调用**而非副作用。
     */
    private var onDeleteMessages: ((List<String>) -> Unit)? = null

    /** 当前渲染的消息 id(删除按钮的目标;显示时更新,不随 vm 列表变化而失效)。 */
    private var shownId: String? = null

    /** Ruling P:上一次渲染的消息 id;id 变化时清空输入框,避免草稿跨消息误发。 */
    private var lastShownId: String? = null

    /** 当前渲染消息的 **Markdown 源文**(复制原文用;切换消息时随 show() 更新)。internal 供单测注入。 */
    internal var shownContent: String? = null

    init {
        LayoutInflater.from(context).inflate(R.layout.fragment_message_detail, this, true)
        // 2026-09-23:本页挂在 android.R.id.content 下,是已加 insets padding 的 R.id.root 的**兄弟**,
        // 不继承安全区 ⇒ 必须自己接线,否则返回条压进状态栏/刘海、回复栏压进导航栏/键盘。
        // 非 edge-to-edge 机型 inset 已被 DecorView 消费 ⇒ 收到 0,严格 no-op(与主界面/日志页同款)。
        WindowInsetPadding.padRoot(this)
        // 2026-10-19(复制):正文可长按选段;头部「复制」入口给两种口径(纯文本 / 原文)。
        findViewById<MessageBodyView>(R.id.detailMimeBody).textSelectable = true
        findViewById<TextView>(R.id.detailMimeCopy).setOnClickListener { anchor -> buildCopyMenu(anchor).show() }
        // Task 10(详情页删除):点「删除」先弹二次确认;确认后**先关本页、再删**(见 confirmDeleteCurrent)。
        findViewById<TextView>(R.id.detailMimeDelete).setOnClickListener { confirmDeleteCurrent() }
    }

    /** 注入依赖与返回动作(在 show 之前调用一次)。返回键**在这里**接线,不放在 show() 里 —— show() 在 vm 为 null 时会提前 return。 */
    fun bind(
        vm: NoticeViewModel?,
        onBack: () -> Unit,
        onReply: ((String, String) -> Unit)? = null,
        onDeleteMessages: ((List<String>) -> Unit)? = null,
    ) {
        this.viewModel = vm
        this.onBack = onBack
        this.onReply = onReply
        this.onDeleteMessages = onDeleteMessages
        findViewById<TextView>(R.id.detailMimeBack).setOnClickListener { onBack?.invoke() }
    }

    /** 渲染指定消息。同一实例可反复调用(切换消息)。 */
    fun show(id: String) {
        // 删除按钮的目标必须先记下来:show() 在 vm 为 null 时会提前 return,但「删哪条」与 vm 无关。
        shownId = id
        val vm = viewModel ?: return
        val m = vm.messages.value.firstOrNull { it.id == id }
        shownContent = m?.content   // 「复制原文」用存储的 Markdown 源文(不是渲染结果)

        // Ruling P:切换消息时清空输入框,避免草稿跨消息误发
        // (U7 的「草稿不丢」只针对「收起」,不针对「换消息」)。
        if (lastShownId != id) {
            findViewById<EditText>(R.id.detailMimeInput).setText("")
            lastShownId = id
        }

        findViewById<TextView>(R.id.detailMimeTitle).text = m?.title ?: "该消息已过期"
        // G10: 卡片顶部"主题 <topic>"badge(mockup .msg .mt .b)
        findViewById<TextView>(R.id.detailMimeTopic).text = m?.topic ?: ""

        val bodyTv = findViewById<MessageBodyView>(R.id.detailMimeBody)
        // A2-3:先切段再绑容器。
        bodyTv.bind(MessageSegmenter.split(Markdown.normalize(m?.content ?: ""))) { notice ->
            // 音频/文件段点击:优先 ACTION_VIEW 打开,无可用应用时 Toast 提示(不再只写日志)。
            ResourceOpenHelper.open(context, notice)
        }
        // 详情页不折叠。
        bodyTv.setCollapseToLines(0)
        // F20:容器内部文本段会把点击转发到容器 performClick;详情页没有"进详情"的语义,
        // 故不设监听者(等价于原空实现,点击不会穿透到下层)。
        // G10 + G12: meta 去掉重复 topic 前缀; 时间改用相对时间(对齐设计稿 .mmeta)
        // R10a(2026-09-25): 该行已上移到正文之前;文案构造统一走 messageSourceLine(见文件末尾)。
        findViewById<TextView>(R.id.detailMimeMeta).text = m?.let {
            messageSourceLine(it.client, it.timestamp)
        } ?: ""
        // 返回键已在 bind() 里接线(见上),此处不再重复设置。

        // ---- 回复栏对齐主界面: + 托盘 + 发送目标行(默认=该消息 topic) ----
        val attachTray = findViewById<LinearLayout>(R.id.detailMimeAttachTray)
        if (attachTray.childCount == 0) {     // 同一实例复用时只填充一次,避免重复 addView
            attachTray.addView(
                AttachTrayView(context),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val targetRow = findViewById<TextView>(R.id.detailMimeTargetRow)
        var target = m?.topic ?: "notice"
        targetRow.text = renderTargetRow(target)
        // 附件入口已隐藏(2026-09-15 决策,AGENTS.md §11):detailMimeAddBtn 置 gone、托盘恒收起
        // (attachTray 的 AttachTrayView 填充代码保留);恢复时把点击监听从这里加回。
        targetRow.setOnClickListener {
            SendToPicker.show(context, target, listOfNotNull(m?.topic, "notice", "notice/reply")) { tp ->
                target = tp
                targetRow.text = renderTargetRow(target)
            }
        }
        findViewById<View>(R.id.detailMimeSend).setOnClickListener {
            val input = findViewById<EditText>(R.id.detailMimeInput)
            val c = input.text.toString().trim()
            if (c.isNotEmpty() && m != null) {
                val reply = onReply
                if (reply != null) {
                    reply(target, c)
                    input.setText("")
                } else {
                    // I-B/U7:成功才清空(失败保留输入, 避免静默丢消息);本页发送栏**常驻**, 不参与收起。
                    vm.sendToWithFeedback(target, c) { r -> if (r.isSuccess) input.setText("") }
                }
            }
        }
    }

    /**
     * 头部「复制」菜单(两条目)。抽成函数便于单测直接断言条目(不必真的弹出 PopupMenu)。
     */
    internal fun buildCopyMenu(anchor: View? = null): PopupMenu {
        val menu = PopupMenu(context, anchor ?: findViewById(R.id.detailMimeCopy))
        menu.menu.add(MENU_GROUP, MENU_PLAIN, 0, DetailCopy.LABEL_PLAIN)
        menu.menu.add(MENU_GROUP, MENU_SOURCE, 1, DetailCopy.LABEL_SOURCE)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_PLAIN -> {
                    copyPlainText()
                    true
                }

                MENU_SOURCE -> {
                    copySourceText()
                    true
                }

                else -> false
            }
        }
        return menu
    }

    /**
     * 详情页「删除」的二次确认(Task 10,spec §6.2)。
     *
     * **顺序裁定:先关详情页、再发起删除** —— 反过来的话,列表项先在被我盖住的列表里消失,
     * 详情页却还停在原消息上,出现一段没有解释的空窗。删除本身走 `vm.deleteMessages`
     * (墓碑由仓库写,UI 不感知)。
     *
     * 文案唯一来源 = strings.xml 的 delete_confirm_title / delete_confirm_msg / action_delete /
     * action_cancel(与多选删除共用同一套,避免两个删除入口各写一遍而漂移)。
     */
    private fun confirmDeleteCurrent() {
        val id = shownId ?: return
        val vm = viewModel
        val injected = onDeleteMessages
        if (vm == null && injected == null) return
        AlertDialog.Builder(context)
            .setTitle(R.string.delete_confirm_title)
            .setMessage(R.string.delete_confirm_msg)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                onBack?.invoke()      // ① 先关详情页
                val ids = listOf(id)
                if (injected != null) injected(ids) else vm?.deleteMessages(ids)   // ② 再删
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** 复制纯文本 = 正文**渲染后**的可见文本(标记已被 Markdown 消化)。 */
    internal fun copyPlainText() {
        val text = DetailCopy.plainText(findViewById<MessageBodyView>(R.id.detailMimeBody).renderedText())
        if (text.isBlank()) {
            toast(NOTHING_TO_COPY)
            return
        }
        DetailCopy.writeClipboard(context, text, "消息正文")
        toast("已复制纯文本")
    }

    /** 复制原文 = 存储的 `content`(Markdown 源文,标记保留)。 */
    internal fun copySourceText() {
        val text = DetailCopy.sourceText(shownContent)
        if (text == null) {
            toast(NOTHING_TO_COPY)
            return
        }
        DetailCopy.writeClipboard(context, text, "消息原文")
        toast("已复制原文")
    }

    private fun toast(msg: String) =
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    /** 发送目标行 span 渲染(与 MainActivity/ConversationDetailView 一致):「发送到:」灰 + target 蓝加粗 + 「▾」灰。 */
    private fun renderTargetRow(tp: String): SpannableString {
        val secondary = ContextCompat.getColor(context, R.color.textSecondary)
        val primary = ContextCompat.getColor(context, R.color.colorPrimary)
        val label = "发送到: "
        val chev = " ▾"
        val s = SpannableString(label + tp + chev)
        var start = label.length
        s.setSpan(ForegroundColorSpan(secondary), 0, start, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(ForegroundColorSpan(primary), start, start + tp.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(StyleSpan(Typeface.BOLD), start, start + tp.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        start += tp.length
        s.setSpan(ForegroundColorSpan(secondary), start, s.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }

    companion object {
        /** 复制菜单条目 id / 分组(2026-10-19)。 */
        private const val MENU_GROUP = 0
        private const val MENU_PLAIN = 1
        private const val MENU_SOURCE = 2
        private const val NOTHING_TO_COPY = "无可复制内容"
    }
}

/**
 * 详情页「来源 · 相对时间」文案的**唯一构造点**(R10a/R10b,2026-09-25)。
 *
 * 为什么抽出来:原来这段拼接内联在 `show()` 里,而 `show()` 需要真实 NoticeViewModel
 * (其 StateFlow 派生属集成范围) ⇒ JVM 侧无法覆盖「client 为 null / 空白」这两条最容易出错的输入。
 * 抽成无 Android 依赖的纯函数后,`MessageDetailViewTest` 可直接钉住:
 *  - [client] 为 null 或**全空白** → 统一显示 `-`(补洞老记录没有该字段,见台账 §1.10 R10b);
 *  - 有值时逐字展示,不做任何改写。
 */
internal fun messageSourceLine(client: String?, timestampMs: Long): String {
    val shown = client?.takeIf { it.isNotBlank() } ?: "-"
    return "来源 " + shown + " · " + RelativeTime.format(timestampMs)
}
