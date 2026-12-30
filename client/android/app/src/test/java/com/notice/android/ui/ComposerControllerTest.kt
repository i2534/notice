package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerControllerTest {

    @Test
    fun expandKeepsDraft() {
        val c = ComposerController()
        c.draft = "半句话"
        c.expand()
        assertTrue(c.expanded)
        assertEquals("展开不得清草稿", "半句话", c.draft)
    }

    @Test
    fun everyCollapsePathWorksAndKeepsDraft() {
        listOf<(ComposerController) -> Boolean>(
            { it.collapseByGrabber() },
            { it.collapseByEmptyTap() },
            { it.collapseByBack() },
        ).forEachIndexed { i, collapse ->
            val c = ComposerController()
            c.draft = "草稿$i"
            c.expand()
            assertTrue("第 $i 条收起路径应生效", collapse(c))
            assertFalse(c.expanded)
            assertEquals("收起不得清草稿(第 $i 条路径)", "草稿$i", c.draft)
        }
    }

    @Test
    fun collapseWhenAlreadyCollapsed_doesNotConsumeBack() {
        val c = ComposerController()
        assertFalse("未展开时返回键不得被消费", c.collapseByBack())
    }

    @Test
    fun sendFailureKeepsExpandedAndDraft() {
        val c = ComposerController()
        c.draft = "会失败的"
        c.expand()
        assertFalse(c.onSendResult(success = false))
        assertTrue("失败必须保持展开", c.expanded)
        assertEquals("失败必须保留草稿", "会失败的", c.draft)
    }

    @Test
    fun sendSuccessCollapsesAndClearsDraft() {
        val c = ComposerController()
        c.draft = "会成功的"
        c.expand()
        assertTrue(c.onSendResult(success = true))
        assertFalse(c.expanded)
        assertEquals("", c.draft)
    }

    @Test
    fun transientHookConsumesBackOnlyWhenExpanded() {
        val c = ComposerController()
        assertFalse(c.collapseByBack())
        c.expand()
        assertTrue(c.collapseByBack())
    }
}
