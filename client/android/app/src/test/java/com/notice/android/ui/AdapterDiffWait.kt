package com.notice.android.ui

import android.os.Looper
import androidx.recyclerview.widget.ListAdapter
import org.robolectric.Shadows

/**
 * ListAdapter 的 `submitList` 是**异步** diff:后台线程算完后把结果 post 到主线程。
 * 既有用例 `submit(...)` 后立即 `onBindViewHolder(holder, 0)` —— 在 `notifyDataSetChanged`
 * 时代是同步的,换成 ListAdapter 后必须等 diff 落地,否则 `getItem(0)` 还是旧列表。
 *
 * 本辅助轮询 `itemCount` 直到达到预期(同时 idle 主线程 looper 推进 post),断言本身不变。
 * 仅供单测;生产调用点不需要(RecyclerView 会在 diff 落地后自行重绑)。
 */
/** 等到 [index] 已可绑定(至少 itemCount > index)。 */
fun ListAdapter<*, *>.awaitIndexReady(index: Int, timeoutMs: Long = 5_000L) =
    awaitCurrentListSizeAtLeast(index + 1, timeoutMs)

fun ListAdapter<*, *>.awaitCurrentListSizeAtLeast(minimum: Int, timeoutMs: Long = 5_000L) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (itemCount < minimum) {
        if (System.currentTimeMillis() > deadline) {
            throw AssertionError("ListAdapter diff 未在 ${timeoutMs}ms 内落地:期望 itemCount>=$minimum,实际=$itemCount")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
}

/**
 * 等到 [index] 处的项满足 [predicate](同尺寸替换时 `itemCount` 不变,只能按内容判 diff 落地)。
 */
fun ListAdapter<*, *>.awaitItem(index: Int, timeoutMs: Long = 5_000L, predicate: (Any) -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    // getItem 是 ListAdapter 的 protected 成员,扩展函数不可见 —— 用公开的 currentList。
    while (!(currentList.size > index && predicate(currentList[index]))) {
        if (System.currentTimeMillis() > deadline) {
            throw AssertionError("ListAdapter diff 未在 ${timeoutMs}ms 内落地(index=$index, itemCount=$itemCount)")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
}

fun ListAdapter<*, *>.awaitCurrentListSize(expected: Int, timeoutMs: Long = 5_000L) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (itemCount != expected) {
        if (System.currentTimeMillis() > deadline) {
            throw AssertionError("ListAdapter diff 未在 ${timeoutMs}ms 内落地:期望 itemCount=$expected,实际=$itemCount")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
}
