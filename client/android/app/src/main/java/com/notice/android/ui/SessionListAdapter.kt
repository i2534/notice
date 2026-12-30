package com.notice.android.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R
import com.notice.android.ui.markdown.PreviewText

/**
 * 会话列表适配器(Wave 2 Batch 3: ListAdapter + DiffUtil)。
 * [submit] 只做 `submitList`:按 topic 判同一性、按 [SessionItem] 全字段相等判内容变化,
 * 不再 `notifyDataSetChanged()` 全表重绑。
 */
class SessionListAdapter(
    private val onOpen: (SessionItem) -> Unit,
) : ListAdapter<SessionItem, SessionListAdapter.VH>(object : DiffUtil.ItemCallback<SessionItem>() {
    override fun areItemsTheSame(oldItem: SessionItem, newItem: SessionItem): Boolean =
        oldItem.topic == newItem.topic

    override fun areContentsTheSame(oldItem: SessionItem, newItem: SessionItem): Boolean =
        oldItem == newItem
}) {
    fun submit(list: List<SessionItem>, onCommit: Runnable? = null) = submitList(list, onCommit)
    class VH(v: View) : RecyclerView.ViewHolder(v)
    override fun onCreateViewHolder(p: ViewGroup, t: Int): VH = VH(LayoutInflater.from(p.context).inflate(R.layout.item_session, p, false))
    override fun onBindViewHolder(h: VH, i: Int) {
        val s = getItem(i)
        // 头像: topic 映射主题 emoji(mockup .conv .av 内 emoji; 方案A: 关键词段映射, 未命中兜底📢)
        h.itemView.findViewById<TextView>(R.id.sessionAvatar).text = topicEmoji(s.topic)
        h.itemView.findViewById<TextView>(R.id.sessionTopic).text = s.topic
        // 摘要行:先截到预览长度(500)再纯文本化(见 [summaryOf]);直接放 content 会把
        // **加粗** / `代码` 等标记原样显示(设计稿 .csum 是纯净文本)。
        h.itemView.findViewById<TextView>(R.id.sessionSummary).text = summaryOf(s.content)
        // 时间: 非 epoch, 相对时间 + 更早回退绝对时间
        h.itemView.findViewById<TextView>(R.id.sessionTime).text = formatTime(s.timestamp)
        // 未读数字角标: 显示该会话精确未读数(>99 显示 "99+"),无未读 GONE。
        // unreadCount 缺省(旧构造点只给 hasUnread)时按 1 兜底,保持布尔语义不回归。
        val badge = h.itemView.findViewById<TextView>(R.id.sessionUnread)
        val label = unreadBadgeLabel(s.unreadCount, s.hasUnread)
        if (label != null) {
            badge.visibility = View.VISIBLE
            badge.text = label
        } else {
            badge.visibility = View.GONE
        }
        h.itemView.setOnClickListener { onOpen(s) }
    }
    /** G12: 统一走 [RelativeTime](与列表卡片/气泡/消息详情同一口径, 设计稿为相对时间)。 */
    private fun formatTime(ts: Long): String = RelativeTime.format(ts)
}

/** 未读角标文案:无未读返回 null(隐藏);>99 显示 "99+";仅布尔未读(计数缺省)兜底 "1"。 */
internal fun unreadBadgeLabel(unreadCount: Int, hasUnread: Boolean = unreadCount > 0): String? {
    val count = if (unreadCount > 0) unreadCount else if (hasUnread) 1 else 0
    if (count <= 0) return null
    return if (count > 99) "99+" else count.toString()
}

/**
 * 会话摘要行的**唯一**文本口径(具名接缝,便于 JVM 单测断言等式):先截到预览长度再做纯文本化。
 *
 * **顺序**:[PreviewText.plain] 在前 —— [plainSummary] 要对**整篇**跑 11 个正则,240 KB 正文在会话
 * 列表滚动时会明显卡顿;它内部最后只留 120 字,故先截到 500 再跑正则,常规内容与"对原文跑
 * plainSummary"一致。
 * **已知取舍**:若一条资源 URL / Markdown 链接恰好横跨 500 字截断点,截断会把它打断 ⇒ 该处不再折成
 * 「图片/音频/文件」或去链接文案,而是露出残片。这是"预览只取开头"的固有代价(与列表气泡的策略一致),
 * 不属回归;要保守可把截断放到纯文本化之后,但那就丢掉了本函数省掉的整篇正则开销。
 * 纯文本侧**不**走 normalize(摘要要原文截断;normalize 会把 HTML 源码变成 markdown 记号,更难读)。
 */
internal fun summaryOf(content: String): String = plainSummary(PreviewText.plain(content))
