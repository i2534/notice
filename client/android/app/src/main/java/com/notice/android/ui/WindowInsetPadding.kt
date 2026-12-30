package com.notice.android.ui

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * 系统栏 / 刘海(display cutout)内边距适配。
 *
 * **为什么需要**:`targetSdk = 35` ⇒ Android 15 起系统对 targetSdk ≥ 35 的应用**强制 Edge-to-edge**;
 * Android 16 起连 `R.attr#windowOptOutEdgeToEdgeEnforcement` 也停用(小米 HyperOS 3 / Android 16 适配指南 §3.1),
 * 窗口内容会一直绘制到状态栏/刘海之下。而状态栏是**上层窗口**,优先吃掉该区域的触摸
 * ⇒ 顶栏若压进状态栏带就「看得见、点不到」(2026-09-23 用户报告:Redmi K90 刘海屏,顶栏点不动)。
 *
 * **做法**:给页面根容器补 padding = 系统栏 ∪ 刘海;底部再与 IME 取较大者。
 * 于是顶栏/列表/发送栏整体退进安全区,视觉等于 edge-to-edge 之前的样子
 * (状态栏带由 `android:windowBackground`=surface 兜底,图标明暗仍由 MainActivity.applySystemBars 负责)。
 *
 * **兼容性(硬约束)**:非 edge-to-edge 机型(API < 35,或系统未强制)上,系统栏 inset 已被
 * DecorView 的 `fitsSystemWindows` 消费,本回调收到的系统栏 inset 恒为 0 ⇒ padding 精确回到
 * XML 基线 ⇒ **严格 no-op**,不改变既有 Android 10 等机型的观感(真机坐标回归见 client/AGENTS.md §11)。
 */
object WindowInsetPadding {

    /**
     * 给 [root] 装上 insets 监听。
     *
     * 基线 padding 在安装时读一次、由闭包持有:每次回调都在**基线**上重算而不是在当前值上累加,
     * 因此回调多次不会叠加,inset 归零时能精确回退。
     */
    fun padRoot(root: View) {
        val baseline = Insets.of(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            applyInsetPadding(view, baseline, insets)
            insets
        }
        // attach 时序有两个坑(2026-09-24 API 36 实测 + 复核):
        //  ① 调用时**窗口尚未建立**(生产里四个调用点都在 onCreate 期间:setContentView 之后视图仍未被
        //     WindowManager 加入窗口,加入发生在 onResume 之后)⇒ 这里的立即请求会被丢弃;
        //     但窗口建立时 ViewRootImpl 会对整棵树做**首次** inset 派发,监听器照样被回调 ⇒ 正常。
        //  ② 调用后视图才被 **addContentView 到已 attach 的父级**(本模块的现场:MessageDetailView 在
        //     构造函数 init{} 里就调 padRoot,之后才挂到已 attach 的 android.R.id.content 下)
        //     ⇒ 此后**不会再有任何派发**,监听器永不回调、padding 恒为 0
        //     ⇒ API 15+/16 强制 edge-to-edge 下消息详情返回条压在状态栏下且**点不动**。
        // 因此:未 attach 时挂 attach 监听并在 attach 时补发请求。
        // **监听不摘除**:detach 后再 attach(remove 后重新 addContentView)同样需要补发,摘了就会静默退回 0。
        if (ViewCompat.isAttachedToWindow(root)) {
            ViewCompat.requestApplyInsets(root)
        } else {
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = ViewCompat.requestApplyInsets(v)

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }

    /**
     * 纯计算(单测覆盖):`padding = 基线 + 系统栏∪刘海`;底部与 IME 取较大者 ——
     * 窗口被 IME resize 时 `ime()` inset 为 0(键盘不与被缩小的窗口重叠),不 resize 时由 IME 兜底,
     * 两种情况都不会少留或多留。
     */
    fun applyInsetPadding(view: View, baseline: Insets, insets: WindowInsetsCompat) {
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        view.updatePadding(
            left = baseline.left + bars.left,
            top = baseline.top + bars.top,
            right = baseline.right + bars.right,
            bottom = baseline.bottom + maxOf(bars.bottom, ime.bottom),
        )
    }
}
