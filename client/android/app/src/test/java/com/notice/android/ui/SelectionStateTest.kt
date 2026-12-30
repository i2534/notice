package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表多选态的**纯函数**契约(Task 8)。
 *
 * 状态机只有三件事:进入多选([SelectionState.enter])、切换某条的选中([SelectionState.toggle])、
 * 退出多选([SelectionState.exit])。全部**返回新实例**、不修改入参 —— 这样调用方(适配器/详情条)
 * 只需持有"当前状态"一个 val,重绘靠 diff,不必担心某个回调把共享的可变集合改掉。
 *
 * 为什么相等语义按"内容"而非"实例":选中集合是 UI 状态的**唯一事实来源**,相等比较即可判断
 * "要不要重绘";若用可变集合,刷新时机就只能靠人工纪律。类本身已由 data class 改为普通类
 * (构造时防御性拷贝,见 SelectionState 的 KDoc),相等/hashCode 手写、语义不变,由
 * equalsComparesSelectionContent 看守。
 */
class SelectionStateTest {

    @Test
    fun initial_stateIsOutOfSelectionModeAndEmpty() {
        val s = SelectionState()
        assertFalse("默认不在多选态", s.mode)
        assertTrue("默认没有选中项", s.selected.isEmpty())
        assertEquals(0, s.count)
    }

    @Test
    fun enter_opensModeAndSelectsTheId() {
        val s = SelectionState().enter("m1")
        assertTrue("enter 必须进入多选态", s.mode)
        assertEquals("enter 必须选中该条", setOf("m1"), s.selected)
        assertEquals(1, s.count)
    }

    /**
     * 边界(显式裁定):**已经选中该 id 时再 enter,仍然 mode = true**。
     * 否则"列表已经勾了一条、再长按同一条"这种极常见路径会让多选态自己关掉。
     */
    @Test
    fun enter_onAlreadySelectedId_keepsModeOnAndDoesNotDuplicate() {
        val s = SelectionState(mode = false, selected = setOf("m1")).enter("m1")
        assertTrue("已选中同一条再 enter 也必须处于多选态", s.mode)
        assertEquals("集合语义:不得出现重复项", setOf("m1"), s.selected)
        assertEquals(1, s.count)
    }

    @Test
    fun toggle_addsWhenAbsent_andRemovesWhenPresent() {
        val one = SelectionState(mode = true).toggle("m1")
        assertEquals("未选中 -> 选中", setOf("m1"), one.selected)
        assertEquals(1, one.count)

        val two = one.toggle("m2")
        assertEquals("再切一条 -> 两条都在", setOf("m1", "m2"), two.selected)
        assertEquals(2, two.count)

        val back = two.toggle("m1")
        assertEquals("已选中 -> 取消", setOf("m2"), back.selected)
        assertEquals(1, back.count)

        val empty = back.toggle("m2")
        assertEquals("取消最后一条后 count 回到 0", 0, empty.count)
        assertTrue(empty.selected.isEmpty())
    }

    /**
     * 补守卫(Task 9 实测发现的实现缺陷):**toggle 不得改动 mode**。
     *
     * Task 8 的实现漏了 `mode = mode`,而 [SelectionState.toggle] 的 KDoc 与 spec 都写明
     * "只增删成员、不改 mode"(取消最后一条后是否退出是**调用方**的产品决策)。
     * 漏掉的后果很具体:多选态里点任意条目都会立刻关掉多选态(Task 9 的 UI 用例先红在这里)。
     * SelectionWiringTest 从 UI 侧守同一件事,这条从状态机侧守。
     */
    @Test
    fun toggle_keepsModeEvenWhenTheLastItemIsRemoved() {
        val s = SelectionState(mode = true, selected = setOf("m1"))
        val removed = s.toggle("m1")
        assertEquals("取消最后一条后选中项为空", 0, removed.count)
        assertTrue("toggle 不得退出多选态(退出与否是调用方的决策)", removed.mode)
        assertTrue("非多选态上 toggle 也不得凭空开启多选", !SelectionState().toggle("m1").mode)
    }

    @Test
    fun exit_clearsSelectionAndMode() {
        val s = SelectionState(mode = true, selected = setOf("m1", "m2")).exit()
        assertFalse("exit 必须退出多选态", s.mode)
        assertEquals("exit 必须清空选中项", 0, s.count)
        assertTrue(s.selected.isEmpty())
        assertEquals("exit 之后就是默认态", SelectionState(), s)
    }

    /** 0 条边界:空状态上 exit / toggle 不炸,且结果仍是合法状态。 */
    @Test
    fun emptyState_exitAndToggleStayValid() {
        val s = SelectionState()
        assertEquals("空状态 exit 仍是默认态", SelectionState(), s.exit())
        val toggled = s.toggle("m1")
        assertEquals("空状态 toggle 一条", setOf("m1"), toggled.selected)
        assertEquals("exit 后的空态 toggle 也可用", setOf("m1"), s.exit().toggle("m1").selected)
    }

    /** 纯函数:三个操作都不得就地修改入参,且必须返回**新实例**。 */
    @Test
    fun operationsArePureAndReturnNewInstances() {
        val base = SelectionState(mode = true, selected = setOf("m1"))
        val entered = base.enter("m2")
        val toggled = base.toggle("m1")
        val exited = base.exit()

        assertEquals("enter 不得修改原实例", setOf("m1"), base.selected)
        assertEquals("toggle 不得修改原实例", setOf("m1"), base.selected)
        assertTrue("exit 不得修改原实例的选中项", base.selected == setOf("m1"))
        assertTrue("原实例必须仍处于多选态", base.mode)

        assertNotSame("enter 必须返回新实例", base, entered)
        assertNotSame("toggle 必须返回新实例", base, toggled)
        assertNotSame("exit 必须返回新实例", base, exited)
        assertEquals("enter 的结果", setOf("m1", "m2"), entered.selected)
        assertTrue("toggle 取消后为空", toggled.selected.isEmpty())
        assertFalse("exit 的结果", exited.mode)
    }

    /**
     * F3(2026-10-22 评审):构造时**防御性拷贝**调用方传入的集合。
     *
     * 调用方(适配器)可能手里就是一个 MutableSet;若直接持有它,之后任何一处就地增删都会绕过
     * "返回新实例"的约定 —— 状态悄悄变了、三处读取方却不知道要重绘。这里钉住:构造之后再改入参,
     * 状态不受影响(集合身份不同,内容快照)。
     */
    @Test
    fun defensiveCopyOfCallerProvidedSet() {
        val callerSet = mutableSetOf("m1")
        val s = SelectionState(mode = true, selected = callerSet)

        callerSet.add("m2")
        assertEquals("构造后修改入参不得影响状态快照", setOf("m1"), s.selected)
        assertEquals("count 也必须是快照", 1, s.count)
        assertNotSame("不得持有调用方的可变集合本身", callerSet, s.selected)

        // 派生操作同样不能把调用方的集合带出去。
        val entered = s.enter("m3")
        callerSet.add("m4")
        assertEquals("派生状态也不受入参后续修改影响", setOf("m1", "m3"), entered.selected)
    }

    /**
     * 相等语义(原 data class 的自动 equals 已改为手写):只看 mode + selected **内容**。
     * 这条同时看守"要不要重绘"的判据没被削弱 —— 选中项不同的两个状态**不得**相等。
     */
    @Test
    fun equalsComparesSelectionContent() {
        val a = SelectionState(mode = true, selected = setOf("m1", "m2"))
        val b = SelectionState(mode = true, selected = setOf("m2", "m1"))
        assertEquals("选中内容相同(顺序无关)即相等", a, b)
        assertEquals("相等则 hashCode 必须相同", a.hashCode(), b.hashCode())
        assertEquals("toString 仍按内容输出(便于断言/日志)", "SelectionState(mode=true, selected=[m1, m2])", a.toString())

        assertFalse("选中项不同不得相等(否则该重绘时不重绘)", a == SelectionState(mode = true, selected = setOf("m1")))
        assertFalse("mode 不同不得相等", a == SelectionState(mode = false, selected = setOf("m1", "m2")))
    }
}
