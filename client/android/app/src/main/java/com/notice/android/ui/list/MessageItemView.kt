package com.notice.android.ui.list

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.COLLAPSE_LINES
import com.notice.android.ui.CollapseFade
import com.notice.android.ui.CollapseFadeSpec
import com.notice.android.ui.RelativeTime
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.MessageSegmenter
import com.notice.android.ui.markdown.PreviewText

class MessageItemView(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    private val title: TextView
    private val meta: TextView
    private val body: MessageBodyView
    private val fade: View
    private val badge: TextView
    private val titleRow: View
    /** item_message.xml 根容器(真正的卡片面): 背景须设在此, 而非外层 MessageItemView。
     *  注意: `inflate(res, this)` 在 attachToRoot=true 时返回的是 root(this) 而非 XML 根,
     *  故用 getChildAt(0) 取内层; 若把背景设在外层, 内层不透明的 surface 底会盖住左缘竖条。 */
    private val card: View

    init {
        inflate(context, R.layout.item_message, this)
        card = getChildAt(0)
        title = findViewById(R.id.itemMessageTitle)
        meta = findViewById(R.id.itemMessageMeta)
        body = findViewById(R.id.itemMessageBody)
        fade = findViewById(R.id.itemMessageFade)
        badge = findViewById(R.id.itemMessageBadge)
        titleRow = findViewById(R.id.itemMessageTop)
        // 本 view 由代码创建(MessageAdapter 传 attrs=null), 无 XML LayoutParams →
        // RecyclerView 默认按 WRAP_CONTENT 测量(短内容卡会收窄, 破坏满宽卡片视觉)。
        // 在构造期给自身 LayoutParams, RecyclerView attach 时会把宽高复制进自己的 LayoutParams。
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    /**
     * 正文容器(Task 9 多选接线用):[MessageBodyView] 的子 View 已把**长按**转发到容器(Task 8),
     * 所以适配器必须在**容器本身**上也挂 `setOnLongClickListener`,否则正好落在文本/图片上的长按
     * 会转发给一个"没有监听"的容器、什么也不发生。此处只暴露只读引用,不改变布局/测量。
     */
    internal val bodyView: MessageBodyView get() = body

    fun bind(m: NoticeMessageEntity, showFade: Boolean) {
        // V3 视觉: 卡片背景按消息态切换
        //  - self(本机发出)  → 圆角卡片 + 左缘 3dp 绿竖条 + "已发送" badge
        //  - 未读(!self)     → 圆角卡片 + 左缘 3dp 蓝竖条
        //  - 已读            → bg_msg_card(无竖条)
        // 注: 竖条不用 XML layer-list(本机 API29 实测 inset 层渲染异常), 改为代码绘制
        //     (accentCardDrawable: 圆角 surface + colorLine 描边 + 手动构造的左缘 3dp 竖条,
        //      上下沿 14dp 角曲线, 同 mockup .msgf.self/.unread)。
        val isSelf = m.isOutgoing
        card.background = when {
            isSelf -> selfCardBg
            !m.isRead -> unreadCardBg
            else -> ContextCompat.getDrawable(context, R.drawable.bg_msg_card)
        }
        title.text = if (isSelf) "我" else m.title
        // 标题行仅在非空时显示(body 前); badge 仅 self 卡片显示("我" 旁)
        titleRow.visibility = if (title.text.isNotEmpty()) View.VISIBLE else View.GONE
        badge.visibility = if (isSelf) View.VISIBLE else View.GONE
        // A1(2026-10-22):正文先截到预览长度(2000)**再**归一化/切段(与 ConversationAdapter 同款)——
        // 240 KB 正文的 Markwon 解析开销按全文结算。折叠判据仍用**原文**([bind] 的 showFade 由调用方算)。
        // A2-3:先切段再绑容器(容器每次 bind 先 removeAllViews,列表复用安全)。
        body.bind(MessageSegmenter.split(PreviewText.markdown(m.content))) { notice ->
            // 音频/文件段点击:优先 ACTION_VIEW 打开,无可用应用时 Toast 提示(不再只写日志)。
            com.notice.android.ui.ResourceOpenHelper.open(context, notice)
        }
        // F20:LinkMovementMethod 让正文变 clickable 并吞掉条目点击 ⇒ 转发到卡片点击(进详情)。
        // 容器内部的文本段也会转发到本容器的 OnClickListener(MessageBodyView 的类注释),
        // 故这一句同时覆盖"文本段"与"图片/空白处"点击。不要删、不要改成容器自己的转发。
        body.setOnClickListener { performClick() }
        meta.text = "${m.topic} · ${formatTime(m.timestamp)}"
        // 折叠:R2(2026-09-25)起由容器按正文形态分两路 —— 单一文本段交给该 TextView 的 maxLines
        // (行盒边界截断);多段(含图片/音频/文件)退回夹高度(**未修**)。showFade=false 走 0 = 不折叠。
        body.setCollapseToLines(if (showFade) COLLAPSE_LINES else 0)
        // R1(2026-09-26):遮罩与气泡共用同一份契约;卡片侧的载体是布局里既有的遮罩 View,
        // 末端色 = 卡片底色(surface,与 bg_msg_card 的 solid 同源)。
        CollapseFade.applyToFadeView(fade, collapsed = showFade, spec = fadeSpec)
    }

    /** R1:折叠遮罩规格(末端色 = 卡片底色 surface);懒建复用。 */
    private val fadeSpec: CollapseFadeSpec by lazy { CollapseFade.spec(context, R.color.surface) }

    /** self 卡片背景(绿左缘竖条), 懒建复用。 */
    private val selfCardBg: Drawable by lazy {
        accentCardDrawable(ContextCompat.getColor(context, R.color.colorGreen))
    }

    /** 未读卡片背景(蓝左缘竖条), 懒建复用。 */
    private val unreadCardBg: Drawable by lazy {
        accentCardDrawable(ContextCompat.getColor(context, R.color.colorUnread))
    }

    /** 圆角 14dp 卡片 + 1dp colorLine 描边 + 左缘 3dp [accentColor] 竖条(随 14dp 角曲线, 同 CSS border-left)。 */
    private fun accentCardDrawable(accentColor: Int): Drawable {
        val density = resources.displayMetrics.density
        val radius = 14f * density
        val barWidth = 3f * density
        val strokePx = 1f * density
        val surfaceColor = ContextCompat.getColor(context, R.color.surface)
        val lineColor = ContextCompat.getColor(context, R.color.colorLine)
        return object : Drawable() {
            private val path = Path()
            private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL; color = surfaceColor
            }
            private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL; color = accentColor
            }
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; color = lineColor; strokeWidth = strokePx
            }
            private val barPath = Path()

            /** 构造左缘竖条路径: 左边直段 + 上下沿卡片 14dp 角曲线的两段弧(圆心分别在 (r,r)/(r,h-r))。
             *  不依赖 canvas clip——本机首帧渲染 clip+共享 path 偶发失效。 */
            private fun buildBarPath(p: Path, b: Rect, r: Float, w: Float) {
                val left = b.left.toFloat()
                val top = b.top.toFloat()
                val bottom = b.bottom.toFloat()
                val h = b.height().toFloat()
                val rw = r - w                                // 圆心到竖条右缘的水平距离
                val dy = kotlin.math.sqrt(r * r - rw * rw)    // 角曲线在 x=w 处相对圆心的垂直偏移
                val topEnd = angleDeg(-dy, -rw)               // 终点 (w, r-dy) 的角度
                val botStart = angleDeg(dy, -rw)              // 起点 (w, h-r+dy) 的角度
                p.moveTo(left, top + r)                       // 左上角弧起点 (0, r) = 180°
                p.arcTo(RectF(left, top, left + 2 * r, top + 2 * r), 180f, topEnd - 180f)
                p.lineTo(left + w, bottom - (r - dy))         // 右缘直段
                p.arcTo(RectF(left, bottom - 2 * r, left + 2 * r, bottom),
                    botStart, 180f - botStart)                // 左下角弧到 (0, h-r) = 180°
                p.close()
            }

            private fun angleDeg(y: Float, x: Float): Float {
                var a = Math.toDegrees(Math.atan2(y.toDouble(), x.toDouble())).toFloat()
                if (a < 0) a += 360f
                return a
            }
            override fun draw(canvas: Canvas) {
                if (bounds.width() <= 0 || bounds.height() <= 0) return
                // 每次 draw 实时构建路径(不依赖 onBoundsChange): RecyclerView 首屏测量/重排
                // 可能用陈旧 bounds 触发 onBoundsChange, 导致首帧渲染异常。
                path.reset()
                path.addRoundRect(
                    RectF(bounds.left.toFloat(), bounds.top.toFloat(),
                        bounds.right.toFloat(), bounds.bottom.toFloat()),
                    radius, radius, Path.Direction.CW,
                )
                canvas.drawPath(path, surfacePaint)          // surface 底(圆角 14dp)
                canvas.drawPath(path, strokePaint)           // 1dp colorLine 圆角描边
                // 左缘 3dp 竖条: 手动构造条带路径(左缘 + 上下 14dp 角弧), 不依赖 canvas clip——
                // 本机(API29/Huawei GPU)首帧渲染下 clipRect+共享 path 组合偶发失效(首卡竖条不贴角)。
                barPath.reset()
                buildBarPath(barPath, bounds, radius, barWidth)
                canvas.drawPath(barPath, barPaint)           // 覆盖左缘描边
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(colorFilter: ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    /** G12: 相对时间(与会话列表/气泡/详情统一口径, 对齐设计稿 .msgf .meta)。 */
    private fun formatTime(ts: Long): String = RelativeTime.format(ts)
}
