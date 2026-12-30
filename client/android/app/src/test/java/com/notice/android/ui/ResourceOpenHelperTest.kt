package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 音频/文件段点击决策:有应用才 ACTION_VIEW,无应用必须走 Toast 提示分支。 */
class ResourceOpenHelperTest {

    @Test
    fun decisionOpensWhenHandlerExists() {
        assertEquals(ResourceOpenHelper.OpenDecision.OPEN, ResourceOpenHelper.decision(hasHandler = true))
    }

    @Test
    fun decisionReportsNoHandlerWhenNoAppCanOpen() {
        assertEquals(ResourceOpenHelper.OpenDecision.NO_HANDLER, ResourceOpenHelper.decision(hasHandler = false))
    }
}
