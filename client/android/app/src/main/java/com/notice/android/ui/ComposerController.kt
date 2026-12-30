package com.notice.android.ui

/**
 * 发送栏展开/收起状态机(U7)。
 *
 * 只放**可测的语义**;键盘是否弹出、动画、视图层级一律不在这里(由视图层决定)。
 * 三条不变量(全部有守卫用例):
 *  1) 收起**绝不**清空 [draft];
 *  2) 发送**成功**才收起并清空;失败保持原样;
 *  3) 未展开时各收起路径返回 false(返回键不被消费,继续走覆盖层栈/默认行为)。
 *
 * 注意:「发送到」目标**不在**本状态机里 —— 真值分别是 MainActivity.currentTarget(主栏)
 * 与 ConversationDetailView.currentTarget(会话详情栏)。此前这里有个 `target` 字段,
 * 生产代码零引用(整支评审 M3),已删除以免留下空转断言。
 */
class ComposerController(initialExpanded: Boolean = false) {

    var expanded: Boolean = initialExpanded
        private set
    var draft: String = ""

    /** 点悬浮圆钮:只展开。**不弹键盘**(视图层不得在此调用 requestFocus/showSoftInput)。 */
    fun expand() {
        expanded = true
    }

    fun collapseByGrabber(): Boolean = collapse()
    fun collapseByEmptyTap(): Boolean = collapse()

    /** 返回键路径;未展开时返回 false,好让 [OverlayStack] 继续处理。 */
    fun collapseByBack(): Boolean = collapse()

    /**
     * 发送结果回调。
     * @return true 表示已收起(成功)
     */
    fun onSendResult(success: Boolean): Boolean {
        if (!success) return false
        draft = ""
        expanded = false
        return true
    }

    private fun collapse(): Boolean {
        if (!expanded) return false
        expanded = false
        return true
    }
}
