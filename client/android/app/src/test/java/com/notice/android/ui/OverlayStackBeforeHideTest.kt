package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OverlayStack] 的 `beforeHide` 钩子(Task 9,spec §6.3 的挂载点 1)。
 *
 * ## 为什么需要它
 * 会话详情是**覆盖层**,它的多选态必须能"先吃掉返回键、不关页面":
 * 返回键顺序被裁定为 **栈顶可见层 beforeHide(消费即返回)→ dismissTransient → 关闭栈顶**。
 * 多选 > 发送栏 > 关层。既有的 6 例 OverlayStackTest 默认 `beforeHide = { false }`,
 * 行为必须逐字不变(那 6 例一行未改)。
 *
 * ## 本类钉住什么
 * 1. beforeHide 返回 true ⇒ handleBack 返回 true 且层**未**关闭(afterHide 也不得跑);
 * 2. 返回 false ⇒ 层照常关闭;
 * 3. beforeHide == false 时 dismissTransient 仍生效(**顺序**是 beforeHide 先问、transient 后问);
 * 4. 顺序的另一面:beforeHide 消费时 transient **不得**被顺手调用
 *    (否则"多选态按返回"会同时收起下层发送栏,屏幕出现不该有的变化)。
 */
class OverlayStackBeforeHideTest {

    private class Layer(val name: String, var visible: Boolean = false)

    /** ① 消费:层必须保持可见,且不得触发 afterHide(那会让调用方以为层已关)。 */
    @Test
    fun consumingBeforeHideKeepsLayerVisibleAndConsumesBack() {
        val layers = listOf(Layer("conversationDetail", visible = true))
        var afterHides = 0
        var beforeHides = 0
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false })
        stack.register(
            layers[0],
            beforeHide = {
                beforeHides++
                true
            },
        ) { afterHides++ }

        assertTrue("beforeHide 消费后 handleBack 必须返回 true(调用方不得再走退出 App)", stack.handleBack())
        assertEquals("beforeHide 必须被调用一次", 1, beforeHides)
        assertTrue("beforeHide 消费时层不得被关闭", layers[0].visible)
        assertEquals("层未关闭时不得触发 afterHide", 0, afterHides)
    }

    /** ② 不消费:老行为(关闭栈顶)必须原样保留。 */
    @Test
    fun nonConsumingBeforeHideClosesTopLayer() {
        val layers = listOf(Layer("conversationDetail", visible = true))
        var afterHides = 0
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false })
        stack.register(layers[0], beforeHide = { false }) { afterHides++ }

        assertTrue(stack.handleBack())
        assertFalse("beforeHide 不消费时层必须照常关闭", layers[0].visible)
        assertEquals("关闭时 afterHide 必须跑一次", 1, afterHides)
    }

    /**
     * ③ beforeHide == false 时 dismissTransient 仍生效(U7 发送栏不得被多选钩子挤掉)。
     * beforeHide 返回 false ⇒ 继续问 transient;transient 消费 ⇒ 层保持可见、handleBack 为 true。
     */
    @Test
    fun transientDismissStillWinsWhenBeforeHideDeclines() {
        val layers = listOf(Layer("conversationDetail", visible = true))
        var beforeHides = 0
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false })
        stack.register(layers[0], beforeHide = { beforeHides++; false })
        stack.dismissTransient = { true }

        assertTrue("transient 消费必须让 handleBack 返回 true", stack.handleBack())
        assertEquals("beforeHide 必须先被问一次(顺序:beforeHide → transient)", 1, beforeHides)
        assertTrue("transient 消费后不得关闭覆盖层", layers[0].visible)
    }

    /** ④ 顺序的另一面:beforeHide 消费时不得顺带问 transient。 */
    @Test
    fun consumingBeforeHideRunsBeforeTransientDismiss() {
        val layers = listOf(Layer("conversationDetail", visible = true))
        var transientDismissed = 0
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false })
        stack.register(layers[0], beforeHide = { true })
        stack.dismissTransient = {
            transientDismissed++
            true
        }

        assertTrue(stack.handleBack())
        assertEquals("beforeHide 消费时 transient 不得被调用(多选 > 发送栏)", 0, transientDismissed)
        assertTrue(layers[0].visible)
    }
}
