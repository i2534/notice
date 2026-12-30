package com.notice.android.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.MessageSegmenter
import com.notice.android.ui.markdown.PreviewText

/**
 * 会话详情气泡适配器(spec §3/§4「最新在下 + 会话式气泡」):
 *
 * - 每条消息一个气泡(item_bubble.xml):收到(左对齐,灰泡 `bubbleThem`)/ 本机(右对齐,蓝泡 `bubbleMe`),圆角 14dp + 1dp 描边;
 * - 气泡 maxWidth = 88% 屏宽(设计稿 `.msg{max-width:88%}`),本机/收到对齐由 gravity 控制;
 * - badge:收到标"系统"(灰底小圆角),本机标"已发送"(绿底白字圆角 8dp `bg_badge_self`);
 * - 按 [NoticeMessageEntity.isOutgoing] 切换气泡 gravity(START/END)与背景色;
 * - 点气泡 → [onItemClick](宿主 → 消息详情页置读,同 [MessageAdapter] 形态);
 * - 顺序由宿主喂入(会话详情在 submit 前已 reverse 为最新在下),本 adapter 原样展示。
 *
 * ## 多选接线(Task 9,spec §6.2;与 [MessageAdapter] 同构)
 * - 长按气泡 / 正文 ⇒ [onSelectionEnter](宿主进入多选并选中该条);
 * - 多选态点气泡 ⇒ [onSelectionToggle];非多选态仍 [onItemClick](打开详情);
 * - [onDeleteSelected] 由宿主(会话详情 view)注入,工具条点「删除」时经此回调;
 * - [selection] 整体替换(setter 里 notifyDataSetChanged);
 * - **勾选态有视觉标记**(修复 I-1):选中气泡行的 `itemView.isActivated = true` +
 *   `foreground` 叠加 [selectionRowOverlay](20% 主色),未选中行两者清空。
 *   载体是**行容器**(item_bubble 的根 FrameLayout),气泡自身的 `bubble` 底色不受影响。
 * 长按**同时**挂 itemView 与正文容器:正文子 View 只把长按转发到容器(Task 8),不会冒泡到 itemView。
 */
class ConversationAdapter(
    private val onItemClick: (NoticeMessageEntity) -> Unit,
) : ListAdapter<NoticeMessageEntity, ConversationAdapter.VH>(
    // Wave 2 Batch 3: ListAdapter + DiffUtil —— 同一性按 id、内容按实体相等;
    // [submit] 只做 submitList,不再 notifyDataSetChanged() 全表重绑。
    object : DiffUtil.ItemCallback<NoticeMessageEntity>() {
        override fun areItemsTheSame(oldItem: NoticeMessageEntity, newItem: NoticeMessageEntity): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: NoticeMessageEntity, newItem: NoticeMessageEntity): Boolean =
            oldItem == newItem
    },
) {

    /** 当前多选态(spec §6.2)。setter 只刷新选中集合变化的行(mode 翻转时全表重绑)。 */
    var selection: SelectionState = SelectionState()
        set(value) {
            val old = field
            field = value
            refreshSelection(old, value)
        }

    /** 多选态点气泡 ⇒ 宿主 toggle(id)。 */
    var onSelectionToggle: ((NoticeMessageEntity) -> Unit)? = null

    /** 长按气泡 ⇒ 宿主 enter(id)(进入多选并选中该条)。 */
    var onSelectionEnter: ((NoticeMessageEntity) -> Unit)? = null

    /** 删除选中(确认框与落库都在宿主;工具条点「删除」时经此回调)。 */
    var onDeleteSelected: (() -> Unit)? = null

    fun submit(list: List<NoticeMessageEntity>, onCommit: Runnable? = null) = submitList(list, onCommit)

    /** 选中集合变化 → 只重绑受影响行;mode 翻转(点击语义全变)→ 全表重绑。 */
    private fun refreshSelection(old: SelectionState, new: SelectionState) {
        if (old == new) return
        if (old.mode != new.mode) {
            notifyDataSetChanged()
            return
        }
        for (id in (old.selected - new.selected) + (new.selected - old.selected)) {
            val pos = currentList.indexOfFirst { it.id == id }
            if (pos >= 0) notifyItemChanged(pos)
        }
    }

    class VH(val root: View) : RecyclerView.ViewHolder(root)

    private var bubbleMeBg: GradientDrawable? = null
    private var bubbleThemBg: GradientDrawable? = null
    private var badgeThemBg: GradientDrawable? = null
    private var badgeMeBg: GradientDrawable? = null
    private var meFadeSpec: CollapseFadeSpec? = null
    private var themFadeSpec: CollapseFadeSpec? = null

    override fun onCreateViewHolder(p: ViewGroup, t: Int): VH =
        VH(LayoutInflater.from(p.context).inflate(R.layout.item_bubble, p, false))

    override fun onBindViewHolder(h: VH, i: Int) {
        val m = getItem(i)
        // Task 9 修复 I-1:勾选态落在**行容器**上。foreground 在 dispatchDraw 之后绘制、不参与测量,
        // 因此不会影响气泡的 wrap_content 宽度与 88% maxWidth;**不换 background**:
        // 气泡底色(蓝泡/灰泡)与 badge 底色各在子 View 上,换行容器 background 只会被它们盖住。
        // 列表复用 ⇒ 未选中分支必须显式清 null,否则旧勾选会跟着滚动的行"串味"。
        val picked = selection.selected.contains(m.id)
        h.itemView.isActivated = picked
        h.itemView.foreground = if (picked) selectionRowOverlay(h.itemView.context) else null
        // 气泡对齐:本机右(END)/收到左(START);背景:本机蓝泡 bubbleMe/收到灰泡 bubbleThem(圆角 14dp + 1dp 描边)。
        val bubble = h.itemView.findViewById<LinearLayout>(R.id.bubble)
        val lp = bubble.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (m.isOutgoing) Gravity.END else Gravity.START
        bubble.layoutParams = lp
        bubble.background = if (m.isOutgoing) meBg(h.itemView.context) else themBg(h.itemView.context)
        // title:收到消息有标题时显示(本机气泡靠右蓝泡已标识自身,不重复显示标题)。
        val title = h.itemView.findViewById<TextView>(R.id.bubbleTitle)
        title.text = m.title
        title.visibility = if (!m.isOutgoing && m.title.isNotBlank()) View.VISIBLE else View.GONE
        // maxWidth 88% 屏宽(设计稿 .msg{max-width:88%}):约束气泡内最宽元素
        // (body/标题)为 88% 屏宽 - 气泡水平 padding(12+12dp), 气泡整体即 ≤ 88% 屏宽。
        val maxBody = (h.itemView.context.resources.displayMetrics.widthPixels * 0.88f).toInt() -
            (24 * h.itemView.context.resources.displayMetrics.density).toInt()
        // A2-3-fix1:正文换成 MessageBodyView(LinearLayout)后没有 TextView 专有的 setMaxWidth / maxWidth,
        // 故容器自实现**在 AT_MOST/WRAP_CONTENT 下同语义**的宽度上限(MessageBodyView.setMaxWidth:
        // 只夹测量宽度、不改 LayoutParams;EXACTLY 分支的差异见其 onMeasure KDoc,生产不可达)。
        // 不能用固定 layoutParams.width —— item_bubble.xml 里 bubble/bubbleBody 都是 wrap_content,
        // 固定宽会让每条气泡都撑到最大宽,而设计稿 .msg{max-width:88%} 是**上限**。
        // body 是气泡内最宽元素,夹住它气泡宽度就 ≤ 88% 屏宽;标题仍由其自身的 setMaxWidth 约束。
        val body = h.itemView.findViewById<MessageBodyView>(R.id.bubbleBody)
        body.setMaxWidth(maxBody)
        title.setMaxWidth(maxBody)
        // G12 badge(对齐 mockup .msg .mt .b, 圆角 6dp): 本机 = bubbleMeBorder 底 + colorPrimary 字;
        // 收到 = codebg 底 + textSecondary 字。(此前本机误用 bg_badge_self 绿底白字)
        val badge = h.itemView.findViewById<TextView>(R.id.bubbleBadge)
        if (m.isOutgoing) {
            badge.text = "已发送"
            badge.background = meBadgeBg(h.itemView.context)
            badge.setTextColor(ContextCompat.getColor(h.itemView.context, R.color.colorPrimary))
        } else {
            badge.text = "系统"
            badge.background = themBadgeBg(h.itemView.context)
            badge.setTextColor(ContextCompat.getColor(h.itemView.context, R.color.textSecondary))
        }
        badge.visibility = View.VISIBLE
        // A1(2026-10-22):正文先截到预览长度(2000)**再**归一化/切段 —— 240 KB 正文的
        // Markwon 解析开销按全文结算,列表滚动会卡;折叠判据仍用**原文**(见下方 shouldCollapse)。
        // 顺序不可交换:normalize 的 HTML/裸 URL 变换是渲染契约,必须在截断之后仍执行
        // (PreviewText.markdown 的 KDoc 与 PreviewWiringTest#markdownPreviewTruncatesBeforeNormalizing 守这条)。
        // A2-3:先切段再绑容器(容器每次 bind 先 removeAllViews,列表复用安全)。
        body.bind(MessageSegmenter.split(PreviewText.markdown(m.content))) { notice ->
            // 音频/文件段点击:优先 ACTION_VIEW 打开,无可用应用时 Toast 提示(不再只写日志)。
            ResourceOpenHelper.open(h.itemView.context, notice)
        }
        // F20:正文被 LinkMovementMethod 变成 clickable,会吞掉气泡点击 ⇒ 转发到条目点击。
        // 容器内部的文本段也会转发到容器的 OnClickListener(见 MessageBodyView 类注释);
        // MessageItemView 同款处理,两处必须一致,否则折叠/点击语义分叉。
        body.setOnClickListener { h.itemView.performClick() }
        // Task 9:长按进多选。正文容器必须单独挂 —— 正文子 View 只转发到容器(Task 8);
        // 同一个监听挂两处,落在气泡任意位置(正文/图片/空白)的长按都能进多选。
        val longPress = View.OnLongClickListener {
            // 长按进多选:一次触觉确认(与 MessageAdapter 同款,可选反馈、无副作用)。
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onSelectionEnter?.invoke(m)
            true
        }
        h.itemView.setOnLongClickListener(longPress)
        body.setOnLongClickListener(longPress)
        // 折叠:R2(2026-09-25)起由容器按正文形态分两路 —— 单一文本段走该 TextView 的 maxLines
        // (行盒边界截断);多段退回夹高度(**未修**)。与 MessageItemView 行为一致(见
        // MessageBodyView.applyCollapse)。不折叠分支用 0;点气泡进详情页看全文。
        val collapsed = shouldCollapse(m.content)
        body.setCollapseToLines(if (collapsed) COLLAPSE_LINES else 0)
        // R1(2026-09-26):折叠提示走 CollapseFade 的**同一份契约**;载体是正文自己的 foreground ——
        // 气泡里**不得新增整宽子 View**(本约束由 CollapseFadeTest 的结构断言守);实测口径见
        // CollapseFade.applyToBody 的 KDoc:vertical LinearLayout 仅当**直接子全为 match_parent** 时
        // 才撑满可用整宽,存在 wrap_content 兄弟时单个整宽子只会被反向拉伸到内容宽、气泡宽度不变。
        // 末端色取**本气泡自己的底色**(蓝泡/灰泡两色,写死一侧会在蓝泡上变成灰带)。
        CollapseFade.applyToBody(body, collapsed, bubbleFadeSpec(h.itemView.context, m.isOutgoing))
        h.itemView.findViewById<TextView>(R.id.bubbleMeta).text = formatTime(m.timestamp)
        // Task 9:多选态点气泡 = 切换勾选;非多选态保持既有"打开详情"语义。
        h.itemView.setOnClickListener {
            if (selection.mode) onSelectionToggle?.invoke(m) else onItemClick(m)
        }
    }


    private fun meBg(ctx: Context): GradientDrawable =
        bubbleMeBg ?: bubbleBg(ctx, R.color.bubbleMe, R.color.bubbleMeBorder).also { bubbleMeBg = it }

    private fun themBg(ctx: Context): GradientDrawable =
        bubbleThemBg ?: bubbleBg(ctx, R.color.bubbleThem, R.color.bubbleThemBorder).also { bubbleThemBg = it }

    /** 折叠遮罩规格:按侧缓存(与 bubbleMeBg/bubbleThemBg 同款),避免每次 bind 重查资源。 */
    private fun bubbleFadeSpec(ctx: Context, isOutgoing: Boolean): CollapseFadeSpec {
        val cachedSpec = if (isOutgoing) meFadeSpec else themFadeSpec
        if (cachedSpec != null) return cachedSpec
        val built = CollapseFade.spec(ctx, bubbleFadeEndColorRes(isOutgoing))
        if (isOutgoing) meFadeSpec = built else themFadeSpec = built
        return built
    }

    /** 收到气泡的"系统"badge 底: codebg 底圆角 6dp(设计稿 .msg .mt .b, 深色自动覆盖)。 */
    private fun themBadgeBg(ctx: Context): GradientDrawable =
        badgeThemBg ?: GradientDrawable().apply {
            cornerRadius = 6 * ctx.resources.displayMetrics.density
            setColor(ContextCompat.getColor(ctx, R.color.colorCodebg))
        }.also { badgeThemBg = it }

    /** 本机气泡的"已发送"badge 底: bubbleMeBorder 底圆角 6dp(设计稿 .msg.me .mt .b)。 */
    private fun meBadgeBg(ctx: Context): GradientDrawable =
        badgeMeBg ?: GradientDrawable().apply {
            cornerRadius = 6 * ctx.resources.displayMetrics.density
            setColor(ContextCompat.getColor(ctx, R.color.bubbleMeBorder))
        }.also { badgeMeBg = it }

    private fun bubbleBg(ctx: Context, colorRes: Int, borderRes: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 14 * ctx.resources.displayMetrics.density
        setColor(ContextCompat.getColor(ctx, colorRes))
        setStroke((1 * ctx.resources.displayMetrics.density).toInt(), ContextCompat.getColor(ctx, borderRes))
    }

    /** G12: 相对时间(对齐设计稿 .mmeta)。 */
    private fun formatTime(ts: Long): String = RelativeTime.format(ts)

}
