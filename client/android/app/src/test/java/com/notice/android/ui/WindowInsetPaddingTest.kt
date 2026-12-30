package com.notice.android.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 系统栏 / 刘海 insets 适配守卫(2026-09-23, Redmi K90「顶栏点不到」)。
 *
 * 钉住两件最容易做错、且会**反向伤害其它机型**的事:
 *  ① **inset=0 严格 no-op** —— Android 10 等非 edge-to-edge 机型回调收到 0,必须精确回到 XML 基线,
 *     否则凭空多出 padding → 顶栏/底栏多出留白(视觉回归);
 *  ② **多次回调不累加** —— 基线在安装时读取一次,回调里是「基线+inset」而非「当前值+inset」。
 *
 * 真机侧的坐标回归(Android 10 顶栏 y 不变)见 client/AGENTS.md §11;本用例只覆盖 JVM 能覆盖的算术与接线。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WindowInsetPaddingTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(layout: Int): View = LayoutInflater.from(ctx).inflate(layout, null, false)

    /** 造一份 insets:systemBars 提供 top/bottom,displayCutout 再补 top(刘海通常与状态栏带重叠)。 */
    private fun insets(top: Int, bottom: Int, imeBottom: Int = 0): WindowInsetsCompat =
        WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, top, 0, bottom))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(0, top, 0, 0))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
            .build()

    private fun dispatch(root: View, i: WindowInsetsCompat) {
        ViewCompat.dispatchApplyWindowInsets(root, i)
    }

    @Test
    fun mainRootGetsSystemBarAndCutoutPadding() {
        val root = inflate(R.layout.activity_main)
        WindowInsetPadding.padRoot(root)
        dispatch(root, insets(top = 90, bottom = 130))
        assertEquals("刘海/状态栏 top 必须落到根容器 padding", 90, root.paddingTop)
        assertEquals("导航栏 bottom 必须落到根容器 padding", 130, root.paddingBottom)
        assertEquals("左右无 inset 时不得改动", 0, root.paddingLeft)
    }

    @Test
    fun zeroInsetsIsNoOp() {
        val root = inflate(R.layout.activity_main)
        WindowInsetPadding.padRoot(root)
        dispatch(root, insets(top = 90, bottom = 130))
        dispatch(root, insets(top = 0, bottom = 0))   // 非 edge-to-edge 机型 / 返回前台后 inset 归零
        assertEquals("inset 归零必须精确回到 XML 基线(top)", 0, root.paddingTop)
        assertEquals("inset 归零必须精确回到 XML 基线(bottom)", 0, root.paddingBottom)
    }

    @Test
    fun baselinePaddingIsPreservedAndNeverAccumulates() {
        val root = inflate(R.layout.activity_main)
        root.setPadding(5, 7, 9, 11)                  // 模拟将来给根容器加设计稿内边距
        WindowInsetPadding.padRoot(root)
        dispatch(root, insets(top = 90, bottom = 130))
        dispatch(root, insets(top = 90, bottom = 130)) // 第二次同值回调:不得变成基线+2×inset
        assertEquals(5, root.paddingLeft)
        assertEquals("重复回调不得累加", 97, root.paddingTop)
        assertEquals(9, root.paddingRight)
        assertEquals("重复回调不得累加", 141, root.paddingBottom)
        dispatch(root, insets(top = 0, bottom = 0))
        assertEquals("回到基线而非 0", 7, root.paddingTop)
        assertEquals("回到基线而非 0", 11, root.paddingBottom)
    }

    @Test
    fun imeBottomWinsOverNavigationBar() {
        val root = inflate(R.layout.activity_main)
        WindowInsetPadding.padRoot(root)
        dispatch(root, insets(top = 90, bottom = 130, imeBottom = 800))
        assertEquals("键盘弹出时底部留白必须取 IME 而非导航栏", 800, root.paddingBottom)
    }

    @Test
    fun logsRootGetsInsets() {
        val root = inflate(R.layout.activity_logs)
        WindowInsetPadding.padRoot(root)
        dispatch(root, insets(top = 90, bottom = 130))
        assertEquals(90, root.paddingTop)
        assertEquals(130, root.paddingBottom)
    }

    /** 消息详情页根布局(经 android.R.id.content 叠加,不继承 R.id.root 的 padding)。 */
    @Test
    fun messageDetailRootGetsInsets() {
        val root = inflate(R.layout.fragment_message_detail)
        WindowInsetPadding.padRoot(root)
        dispatch(root, insets(top = 126, bottom = 130))
        assertEquals("详情页返回条必须让开状态栏/刘海", 126, root.paddingTop)
        assertEquals("详情页回复栏必须让开导航栏", 130, root.paddingBottom)
    }

    /** 接线守卫:详情页是 R.id.root 的兄弟(挂在 android.R.id.content),必须自己调 padRoot。 */
    @Test
    fun messageDetailViewWiresPaddingOnItsRoot() {
        val host = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val overlay = MessageDetailView(host)
        host.addContentView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        ViewCompatDispatch.dispatchTopBottom(overlay, top = 126, bottom = 130)
        assertEquals("MessageDetailView.init 必须调用 WindowInsetPadding.padRoot", 126, overlay.paddingTop)
        assertEquals(130, overlay.paddingBottom)
    }

    /** 接线守卫:LogsActivity 必须在 onCreate 里对 logsRoot 装上适配(漏接线 = 日志页顶栏仍压状态栏)。 */
    @Test
    fun logsActivityWiresPaddingOnItsRoot() {
        val activity = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val root = activity.findViewById<View>(R.id.logsRoot)
        ViewCompat.dispatchApplyWindowInsets(root, insets(top = 90, bottom = 130))
        assertEquals("LogsActivity.onCreate 必须调用 WindowInsetPadding.padRoot", 90, root.paddingTop)
    }

    /**
     * 记录「attach **之后**发起的 inset 请求」的可控根:用于观测 padRoot 是否在 attach 后补发了请求。
     *
     * 为什么观测这个而不是直接 dispatch:上面的 messageDetailViewWiresPaddingOnItsRoot 由测试**自己**派发 insets,
     * 只要监听器注册了就绿 —— 它证明不了「生产里有人发起这次派发」。**API 36 实测的缺陷**恰恰出在这一点:
     * MessageDetailView 在构造函数里(尚未 attach、mParent==null)调 padRoot,requestApplyInsets 被丢弃,
     * 之后 addContentView 挂到已 attach 的 android.R.id.content 上并不会再触发一次 inset pass
     * ⇒ 监听器永不回调 ⇒ 返回条 top=32 压在状态栏下、按钮点不动(Android 10 真机因 inset 恒 0 而看不见)。
     */
    private class CountingRoot(context: Context) : FrameLayout(context) {
        var attachedRequests = 0

        /** 测试里手动模拟 attach 后置 true,避免依赖 Robolectric 的 attach 时序。 */
        var attached = false
        val attachListeners = mutableListOf<View.OnAttachStateChangeListener>()

        override fun addOnAttachStateChangeListener(l: View.OnAttachStateChangeListener) {
            attachListeners += l
            super.addOnAttachStateChangeListener(l)
        }

        override fun removeOnAttachStateChangeListener(l: View.OnAttachStateChangeListener) {
            attachListeners -= l
            super.removeOnAttachStateChangeListener(l)
        }

        override fun requestApplyInsets() {
            if (isAttachedToWindow || attached) attachedRequests++
            super.requestApplyInsets()
        }

        /** 模拟系统 attach:触发已注册的 attach 监听(等价于把 View 挂进窗口)。 */
        fun simulateAttach() {
            attached = true
            attachListeners.toList().forEach { it.onViewAttachedToWindow(this) }
        }
    }

    /**
     * 根因守卫:在**未 attach** 时调用 padRoot,必须在 attach 时补发一次 inset 请求。
     * 缺这一步 ⇒ 覆盖层(挂在已 attach 的 android.R.id.content 下)永远收不到 inset。
     */
    @Test
    fun padRootBeforeAttachRequestsInsetsOnAttach() {
        val root = CountingRoot(ctx)
        WindowInsetPadding.padRoot(root)
        assertEquals("未 attach 时的请求会被丢弃,不应计入", 0, root.attachedRequests)
        root.simulateAttach()
        assertTrue(
            "padRoot 必须在 attach 后补发 inset 请求;否则 Android 15+/16 强制 edge-to-edge 下" +
                "消息详情返回条会压在状态栏下且点不动(2026-09-24 API36 实测缺陷)",
            root.attachedRequests >= 1,
        )
    }

    /** 框架级补充守卫:不靠 simulateAttach,真的把未 attach 的根挂进已 setup 的 Activity,断言补发发生。 */
    @Test
    fun padRootBeforeAttachRequestsInsetsOnRealAttach() {
        val host = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val root = CountingRoot(host)
        WindowInsetPadding.padRoot(root)
        assertEquals("未 attach 时不应计数", 0, root.attachedRequests)
        host.addContentView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        assertTrue("前提:addContentView 后应已 attach", root.isAttachedToWindow)
        assertTrue(
            "真实 attach(onViewAttachedToWindow)也必须补发 inset 请求,不能只在模拟 attach 下成立",
            root.attachedRequests >= 1,
        )
    }

    /** 反向守卫:已 attach 的根必须**立刻**请求,不能被延后。 */
    @Test
    fun padRootOnAttachedRootRequestsImmediately() {
        val host = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val root = CountingRoot(host)
        host.addContentView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        assertTrue("前提:addContentView 后应已 attach", root.isAttachedToWindow)
        WindowInsetPadding.padRoot(root)
        assertTrue("已 attach 的根必须立刻请求一次 inset", root.attachedRequests >= 1)
    }
}
