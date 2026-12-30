package com.notice.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R
import com.notice.android.ui.logs.LogDayRange
import com.notice.android.ui.logs.LogExporter
import com.notice.android.ui.logs.LogListAdapter
import com.notice.android.ui.logs.LogListBuilder
import com.notice.android.ui.logs.LogListItem
import com.notice.android.ui.logs.LogParser
import com.notice.android.util.NoticeLog
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 运行日志页:按日期分组查看 / 按日期范围筛选 / 复制 / 分享 / 清空 / 返回。
 *
 * (2026-09-20 重做)原实现是程序化拼的默认按钮 + 一个 monospace 大 TextView, 用户报「按钮没有加上效果」
 * —— 实测三个按钮点击**本来就生效**(返回/分享/清空), 缺的是视觉与信息结构。本版改为布局化的设计页:
 * 顶栏(返回 / 标题 / 日期范围)+ 操作条(元信息 / 复制 / 分享 / 清空)+ 日期头分组的列表(级别着色)。
 *
 * 只读展示 + 清空;页面自身不落日志以免自激。
 * 读取沿用 NoticeLog.readAll() 的**默认上限 100_000 字符**(约 200KB): 这是既有护栏,
 * 本次**刻意不抬高** —— 环形的三个文件合计可达 1.5MB, 但把窗口开到 400k 会带来未经测量的解析开销。
 * Wave 2 Batch 3 起读盘切到 `Dispatchers.IO`、列表更新回主线程(读盘不再占主线程)。
 * 复制/分享走 [SHARE_MAX_CHARS], 同样沿用 100k。
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var daysChip: TextView
    private lateinit var meta: TextView
    private val adapter = LogListAdapter()

    /** 当前日期范围;默认「全部」—— 环形日志可能只剩更早的日期, 默认按天过滤会让页面**假空**。 */
    private var range: LogDayRange = LogDayRange.ALL

    /** 本次展示的原始文本(解析输入);复制/分享复用它, 避免二次读盘。 */
    private var raw: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)
        // 2026-09-23:与主界面同款 insets 适配(edge-to-edge 下顶栏/操作条会压进状态栏;非 edge-to-edge 为 no-op)。
        WindowInsetPadding.padRoot(findViewById(R.id.logsRoot))
        list = findViewById(R.id.logsList)
        empty = findViewById(R.id.logsEmpty)
        daysChip = findViewById(R.id.logsDays)
        meta = findViewById(R.id.logsMeta)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        findViewById<TextView>(R.id.logsBack).setOnClickListener { finish() }
        daysChip.setOnClickListener { showRangePicker() }
        findViewById<TextView>(R.id.logsCopy).setOnClickListener { copyToClipboard() }
        findViewById<TextView>(R.id.logsShare).setOnClickListener { share() }
        findViewById<TextView>(R.id.logsClear).setOnClickListener { confirmClear() }
        reload()
    }

    /** 切换日期范围(测试直接驱动同一路径, 避免在 Robolectric 里点弹窗列表项的不稳定)。 */
    @VisibleForTesting
    internal fun applyRange(newRange: LogDayRange) {
        range = newRange
        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            raw = withContext(Dispatchers.IO) { NoticeLog.readAll() }
            render(raw)
        }
    }

    /** 主线程渲染(读盘已在 IO 完成)。 */
    private fun render(raw: String) {
        val items = LogListBuilder.build(LogParser.parse(raw), range, LocalDate.now())
        adapter.submit(items)
        val rows = items.count { it is LogListItem.Row }
        val days = items.count { it is LogListItem.DayHeader }
        // 注意:LogsActivity 里**没有** dp() helper,故直接读 @dimen token(与 activity_logs.xml
        // 同款 spacing_xxs,不再就地硬编码 6dp × density)。
        daysChip.text = range.label + " ▾"
        daysChip.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_ms_calendar_month, 0, 0, 0)
        daysChip.compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.spacing_xxs)
        daysChip.compoundDrawableTintList =
            android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.textSecondary),
            )
        meta.text = if (rows == 0) "" else "共 " + rows + " 条 · " + days + " 个日期"
        empty.visibility = if (rows == 0) View.VISIBLE else View.GONE
        list.visibility = if (rows == 0) View.GONE else View.VISIBLE
    }

    private fun showRangePicker() {
        val values = LogDayRange.values()
        AlertDialog.Builder(this)
            .setTitle("选择日期范围")
            .setSingleChoiceItems(values.map { it.label }.toTypedArray(), values.indexOf(range)) { dialog, which ->
                applyRange(values[which])
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportText(): String =
        LogExporter.export(LogParser.parse(raw), range, LocalDate.now(), SHARE_MAX_CHARS)

    private fun copyToClipboard() {
        val text = exportText()
        if (text.isEmpty()) { toast("暂无日志"); return }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Notice Logs", text))
        toast("已复制到剪贴板")
    }

    private fun share() {
        val text = exportText()
        if (text.isEmpty()) { toast("暂无日志"); return }
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
                "分享运行日志",
            )
        )
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空运行日志")
            .setMessage("将删除本地日志文件,确定?")
            .setPositiveButton("清空") { _, _ ->
                NoticeLog.clear()
                reload()
                toast("已清空运行日志")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private companion object {
        /** 复制/分享上限:沿用 NoticeLog.readAll() 的 100k 字符, 给 Binder 1MB 事务留余量。 */
        const val SHARE_MAX_CHARS = 100_000
    }
}
