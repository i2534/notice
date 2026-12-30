package com.notice.android.ui

/**
 * 覆盖层导航栈(U5-P2)。
 *
 * **背景(已定位的 bug)**:设置页 / 会话详情是 主界面根容器的子 View,靠 visibility 开合;
 * 消息详情原先走 Fragment 返回栈。两套机制各自处理返回键 ⇒ 当消息详情压住会话详情时,
 * 返回键先把**被盖住**的会话详情隐藏(屏幕无任何变化),要按两次才退回去。
 *
 * **设计**:按**视觉 z 序**注册(注册顺序 = 层级顺序),返回键只关**栈顶可见层**。
 * 新增一层只需 `register` 一次,**不需要修改返回逻辑** —— 这就是本任务的验收点。
 *
 * 泛型化只为让纯逻辑可在 JVM 上单测:生产侧用 `OverlayStack<View>`,测试用普通对象。
 *
 * ## `beforeHide`(Task 9,spec §6.3)
 * 会话详情的**多选态**要能在返回键上"先吃掉一次、不关页面"。给 `register` 加可选钩子后,
 * [handleBack] 的顺序被裁定为:**栈顶可见层 `beforeHide`(返回 true 即消费)→ [dismissTransient] → 关闭栈顶**
 * (多选 > 发送栏 > 关层)。默认 `beforeHide = { false }` ⇒ 既有 6 例 OverlayStackTest 的行为逐字不变。
 *
 * ## 参数顺序为什么把 beforeHide 放在 afterHide **前面**
 * 计划里的书写顺序是 `register(layer, afterHide = {}, beforeHide = { false })`,但 Kotlin 的
 * **尾随 lambda 绑给最后一个参数**:那样写会让既有的 `register(layer) { afterHide }`
 * (OverlayStackTest 6 例;生产侧 3 处 `register` 中 **2 处**是尾随 lambda,另 1 处是无 lambda 的
 * `register(v)`)把 lambda 绑到 `beforeHide` 上并**编译失败**。
 * 所以这里把 `beforeHide` 提前、让 `afterHide` 仍是最后一个参数 —— 调用方一律用命名实参传
 * `beforeHide = { ... }`(MainActivity 即如此),行为与计划一致,既有调用零改动。
 */
class OverlayStack<T : Any>(
    private val isVisible: (T) -> Boolean,
    private val hide: (T) -> Unit,
) {

    /** 一层:关闭前的拦截钩子 + 关闭后的附带动作。 */
    private class Entry<T>(
        val layer: T,
        val beforeHide: (T) -> Boolean,
        val afterHide: (T) -> Unit,
    )

    private val entries = mutableListOf<Entry<T>>()

    /**
     * transient 层(如 U7 展开中的发送栏):它不是覆盖层、不占栈,
     * 但返回键应**优先**收起它。返回 true 表示已消费。
     *
     * ⚠ Task 9 起顺序改为「栈顶 `beforeHide` → transient → 关层」:多选态比发送栏优先。
     */
    var dismissTransient: (() -> Boolean)? = null

    /**
     * 注册一层。注册顺序即视觉 z 序(先注册者在下)。
     *
     * @param beforeHide 关闭前的拦截钩子。返回 true = **消费这次返回键**,本层不关闭、[dismissTransient]
     *   与关闭动作都不执行(默认 false,即老行为:照常关层)。仅对**栈顶可见层**调用。
     * @param afterHide 关闭时的附带动作(如刷新设置行、收起发送栏)。
     */
    fun register(
        layer: T,
        beforeHide: (T) -> Boolean = { false },
        afterHide: (T) -> Unit = {},
    ) {
        entries += Entry(layer, beforeHide, afterHide)
    }

    /** 栈顶 = 最高 z 的**可见**层;没有则 null。 */
    fun topMostVisible(): T? = entries.lastOrNull { isVisible(it.layer) }?.layer

    /**
     * 处理返回键。顺序:**栈顶可见层 beforeHide → transient → 关闭栈顶**。
     * @return true 表示已消费(调用方不得再走默认行为)
     */
    fun handleBack(): Boolean {
        // 只看栈顶可见层:被压住的层的多选态不该抢走返回键(它连屏幕都看不见)。
        val top = entries.lastOrNull { isVisible(it.layer) }
        if (top != null && top.beforeHide(top.layer)) return true
        dismissTransient?.let { if (it()) return true }
        if (top == null) return false
        hide(top.layer)
        top.afterHide(top.layer)
        return true
    }
}
