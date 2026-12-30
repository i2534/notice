package com.notice.android.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 顶栏合并守卫(2026-09-20 用户拍板 A 方案):
 * 组织切换(会话列表/单列表)与 全部/未读 过滤必须在**顶栏第二行的同一行**;
 * 原「列表顶部单行」(listHint + topRowDivider)与 stateText 必须已整块删除。
 *
 * 位置断言用父子/兄弟关系而不是坐标:Robolectric 下 inflate 不测量,坐标恒为 0;
 * 而"两者是同一个**水平** LinearLayout 的直接子 View"恰好就是"同一行"的定义。
 *
 * "已删除"断言刻意**不写 R.id.xxx**:这三个 id 一旦从布局里删掉, R 符号表里就不再有它们,
 * 引用会直接编译失败(首版测试就死在这里) ⇒ 改用 Resources.getIdentifier 断言"资源已不存在"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainTopBarLayoutTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null, false)

    @Test
    fun organizeAndFilterSegmentsShareOneRow() {
        val root = inflate()
        val organize = root.findViewById<View>(R.id.organizeSeg)
        val filter = root.findViewById<View>(R.id.filterSeg)
        assertSame("组织切换与过滤分段必须同一行(同一父容器)", organize.parent, filter.parent)
        val row = organize.parent as LinearLayout
        assertEquals("承载两个分段的必须是水平 LinearLayout", LinearLayout.HORIZONTAL, row.orientation)
    }

    /** 钉住裁定 A 的"第二行"语义:塞进顶栏第一行(logo/标题/连接徽标那行)也不能算过。 */
    @Test
    fun mergedRowIsTheTopBarSecondRow() {
        val root = inflate()
        val mergedRow = root.findViewById<View>(R.id.organizeSeg).parent as View
        val topBar = mergedRow.parent as LinearLayout
        assertEquals("合并行必须是顶栏第 2 个子 View(第 1 行是 logo/标题/连接徽标)", 1, topBar.indexOfChild(mergedRow))
    }

    /**
     * 原「G1 列表顶部单行」必须消失:列表上方紧挨的兄弟节点应当就是顶栏本身。
     * Wave 2 Batch 3 起 listView 包在 listContainer(FrameLayout,承载空态)里 —— 断言的
     * 对象是"列表容器"与顶栏的相邻关系,意图不变(中间不得再有列表顶部提示行)。
     */
    @Test
    fun listStartsRightBelowTheTopBar() {
        val root = inflate()
        val container = root.findViewById<View>(R.id.listContainer)
        val column = container.parent as ViewGroup
        val above = column.getChildAt(column.indexOfChild(container) - 1)
        assertTrue(
            "列表上方紧挨的必须是顶栏(含两个分段), 不能再有列表顶部提示行",
            above.findViewById<View>(R.id.organizeSeg) != null && above.findViewById<View>(R.id.filterSeg) != null,
        )
        assertSame("listView 必须在 listContainer 内", container, root.findViewById<View>(R.id.listView).parent)
    }

    /** 三个 id 必须随布局删除而不复存在(资源级断言, 不依赖 R 符号)。 */
    @Test
    fun removedViewsAreGoneFromLayout() {
        for (name in listOf("listHint", "topRowDivider", "stateText")) {
            val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
            assertEquals(name + " 应随顶栏合并从布局删除(id 资源必须已不存在)", 0, id)
        }
    }
}
