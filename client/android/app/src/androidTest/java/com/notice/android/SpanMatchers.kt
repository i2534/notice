package com.notice.android

import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Description
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.TypeSafeMatcher

/**
 * 正文容器(MessageBodyView)的 Espresso matcher(A2-5 改写)。
 *
 * A2-5 之后 `R.id.itemMessageBody` 是 MessageBodyView(LinearLayout),不再是 TextView:
 *  - 图片占位是 FrameLayout(渐变背景)+ ImageView + 居中「图片」文字 —— 直接断言该**占位 View**,
 *    不再依赖 Markwon 的 AsyncDrawableSpan/占位 drawable(A3 内联图片路径已从代码里删除);
 *  - Markwon 产出的 span 只在容器内部的**文本段 TextView** 上,所以 span/文本 matcher 都先递归
 *    收集容器子树里的 TextView 再断言(旧写法 `view as? TextView` 对容器永远取不到内容)。
 *
 * 断言失败时 [describeMismatchSafely] 会打印实际的 span 名/文本,便于定位"没渲染出来"还是
 * "渲染成了别的 span"。
 */

/** 深度优先收集容器子树里的全部 TextView(含自身,若它本身是 TextView)。 */
private fun textViewsOf(view: View): List<TextView> {
    val out = mutableListOf<TextView>()
    fun walk(v: View) {
        if (v is TextView) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
    }
    walk(view)
    return out
}

/** 容器子树全部 TextView 的 Spanned 文本里的 span(非 Spanned 的文本贡献空表)。 */
private fun spansOf(view: View): List<Any> = textViewsOf(view).flatMap { tv ->
    val spanned = tv.text as? Spanned ?: return@flatMap emptyList()
    spanned.getSpans(0, spanned.length, Any::class.java).toList()
}

private fun namesOf(view: View): String =
    spansOf(view).map { it.javaClass.simpleName }.sorted().toString()

/** 容器的**直接** TextView 子视图(即 Markdown 文本段;图片段的 label 嵌在 FrameLayout 里,不会被算进来)。 */
private fun childTextViews(view: View): List<TextView> {
    val group = view as? ViewGroup ?: return emptyList()
    return (0 until group.childCount).mapNotNull { group.getChildAt(it) as? TextView }
}

private fun clickableSpansOf(view: View): List<ClickableSpan> =
    spansOf(view).filterIsInstance<ClickableSpan>()

/**
 * 图片占位现在是容器里的 View:FrameLayout 背景 + 居中「图片」文字。
 * `hasDescendant(allOf(withText(占位文案), isDisplayed()))` 同时钉住"占位文字存在"与
 * "占位确实在视图树里且可见" —— 比原来的 span 断言更直接,也不再耦合 Markwon 内部类型。
 */
fun hasPlaceholderView(): Matcher<View> =
    hasDescendant(allOf(withText(R.string.md_image_label), isDisplayed()))

/** 正文 span 里应含指定 simpleName 的 span。 */
fun hasSpanNamed(simpleName: String): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("正文 span 里应含 " + simpleName)
    }

    override fun describeMismatchSafely(item: View, mismatch: Description) {
        mismatch.appendText("实际 span = " + namesOf(item))
    }

    override fun matchesSafely(item: View): Boolean =
        spansOf(item).any { it.javaClass.simpleName == simpleName }
}

/** 正文 span 里指定 simpleName 的 span 应恰好有 n 个。 */
fun hasExactlyNSpans(simpleName: String, n: Int): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("正文 span 里 " + simpleName + " 应恰好有 " + n + " 个")
    }

    override fun describeMismatchSafely(item: View, mismatch: Description) {
        val got = spansOf(item).count { it.javaClass.simpleName == simpleName }
        mismatch.appendText("实际 " + simpleName + " = " + got + ",全部 span = " + namesOf(item))
    }

    override fun matchesSafely(item: View): Boolean =
        spansOf(item).count { it.javaClass.simpleName == simpleName } == n
}

/**
 * 容器子树里的**可点击 span**总数应恰好为 n。
 *
 * A2-5 加固(Task 10 评审):原来只数 `LinkSpan`,抓不到 Linkify 叠加出来的 `URLSpan` ——
 * 两者都是 [ClickableSpan],按基类计数才等于"LinkSpan + URLSpan + 任何可点 span"。
 * 用例 12(裸 URL 恰好可点一次、行内代码里的 URL 不得被链接化)与显式链接用例都用它。
 */
fun hasExactlyNClickableSpans(n: Int): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("容器子树里的可点击 span(ClickableSpan:LinkSpan/URLSpan 等)应恰好有 " + n + " 个")
    }

    override fun describeMismatchSafely(item: View, mismatch: Description) {
        val names = clickableSpansOf(item).map { it.javaClass.simpleName }
        mismatch.appendText("实际可点击 span = " + names + ",全部 span = " + namesOf(item))
    }

    override fun matchesSafely(item: View): Boolean = clickableSpansOf(item).size == n
}

/**
 * 容器子树里应存在绑定 [LinkMovementMethod] 的文本段 TextView。
 *
 * **sanity check**:Markwon 的 CorePlugin.afterSetText 会给任何非空正文自动装上它,所以对
 * "有正文"的消息这条几乎恒真;真正的"可点击"断言由 [hasExactlyNClickableSpans] 看守。
 * 保留它是为了在正文根本没渲染成文本段 TextView 时立刻失败(而不是让 span matcher 报空表)。
 */
fun hasMovementMethod(): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("容器子树里的文本段 TextView 应绑定 LinkMovementMethod")
    }

    override fun describeMismatchSafely(item: View, mismatch: Description) {
        mismatch.appendText("实际 movementMethod = " + textViewsOf(item).map { it.movementMethod })
    }

    override fun matchesSafely(item: View): Boolean =
        textViewsOf(item).any { it.movementMethod is LinkMovementMethod }
}

/**
 * 容器内存在可见的非空**文本段**(Markdown 渲染出的直接子 TextView)。
 *
 * 只看容器的**直接** TextView 子视图:图片段的「图片」label 嵌在 FrameLayout 里、notice 段虽是
 * 直接子 TextView 但用例 11 的内容不含 notice,因此直接子 TextView 恰是正文文本段 —— 这样
 * "正文非空"不会被占位文字「图片」假满足(否则本 matcher 对任何带图消息恒真)。
 */
fun hasNonEmptyText(): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("容器内应有可见的非空文本段 TextView")
    }

    override fun describeMismatchSafely(item: View, mismatch: Description) {
        mismatch.appendText("实际直接子 TextView 文本 = " + childTextViews(item).map { it.text })
    }

    override fun matchesSafely(item: View): Boolean =
        childTextViews(item).any { it.visibility == View.VISIBLE && !it.text.isNullOrEmpty() }
}
