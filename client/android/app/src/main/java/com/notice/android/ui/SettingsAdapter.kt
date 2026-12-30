package com.notice.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R

/**
 * 设置页行模型。
 *
 * - [Segment]:标题 + 可选副标题 + 右侧紧凑分段控件;
 * - [Info]:说明/只读文本;
 * - [Action]:可选图标 + 标题/副标题 + 右侧 chevron。
 *
 * G5:每行左侧可带 30dp 圆角图标盒(`.row .ic`), 显示组带副标题(`.row .tt .d`)。
 */
sealed class SettingsRow {
    data class Header(val title: String) : SettingsRow()
    data class Segment(
        val title: String,
        val options: List<String>,
        val selectedIndex: Int,
        @DrawableRes val icon: Int = 0,
        val subtitle: String? = null,
        // 刻意**不给默认值**:本任务就是为了消灭"静默错派",漏传必须编译报错。
        // 全仓构造点只有 SettingsRows 与 MainActivity:638-686(Task 1 后只剩 SettingsRows)。
        val action: SegmentAction,
    ) : SettingsRow()

    data class Info(val text: String) : SettingsRow()
    data class Action(
        val title: String,
        val subtitle: String? = null,
        val onClick: () -> Unit,
        @DrawableRes val icon: Int = 0,
    ) : SettingsRow()
}

/**
 * 设置页分组列表适配器(全程序化构建, 不新增 XML 布局)。
 *
 * 视觉对齐 mockup-b(权威 CSS):
 * - 行 `.row{display:flex;align-items:center;gap:12px;padding:12px 14px}`(L126);
 * - 图标盒 `.row .ic{width:30px;height:30px;border-radius:8px;font-size:15px}`(L128);
 * - 标题 `.row .tt .t{font-size:14px;font-weight:600}`(L130)、副标题 `.d{font-size:12px;color:var(--mut);margin-top:2px}`(L131);
 * - chevron `.row .chev{font-size:16px}`(L132);
 * - 分段 `.seg{background:var(--softbg);border-radius:10px;padding:2px;font-size:12px}`(L137)
 *   + `.opt{padding:5px 10px}`(L138) + `.opt.on{background:var(--card);color:var(--brand);font-weight:600}`(L139);
 * - 分组标题 `.sect{font-size:12px;color:var(--mut)}`(L124)。
 *
 * G4 根因修复:`onCreateViewHolder` 原先用 `LinearLayout(ctx)` 且**未设 LayoutParams**,
 * RecyclerView 因此按 WRAP_CONTENT 测量(`generateDefaultLayoutParams() = (-2,-2)`),
 * 导致行宽随内容变化(「消息组织方式」行只占 221dp)。此处显式设 MATCH_PARENT。
 */
class SettingsAdapter(
    private val onOrganize: (Organize) -> Unit,
    private val onTheme: (ThemeMode) -> Unit,
    private val onClearAll: () -> Unit,
    /** T12:提醒参数分段的回调通道(默认空实现 ⇒ 既有三个 adapter 构造点零改动)。 */
    private val onReminderSegment: (SegmentAction, Int) -> Unit = { _, _ -> },
) : RecyclerView.Adapter<SettingsAdapter.VH>() {

    private val rows = mutableListOf<SettingsRow>()

    fun submit(list: List<SettingsRow>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    class VH(val root: LinearLayout) : RecyclerView.ViewHolder(root)

    override fun onCreateViewHolder(p: ViewGroup, t: Int): VH = VH(
        LinearLayout(p.context).apply {
            // G4 根因: 未设 LP 时会按 WRAP_CONTENT 测量, 行宽随内容变化
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    )

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(h: VH, i: Int) {
        val ctx = h.root.context
        h.root.removeAllViews()
        h.root.orientation = LinearLayout.VERTICAL
        h.root.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        // 非首行顶部 1dp colorLine 分隔线(`.row{border-top:1px solid var(--line)}`)
        if (i > 0) {
            h.root.addView(
                View(ctx).apply {
                    setBackgroundColor(ContextCompat.getColor(ctx, R.color.colorLine))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 1),
                    )
                }
            )
        }
        when (val row = rows[i]) {
            is SettingsRow.Header -> h.root.addView(headerView(ctx, row.title))
            is SettingsRow.Segment -> h.root.addView(segmentView(ctx, row))
            is SettingsRow.Info -> h.root.addView(infoView(ctx, row.text))
            is SettingsRow.Action -> h.root.addView(actionView(ctx, row))
        }
    }

    // ---- 行构建(程序化) ----

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /** 分组标题(G7): `.sect{font-size:12px;color:var(--mut)}`。 */
    private fun headerView(ctx: Context, title: String): TextView = TextView(ctx).apply {
        text = title
        setTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
        textSize = 12f
        setPadding(dp(ctx, 14), dp(ctx, 14), dp(ctx, 14), dp(ctx, 6))
    }

    private fun infoView(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
        textSize = 12f
        setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
    }

    /** 分段行:`[icon] [title/subtitle (weight=1)] [紧凑分段]`。 */
    private fun segmentView(ctx: Context, row: SettingsRow.Segment): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            addIcon(ctx, this, row.icon)
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(titleText(ctx, row.title))
                row.subtitle?.let { addView(subtitleText(ctx, it)) }
            })
            addView(segmentControl(ctx, row))
        }

    /**
     * 紧凑分段控件(`.seg`): 12sp、选项 padding 5/10dp、容器 softbg 圆角 10dp + 2dp 内边距。
     * G4: 由 `Button` 改为 `TextView` —— Button 受 48dp 最小高度与按钮内边距影响, 实测单块 95x52dp, 远大于设计稿(~60x24px)。
     */
    private fun segmentControl(ctx: Context, row: SettingsRow.Segment): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(ctx, 2), dp(ctx, 2), dp(ctx, 2), dp(ctx, 2))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 10).toFloat()
                setColor(ContextCompat.getColor(ctx, R.color.colorSoftbg))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            row.options.forEachIndexed { idx, opt ->
                val selected = idx == row.selectedIndex
                addView(TextView(ctx).apply {
                    text = opt
                    textSize = 12f
                    setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 10), dp(ctx, 5))
                    setTextColor(
                        ContextCompat.getColor(
                            ctx, if (selected) R.color.colorPrimary else R.color.textSecondary,
                        )
                    )
                    typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    background = if (selected) {
                        GradientDrawable().apply {
                            cornerRadius = dp(ctx, 8).toFloat()
                            setColor(ContextCompat.getColor(ctx, R.color.surface))
                        }
                    } else {
                        GradientDrawable().apply { setColor(Color.TRANSPARENT) }
                    }
                    isClickable = true
                    setOnClickListener {
                        when (row.action) {
                            SegmentAction.ORGANIZE -> onOrganize(Organize.entries[idx])
                            SegmentAction.THEME -> onTheme(ThemeMode.entries[idx])
                            SegmentAction.REMINDER_ENABLED,
                            SegmentAction.REMINDER_THRESHOLD,
                            SegmentAction.REMINDER_FIRST_DELAY,
                            SegmentAction.REMINDER_REPEAT,
                            SegmentAction.REMINDER_MAX,
                            SegmentAction.QUIET_HOURS,
                            -> onReminderSegment(row.action, idx)
                        }
                    }
                })
            }
        }

    /** 操作行:`[icon] [title/subtitle (weight=1)] [chevron]`。 */
    private fun actionView(ctx: Context, row: SettingsRow.Action): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            setOnClickListener { row.onClick() }
            addIcon(ctx, this, row.icon)
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(titleText(ctx, row.title))
                row.subtitle?.let { addView(subtitleText(ctx, it)) }
            })
            addView(TextView(ctx).apply {
                text = "›"
                setTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
                textSize = 16f
                setPadding(dp(ctx, 6), 0, 0, 0)
            })
        }

    /** 左侧 30dp 圆角 8dp 图标盒(`.row .ic`), 内为 18dp 单色矢量(U6, 颜色由 tint 决定);icon 为 0 时不占位。 */
    private fun addIcon(ctx: Context, parent: LinearLayout, @DrawableRes icon: Int) {
        if (icon == 0) return
        parent.addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 8).toFloat()
                setColor(ContextCompat.getColor(ctx, R.color.colorSoftbg))
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 30), dp(ctx, 30)).apply {
                marginEnd = dp(ctx, 12)
            }
            addView(ImageView(ctx).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.textSecondary),
                )
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18))
            })
        })
    }

    private fun titleText(ctx: Context, t: String): TextView = TextView(ctx).apply {
        text = t
        setTextColor(ContextCompat.getColor(ctx, R.color.onSurface))
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun subtitleText(ctx: Context, t: String): TextView = TextView(ctx).apply {
        text = t
        setTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
        textSize = 12f
        setPadding(0, dp(ctx, 2), 0, 0)
    }
}
