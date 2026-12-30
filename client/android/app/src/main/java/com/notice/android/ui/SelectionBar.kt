package com.notice.android.ui

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.notice.android.R

/**
 * 多选工具条的唯一渲染点(Task 9,spec §6.2)。
 *
 * 会话详情与主列表(单列表)各有一条工具条 —— 布局里根 View 分别是 `selectionBar` /
 * `listSelectionBar`,子 View id 都是 `selectionCount`/`selectionDelete`/`selectionCancel`,
 * 但**渲染逻辑只有这一份**:
 *
 * - 显隐 = `state.mode`(非多选态收起到 GONE);
 * - 计数文案走 `strings.xml` 的 `selection_count`(已选 %1$d 条);
 * - **已选 0 条 ⇒ 「删除」disabled**(spec §6.2)+ 半透明提示;禁用判据只有 `isEnabled` 一处
 *   (真实触摸被平台挡住),监听里再用同一判据兜 `performClick()`(它**不检查** enabled);
 * - 「取消」= 退出多选(具体怎么退出由调用方决定).
 *
 * 两个按钮的触控区经布局 `minHeight=36dp`(与消息详情的「`复制`」一致,见
 * `fragment_message_detail.xml`);48dp 无障碍指南尚未满足,留待后续统一放大
 * (两条工具条同改即可,本函数不参与尺寸计算)。
 *
 * 为什么不用一个共享 View:两条工具条分别属于两个页面(主界面 / 会话详情),各自吸附在
 * 自己的列表上方;共用的是**渲染函数**,不是 View 实例 —— 布局里两条,逻辑只有一份。
 *
 * @param bar 工具条根 View(布局里 visibility=gone 的那条)
 * @param state 当前多选态(不可变,由宿主整体替换)
 * @param onDelete 「删除」被点(已选 0 条时不可点);确认框由宿主弹
 * @param onCancel 「取消」被点
 */
internal fun renderSelectionBar(
    bar: View,
    state: SelectionState,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    bar.visibility = if (state.mode) View.VISIBLE else View.GONE

    bar.findViewById<TextView>(R.id.selectionCount)?.text =
        bar.context.getString(R.string.selection_count, state.count)

    bar.findViewById<View>(R.id.selectionDelete)?.apply {
        isEnabled = state.count > 0
        alpha = if (isEnabled) 1f else DISABLED_ALPHA
        // isEnabled 挡住真实触摸;但 View.performClick() **不检查** enabled(无障碍/自动化会走它)
        // ⇒ 这里再用同一判据兜一层:已选 0 条时绝不触发删除(空集删除本身也无意义)。
        setOnClickListener { if (isEnabled) onDelete() }
    }

    bar.findViewById<View>(R.id.selectionCancel)?.setOnClickListener { onCancel() }
}

/** 置灰态透明度(与平台 disabled 控件观感一致:仍可见但不暗示可点)。 */
private const val DISABLED_ALPHA = 0.4f

/** 勾选行覆盖层的不透明度(20%):既要一眼看出"这条被勾了",又不能盖住正文可读性。 */
private const val SELECTION_OVERLAY_ALPHA = 0x33

/**
 * 勾选行的视觉标记(Task 9 修复 I-1):`colorPrimary` 的 20% 半透明覆盖层。
 *
 * **载体必须是行容器的 `foreground`,不能换 `background`**:
 * - 列表卡片(MessageItemView)的底色在**内层 card** 上(未读/已发送竖条也画在那里),
 *   外层换 background 会与 `bg_msg_card` 打架;气泡(ConversationAdapter)的底色在 `bubble` 上;
 * - `foreground` **不参与测量**、由 `View.draw` 在 `dispatchDraw` 之后绘制 ⇒ 叠加即生效,
 *   不会改任何既有布局;行**未被选中**时把它置回 null 即可(列表复用不会串味)。
 *
 * 每次 bind 现建一个 [ColorDrawable](只有一个对象,开销可忽略);不要做成进程级单例 ——
 * 那样会跨 Activity/主题缓存主色,主题切换后颜色不刷新。
 */
internal fun selectionRowOverlay(context: Context): Drawable {
    val primary = ContextCompat.getColor(context, R.color.colorPrimary)
    return ColorDrawable((primary and 0x00FFFFFF) or (SELECTION_OVERLAY_ALPHA shl 24))
}
