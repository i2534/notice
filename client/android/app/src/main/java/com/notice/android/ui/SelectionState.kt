package com.notice.android.ui

/**
 * 列表多选态(Task 8):**纯状态**,无 Android 依赖,可在 JVM 上直接测。
 *
 * ## 为什么是"不可变 + 返回新实例"
 * 多选态同时被三处读取:列表项的重绘(勾选框/背景)、顶部"已选 N 条"的计数条、返回键/取消按钮。
 * 若用可变集合,任何一处就地改动都不会触发另外两处刷新,也无法用相等比较判断"要不要重绘"。
 * 因此每次操作都返回**新的** [SelectionState],调用方只持有一个 val,状态变化即整体替换。
 *
 * ## 与 Android 无关
 * 本类刻意不引用 View / Adapter(适配器接线是 Task 9):状态机可以先用纯 JVM 单测钉死
 * (见 SelectionStateTest),再谈"谁来画"。
 *
 * ## 为什么不再用 data class(F3,2026-10-22 评审)
 * 需要"构造时防御性拷贝选中集合",而 data class 的主构造参数**必须**是 val/var 属性、无法在 init 里重写;
 * 要达到同样的拷贝只能改构造参数名(破坏 Task 9 依赖的接口)或改用普通类。这里选普通类 + **手写
 * [equals]/[hashCode]/[toString]**,相等语义与原来的 data class 完全一致(仍按 mode + selected 内容比较),
 * "要不要重绘"的判据不变;代价只是失去自动生成的 copy()/componentN(),本类无外部调用方。
 *
 * [mode] 是否处于多选态(列表顶部的操作条、条目点击语义都由它切换)。
 */
class SelectionState(
    val mode: Boolean = false,
    selected: Set<String> = emptySet(),
) {

    /**
     * 已选中的消息 id 集合;空集合 + mode = false 即"没在多选"。
     *
     * **构造时已做防御性拷贝**([Set.toSet]):调用方若传进一个 MutableSet 并在之后就地增删,
     * 这个"不可变状态"不会被悄悄改掉(否则三处读取方刷新时机与相等比较全部失真)。
     */
    val selected: Set<String> = selected.toSet()

    /**
     * 已选条数。**只影响工具条文案与「删除」是否可用**;多选态本身只由 [mode] 决定 ——
     * 已选 0 条仍处于多选态,按返回同样要消费(见 Task 9 的 I10),不能拿 count 当"是否多选"的判据。
     */
    val count: Int get() = selected.size

    /**
     * 进入多选并选中 [id](长按某条时调用)。
     *
     * ⚠ 即使 [id] **已经在选中集合里**,也必须把 [mode] 置为 true —— 否则"先勾了一条、再长按同一条"
     * 这条常见路径会让多选态自己关掉(该边界由 SelectionStateTest 看守)。
     */
    fun enter(id: String): SelectionState = SelectionState(mode = true, selected = selected + id)

    /**
     * 切换 [id] 的选中状态(多选态里点条目时调用)。
     *
     * 只增删成员、**不改 [mode]**:取消最后一条后是否退出多选由调用方决定(Task 9 的适配器可能选择
     * "留在多选态、操作条显示 0 条"或"自动退出"),状态类不替它做产品决策。
     */
    fun toggle(id: String): SelectionState = SelectionState(
        // ⚠ mode 必须**原样带过去**(Task 9 实测:漏掉它会让"多选态点条目切换"直接把多选态关掉 ——
        // 取消最后一条听起来像"该退出",但那是调用方的产品决策,不是状态类的;这里只增删成员。
        mode = mode,
        selected = if (id in selected) selected - id else selected + id,
    )

    /** 退出多选:选中项一并清空(不留下"下次进入还带着上次勾选"的脏状态)。 */
    fun exit(): SelectionState = SelectionState()

    /** 相等语义与旧 data class 一致:mode + selected **内容**。(contentEquals 由 Set.equals 保证。) */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SelectionState) return false
        return mode == other.mode && selected == other.selected
    }

    override fun hashCode(): Int = 31 * mode.hashCode() + selected.hashCode()

    override fun toString(): String = "SelectionState(mode=$mode, selected=$selected)"
}
