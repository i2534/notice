package com.notice.android.ui.logs

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R

/**
 * 日志列表适配器:两个 viewType —— 日期头([LogListItem.DayHeader]) 与日志条目([LogListItem.Row])。
 * 条目 = 时间 | 级别单字母(按级别着色) | 「tag: 正文」;多行正文由 TextView 自行换行。
 */
class LogListAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<LogListItem> = emptyList()

    fun submit(newItems: List<LogListItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int =
        if (items[position] is LogListItem.DayHeader) TYPE_HEADER else TYPE_ROW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(inflater.inflate(R.layout.item_log_day, parent, false))
        } else {
            RowHolder(inflater.inflate(R.layout.item_log, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is LogListItem.DayHeader -> (holder as HeaderHolder).bind(item)
            is LogListItem.Row -> (holder as RowHolder).bind(item.entry)
        }
    }

    class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val label: TextView = view.findViewById(R.id.logDayHeader)
        fun bind(item: LogListItem.DayHeader) { label.text = item.label }
    }

    class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val time: TextView = view.findViewById(R.id.logTime)
        private val level: TextView = view.findViewById(R.id.logLevel)
        private val message: TextView = view.findViewById(R.id.logMessage)

        fun bind(entry: LogEntry) {
            time.text = entry.time
            level.text = entry.level?.toString() ?: ""
            level.setTextColor(ContextCompat.getColor(itemView.context, levelColor(entry.level)))
            message.text = if (entry.tag == null) entry.message else entry.tag + ": " + entry.message
        }

        /** 级别配色(values/colors.xml + values-night 覆盖):D 次要灰 / W 橙 / E 红 / 其它(I 与无级别) 绿。 */
        private fun levelColor(level: Char?): Int = when (level) {
            'D' -> R.color.logDebug
            'W' -> R.color.logWarn
            'E' -> R.color.logError
            else -> R.color.logInfo
        }
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ROW = 1
    }
}
