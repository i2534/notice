package com.notice.android.ui

import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 守卫:分段点击按 [SegmentAction] 分派 —— 改标题文案不得影响行为(U2)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsAdapterDispatchTest {

    @Test
    fun clickingSecondOption_dispatchesByAction() {
        var organized: Organize? = null
        var themed: ThemeMode? = null
        // SettingsAdapter 的三个参数都没有默认值,必须全传
        val adapter = SettingsAdapter(
            onOrganize = { organized = it },
            onTheme = { themed = it },
            onClearAll = {},
        )
        adapter.submit(SettingsRows.displayRows(Organize.CONV, ThemeMode.LIGHT))

        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, 0)

        // 层级(务必照抄,写错一层就 ClassCastException):
        //   holder.itemView == VH.root(整行) → [segmentView]; segmentView → [图标盒][标题容器][分段容器]
        val row = holder.itemView as LinearLayout
        val segmentRow = row.getChildAt(row.childCount - 1) as LinearLayout
        val segment = segmentRow.getChildAt(segmentRow.childCount - 1) as LinearLayout
        (segment.getChildAt(1) as TextView).performClick()   // 第 2 个选项 = 单列表 = Organize.FLAT

        assertEquals(Organize.FLAT, organized)
        assertNull(themed)
    }
}
