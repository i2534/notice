package com.notice.android.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.notice.android.R

/**
 * 附件托盘(Task 7, V-托盘对齐 mockup .tray):文件/录音/图片三个灰态占位项。
 *
 * 对照设计稿 `.tray` 结构:灰底条带(容器 attachTray 提供)+ 三项等分宽;
 * 每项 = 垂直布局(居中)= 上方 46dp 圆角 12dp 白底描边图标盒(bg_tray_icon, 内嵌 20sp emoji,
 * `.later` 态 α=0.5)+ 下方 11sp 灰字标签, 垂直间距 5dp。
 * 点击 Toast「后续版本支持」;实际上传/媒体能力属后续版本。
 */
class AttachTrayView(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        // 与设计稿 .tray{padding:12px} 对齐(底部系统导航栏 inset 由 MainActivity 加到外层容器, 叠加在内边距之上)。
        val d = resources.displayMetrics.density
        setPadding((12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), (12 * d).toInt())

        val items = listOf("📄" to "文件", "🎙" to "录音", "🖼" to "图片")
        items.forEach { (emoji, label) ->
            val item = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                // 46dp 圆角 12dp 图标盒(.ic):surface 白底描边, 内嵌 emoji, later 态 α=0.5
                val ic = TextView(context).apply {
                    text = emoji
                    textSize = 20f
                    gravity = Gravity.CENTER
                    alpha = 0.5f
                    setBackgroundResource(R.drawable.bg_tray_icon)
                    layoutParams = LayoutParams((46 * d).toInt(), (46 * d).toInt())
                }
                // 11sp 灰字标签(.item 文字)
                val lab = TextView(context).apply {
                    text = label
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(context, R.color.textSecondary))
                }
                val labLp = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                labLp.topMargin = (5 * d).toInt()
                lab.layoutParams = labLp
                addView(ic)
                addView(lab)
            }
            item.setOnClickListener {
                Toast.makeText(context, "后续版本支持", Toast.LENGTH_SHORT).show()
            }
            addView(item, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
    }
}
