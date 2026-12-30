package com.notice.android

import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 资源渲染 / 链接 / 卡片点击的真机 Espresso 测试(Task 10,对应 spec §10.2 用例 10-13)。
 *
 * fixture 与 [InjectedMessageUiTest] 完全一致(内存 Room + 假内核 client + repository 覆盖注入),
 * 差异只在断言对象。**A2-5 改写**:`R.id.itemMessageBody` 现在是 MessageBodyView(LinearLayout),
 * 图片占位是容器里的 FrameLayout + 居中「图片」文字(不再是正文 Spanned 里的 AsyncDrawableSpan),
 * Markwon 的 span 只在容器内部的文本段 TextView 上 —— 因此占位断言改为 `hasPlaceholderView()`
 * (占位 View),span/文本断言走 [SpanMatchers] 里"在容器子树里找文本 TextView"的实现。
 *
 * 为什么不做 intent 断言 / 不做坐标点击链接:
 *  1. TextView 里按坐标点"某一个链接"受字号/换行/密度影响,极脆弱;
 *  2. 真正触发 ACTION_VIEW 的行为已由 JVM 用例 MarkdownWiringTest#linkResolverStartsViewIntent 钉住;
 *  3. 本文件只断言"可点击 span 数量 + 文本段仍在 + 占位 View"这几个稳定判据。
 *
 * 跑法(必须走 Makefile,内置 leaveApksInstalledAfterRun=true,否则会卸载 APK 清掉真机消息库):
 *   make -C client/android ui-test GRADLE_ARGS="-Pandroid.testInstrumentationRunnerArguments.class=com.notice.android.InjectedResourceUiTest"
 */
@RunWith(AndroidJUnit4::class)
class InjectedResourceUiTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository

    /** 资源三段式 id(22/6/22,与服务端 ResourceUrl 正则同形)。 */
    private val resId = "9kQm2XvT4pR7sLbN3wYd6A"
    private val goodExp = "Bq8fR2"
    /** 6 位但服务端**必然拒绝**的 exp(签名校验失败),用于验证"降级为占位且不崩"。 */
    private val badExp = "AAAAAB"
    private val sig = "5tYh8KpQ2mZx4VnB7cLd9F"

    @Before
    fun installFakeRepository() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        app = ctx.applicationContext as NoticeApp
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
        )
        app.overrideRepositoryForTest(repo)
    }

    @After
    fun restoreRepository() {
        app.resetRepositoryForTest()
        db.close()
    }

    /** 单列表里的正文(须先切到单列表,会话列表条目用的是 bubbleBody)。 */
    private fun body() = onView(withId(R.id.itemMessageBody))

    /** 切到单列表并注入一条消息。注入放在切换之后,确保 adapter 已挂到 messageAdapter。 */
    private fun inject(title: String, content: String) {
        onView(withId(R.id.flatBtn)).perform(click())
        runBlocking { repo.injectIncomingForTest(topic = "notice", title = title, content = content, id = title) }
    }

    // ---- spec §10.2 用例 10:图片消息 → 占位 View ----

    @Test
    fun injectedImageMessageShowsPlaceholderView() {
        ActivityScenario.launch(MainActivity::class.java).use {
            inject("带图", "看图 ![](/api/res/$resId/$goodExp/$sig.jpg)")
            body().check(matches(isDisplayed()))
            body().check(matches(hasPlaceholderView()))
        }
    }

    // ---- spec §10.2 用例 11:签名会被服务端拒绝 → 仍降级为占位、不崩、正文非空 ----

    @Test
    fun expiredSignatureStillShowsPlaceholderAndDoesNotCrash() {
        ActivityScenario.launch(MainActivity::class.java).use {
            inject("坏图", "看图 ![](/api/res/$resId/$badExp/$sig.jpg)")
            body().check(matches(isDisplayed()))
            // 坏签名只影响图片块:正文段「看图」必须仍在,不得被清空
            body().check(matches(hasDescendant(withText(containsString("看图")))))
            body().check(matches(hasNonEmptyText()))
            body().check(matches(hasPlaceholderView()))
        }
    }

    // ---- spec §10.2 用例 12:裸 URL 恰好可点一次;行内代码里的 URL 不得被链接化 ----

    @Test
    fun bareUrlGetsExactlyOneClickableSpanButCodeUrlDoesNot() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // 行内代码用反引号包住(反引号在 Kotlin 双引号字符串里是普通字符)
            inject("链接", "见 https://example.com/a 与 `https://example.com/b`")
            body().check(matches(isDisplayed()))
            // 两条并存(修复轮 A2-5-fix1):既钉**形态**、又钉**总数**。
            // (1) 形态:A2-5 一度只用 hasExactlyNClickableSpans 替掉原 hasExactlyNSpans("LinkSpan", 1),
            //     若实现把裸 URL 包成别的可点击 span(或反之),总数断言仍可能过;这里把 LinkSpan 形态钉回来。
            body().check(matches(hasExactlyNSpans("LinkSpan", 1)))
            // (2) 总数:A2-5 加固(Task 10 评审):数**可点击 span 总数**(LinkSpan + URLSpan 等 ClickableSpan)
            //     —— 原断言只数 LinkSpan,抓不到 Linkify 叠加出的 URLSpan;此处恰好 1 = 只有裸 URL 被链接化,
            //     行内代码里的那个没有被链接化。
            body().check(matches(hasExactlyNClickableSpans(1)))
            // sanity check(CorePlugin.afterSetText 会给非空正文自动装上;真正的判据是上面两行)
            body().check(matches(hasMovementMethod()))
        }
    }

    // ---- spec §10.2 用例 12(续):显式链接形态也必须恰好可点一次 ----

    @Test
    fun explicitLinkProducesExactlyOneClickableSpan() {
        ActivityScenario.launch(MainActivity::class.java).use {
            inject("显式链接", "[文案](https://example.com/a)")
            body().check(matches(isDisplayed()))
            body().check(matches(hasExactlyNClickableSpans(1)))
            // 具体形态:显式 Markdown 链接产出 LinkSpan(而不是 Linkify 叠加出的 URLSpan)
            body().check(matches(hasSpanNamed("LinkSpan")))
            body().check(matches(hasExactlyNSpans("LinkSpan", 1)))
        }
    }

    // ---- spec §10.2 用例 13(F20 回归):正文变 clickable 后点正文仍能进详情 ----

    @Test
    fun cardStillOpensDetailAfterBodyBecameClickable() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // 链接放句首、后面接长文本:Espresso click 落在正文 view 中心,远离链接字符,避免真的触发 ACTION_VIEW
            inject("点我", "[链接](https://example.com/a)然后再补一段足够长的正文,把点击落点推到链接字符之外。")
            body().check(matches(isDisplayed()))
            body().perform(click())
            onView(withId(R.id.detailMimeBody)).check(matches(isDisplayed()))
        }
    }
}
