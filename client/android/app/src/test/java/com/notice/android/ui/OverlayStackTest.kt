package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayStackTest {

    private class Layer(val name: String, var visible: Boolean = false)

    /** 注册顺序 = 视觉 z 序（后注册者在上）。 */
    private fun stackOf(vararg names: String): Pair<OverlayStack<Layer>, List<Layer>> {
        val layers = names.map { Layer(it) }
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false })
        layers.forEach { stack.register(it) }
        return stack to layers
    }

    @Test
    fun noVisibleLayer_returnsFalse() {
        val (stack, _) = stackOf("settings", "detail")
        assertNull(stack.topMostVisible())
        assertFalse(stack.handleBack())
    }

    @Test
    fun hidesOnlyTopMostVisibleLayer() {
        val (stack, layers) = stackOf("settings", "detail")
        layers[0].visible = true
        layers[1].visible = true
        assertEquals(layers[1], stack.topMostVisible())

        assertTrue(stack.handleBack())
        assertFalse("高 z 层应被关闭", layers[1].visible)
        assertTrue("被压住的低 z 层必须保持不变", layers[0].visible)
    }

    @Test
    fun lowerLayerAloneIsClosed() {
        val (stack, layers) = stackOf("settings", "detail")
        layers[0].visible = true
        assertTrue(stack.handleBack())
        assertFalse(layers[0].visible)
    }

    @Test
    fun transientDismissWinsWhenItConsumes() {
        val (stack, layers) = stackOf("settings")
        layers[0].visible = true
        stack.dismissTransient = { true }          // 例如 U7 展开中的发送栏

        assertTrue(stack.handleBack())
        assertTrue("transient 消费后不得再关覆盖层", layers[0].visible)
    }

    @Test
    fun transientNotConsuming_fallsThroughToOverlay() {
        val (stack, layers) = stackOf("settings")
        layers[0].visible = true
        stack.dismissTransient = { false }

        assertTrue(stack.handleBack())
        assertFalse(layers[0].visible)
    }

    @Test
    fun afterHideRunsOnlyForTheClosedLayer() {
        val layers = listOf(Layer("settings"), Layer("detail"))
        var settingsRefreshed = 0
        var detailRefreshed = 0
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false }).apply {
            register(layers[0]) { settingsRefreshed++ }
            register(layers[1]) { detailRefreshed++ }
        }
        layers[0].visible = true
        layers[1].visible = true                 // detail 在栈顶
        assertTrue(stack.handleBack())
        assertEquals("只应触发被关层(detail)的 afterHide", 1, detailRefreshed)
        assertEquals("被压住的 settings 不得触发 afterHide", 0, settingsRefreshed)
    }
}
