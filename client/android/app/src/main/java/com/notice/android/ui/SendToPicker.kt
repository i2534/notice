package com.notice.android.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.notice.android.R

/**
 * 发送目标选择器(G3:改为**底部弹出面板**,对齐 mockup-b `.sheet`)。
 *
 * 设计稿要点:
 * - 面板仅上方两角圆角 20dp、padding 14/16/18dp(`.sheet .panel`);
 * - 标题「选择发送目标」15sp bold + 右侧 ✕(`.phead .tt2`);
 * - 「常用目标」候选 chips(圆角 16dp、softbg 底、1dp 描边;当前项 colorPrimary 底白字)(`.chip`/`.chip.cur`);
 * - 「自定义 topic」输入框(圆角 10dp)+「确定」(圆角 10dp,colorPrimary)(`.custom`)。
 *
 * 实现说明:
 * - 用**框架 `Dialog`** 而非 Material `BottomSheetDialog` —— App 主题是 `Theme.AppCompat.DayNight.NoActionBar`,
 *   不引入 Material 控件以保持与既有 AppCompat 外观一致(见计划 Global Constraints #2);
 * - 窗口动画引用**自建** `@anim/notice_sheet_*` —— framework 的 `slide_in_up` 是私有资源,不可引用;
 * - **公开签名不变**:`show(context, current, candidates, onPick)`,三个调用点无需改动;
 * - 校验口径与设计稿/spec §13 一致:面板只判**非空**,topic 合法性由既有 `sendToWithFeedback` 链路负责。
 */
object SendToPicker {

    fun show(context: Context, current: String, candidates: List<String>, onPick: (String) -> Unit) {
        val items = (candidates + current).distinct()
        val dialog = Dialog(context)
        dialog.setContentView(buildPanel(context, current, items, dialog, onPick))
        dialog.window?.apply {
            // 去掉系统窗口白底, 露出面板自身的上方圆角
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.4f)
            setWindowAnimations(R.style.NoticeBottomSheetAnim)
        }
        dialog.show()
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun buildPanel(
        ctx: Context,
        current: String,
        items: List<String>,
        dialog: Dialog,
        onPick: (String) -> Unit,
    ): LinearLayout {
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_sheet_panel)
            setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 18))
        }

        // 标题行: 选择发送目标 + ✕
        panel.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(ctx).apply {
                text = "选择发送目标"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(ctx, R.color.onSurface))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(ctx).apply {
                text = "✕"
                textSize = 18f
                setTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
                setPadding(dp(ctx, 8), 0, 0, 0)
                setOnClickListener { dialog.dismiss() }
            })
        })

        // 常用目标
        panel.addView(sectionLabel(ctx, "常用目标"))
        panel.addView(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                items.forEach { tp ->
                    addView(chip(ctx, tp, tp == current) {
                        onPick(tp)
                        dialog.dismiss()
                    })
                }
            })
        })

        // 自定义 topic
        panel.addView(sectionLabel(ctx, "自定义 topic"))
        val input = EditText(ctx).apply {
            hint = "如 notice/from-xxx"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.onSurface))
            setHintTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_sheet_input)
            setPadding(dp(ctx, 11), dp(ctx, 8), dp(ctx, 11), dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        panel.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 8), 0, 0)
            addView(input)
            addView(TextView(ctx).apply {
                text = "确定"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_sheet_ok)
                setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                lp.marginStart = dp(ctx, 8)
                layoutParams = lp
                setOnClickListener {
                    val v = input.text.toString().trim()
                    if (v.isEmpty()) {
                        Toast.makeText(ctx, "请输入 topic", Toast.LENGTH_SHORT).show()
                    } else {
                        onPick(v)
                        dialog.dismiss()
                    }
                }
            })
        })

        return panel
    }

    /** 小节标题(`.sect2`): 11sp textSecondary, 上 8dp / 下 4dp。 */
    private fun sectionLabel(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 11f
        setTextColor(ContextCompat.getColor(ctx, R.color.textSecondary))
        setPadding(0, dp(ctx, 8), 0, dp(ctx, 4))
    }

    /** 候选 chip(`.chip` / `.chip.cur`): 13sp, padding 6/12dp, 间距 8dp。 */
    private fun chip(ctx: Context, text: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(
                ContextCompat.getColor(ctx, if (active) android.R.color.white else R.color.onSurface)
            )
            background = ContextCompat.getDrawable(
                ctx, if (active) R.drawable.bg_chip_active else R.drawable.bg_chip
            )
            setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.marginEnd = dp(ctx, 8)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
}
