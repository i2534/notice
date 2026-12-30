package com.notice.android.ui

import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.list.MessageItemView

/**
 * 主列表(单列表)适配器。
 *
 * ## 列表更新: ListAdapter + DiffUtil(Wave 2 Batch 3)
 * [submit] 只做 `submitList`:AsyncListDiffer 在后台线程算 diff,主线程按增删/移动/内容变化
 * 精准刷新,**不再 `notifyDataSetChanged()` 全表重绑**。同一性按 `id`,内容按实体相等
 * (含 isRead/isOutgoing/priority 等全部字段)。多选态变化只对选中集合的对称差行
 * `notifyItemChanged`,mode 翻转时点击语义全变才退回全表重绑(罕见路径)。
 *
 * ## 多选接线(Task 9,spec §6.2)
 * 适配器**不持有产品决策**,只把用户的意图报给宿主:
 * - 长按条目(或正文)⇒ [onSelectionEnter](宿主 `enter(id)`:进入多选并选中该条);
 * - 多选态点条目 ⇒ [onSelectionToggle](宿主 `toggle(id)`);非多选态仍 [onItemClick](打开详情);
 * - [onDeleteSelected] 是宿主注入的"删除选中"动作,由宿主的多选工具条经本属性触发
 *   (两条列表共用同一形态,见 [ConversationAdapter]);
 * - [selection] 由宿主整体替换(勾选态/监听随之重绑)。
 * - **勾选态有视觉标记**(修复 I-1):选中行的 `itemView.isActivated = true` + `foreground`
 *   叠加 [selectionRowOverlay](20% 主色);未选中行两者都清掉。破坏性删除前必须让用户看得见
 *   "要删的是哪几条" —— 只靠工具条的"已选 N 条"在列表滚动后无法定位。
 *
 * 长按监听必须**同时**挂在 itemView 与正文容器上:正文子 View 只把长按转发给 [MessageItemView.bodyView]
 * (Task 8),落在文字/图片上的长按不会冒泡到 itemView。
 */
class MessageAdapter(
    private val onItemClick: (NoticeMessageEntity) -> Unit,
) : ListAdapter<NoticeMessageEntity, MessageAdapter.VH>(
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

    /** 多选态点条目 ⇒ 宿主 toggle(id)。 */
    var onSelectionToggle: ((NoticeMessageEntity) -> Unit)? = null

    /** 长按条目 ⇒ 宿主 enter(id)(进入多选并选中该条)。 */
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

    class VH(val item: MessageItemView) : RecyclerView.ViewHolder(item)
    override fun onCreateViewHolder(p: ViewGroup, t: Int): VH = VH(MessageItemView(p.context, null))
    override fun onBindViewHolder(h: VH, i: Int) {
        val m = getItem(i)
        h.item.bind(m, shouldCollapse(m.content))
        // Task 9 修复 I-1:勾选态落在**行容器**上。isActivated 供无障碍/子 View 状态读取,
        // foreground 是可见的半透明覆盖;**不换 background**(卡片底色与未读竖条在 MessageItemView
        // 的内层 card 上,换外层 background 会把它盖住/冲突)。列表复用 ⇒ 两个分支都要写,不能只置 true。
        val picked = selection.selected.contains(m.id)
        h.item.isActivated = picked
        h.item.foreground = if (picked) selectionRowOverlay(h.item.context) else null
        h.item.setOnClickListener {
            if (selection.mode) onSelectionToggle?.invoke(m) else onItemClick(m)
        }
        // 同一个监听挂两处:条目任意位置 + 正文容器(子 View 已把长按转发到容器,Task 8)。
        val longPress = View.OnLongClickListener {
            // 长按进多选是"模式切换",给一次触觉确认(桌面/无障碍/测试环境无副作用,只是可选反馈)。
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onSelectionEnter?.invoke(m)
            true
        }
        h.item.setOnLongClickListener(longPress)
        h.item.bodyView.setOnLongClickListener(longPress)
    }
}
