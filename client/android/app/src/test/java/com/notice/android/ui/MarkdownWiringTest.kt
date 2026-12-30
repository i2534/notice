package com.notice.android.ui

import android.content.Context
import android.content.res.Configuration
import android.text.Spanned
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.ui.markdown.NoticeConfigAccess
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Task 8 接线回归(JVM / Robolectric);A2-5 起只保留与**文本段**渲染相关的能力。
 *
 * A2-5 删除项(图片改块级 View 后已无对应实现):
 *  - `Markdown.apply` 与内联 AsyncDrawable 的 schedule/unschedule —— 连同针对 `isAttached()`、
 *    unschedule 的用例一并删除(A3 图片路径已从代码里移除);
 *  - A3 内联 loader 的 URL 补全(同一 loader 只读一次配置)—— 覆盖已由
 *    [com.notice.android.ui.markdown.ResourceUrlResolverTest] 的 readsConfigOncePerInstance 接管。
 *
 * 本文件继续钉住三类容易"看着对、其实没接上"的行为:
 *  1. `render` 仍产出样式 span(粗体/链接);
 *  2. 链接交给系统 ACTION_VIEW(自定义 LinkResolver 生效);
 *  3. **主题取色按调用方的生效配置**(R11,2026-09-26 订正):原第 3 条"Markwon 单例按 uiMode 失效"
 *     用 `RuntimeEnvironment.setQualifiers("+night")` 改 **application** 配置,只覆盖**系统主题驱动**
 *     那条路径 —— 该路径在旧实现下本来就会重建,所以旧用例恒绿;真正的缺陷(AppCompat 的 in-app 夜间
 *     覆盖只改 **Activity** 资源、不改 application 配置)它**看不见**。旧用例已删除,由本文件末尾三条
 *     取代 —— 新守卫按**调用方生效配置**取色/作缓存键,覆盖了该条件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MarkdownWiringTest {
    private val app: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        NoticeConfigAccess.installForTest(null)
        Markdown.resetForTest()
    }

    // —— 既有两条:断言与覆盖范围不变(ctx→app 更名带来的标识符微调) ——

    @Test
    fun renderStillProducesSpansForMarkdown() {
        Markdown.resetForTest()
        val sp = Markdown.render(app, "**粗体** 与 [链接](https://example.com/a)")
        val names = sp.getSpans(0, sp.length, Any::class.java).map { it.javaClass.simpleName }
        assertTrue(names.toString(), names.contains("StrongEmphasisSpan"))
        assertTrue(names.toString(), names.contains("LinkSpan"))
    }

    @Test
    fun linkResolverStartsViewIntent() {
        val resolver = com.notice.android.ui.markdown.MessageLinkResolver(app)
        resolver.resolve(TextView(app), "https://example.com/a")
        val started = org.robolectric.Shadows.shadowOf(app as android.app.Application).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, started.action)
        assertEquals("https://example.com/a", started.data.toString())
    }

    // —— R11 新守卫 ——

    /**
     * 造一个"生效配置与 application 不同"的 Context —— 这正是真机错配态:
     * App 内主题经 AppCompatDelegate 覆盖 **Activity** 的资源,application 资源只跟随系统。
     */
    private fun ctxWithNight(night: Boolean): Context {
        val cfg = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return app.createConfigurationContext(cfg)
    }

    private fun linkColor(sp: Spanned): Int {
        val link = sp.getSpans(0, sp.length, Any::class.java)
            .first { it.javaClass.simpleName == "LinkSpan" } as android.text.style.CharacterStyle
        val paint = android.text.TextPaint()
        link.updateDrawState(paint)
        return paint.color
    }

    /** 行内 code 的底色 —— 用户实际"看不见"的那个像素(Markwon 的 CodeSpan.updateDrawState 会写 paint.bgColor)。 */
    private fun codeBackground(ctx: Context): Int {
        val sp = Markdown.render(ctx, "`inline`")
        val code = sp.getSpans(0, sp.length, Any::class.java)
            .first { it.javaClass.simpleName == "CodeSpan" } as android.text.style.CharacterStyle
        val paint = android.text.TextPaint()
        code.updateDrawState(paint)
        return paint.bgColor
    }

    @Test
    fun markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext() {
        Markdown.resetForTest()
        val night = ctxWithNight(true)
        // 前提守卫(R11 的整个用例意义就在这个错配上;不成立则本用例恒真,必须停下来查 harness)
        assertEquals(
            "前提失效:application 配置应是日间",
            Configuration.UI_MODE_NIGHT_NO,
            app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
        )
        assertNotEquals(
            "前提失效:传入 Context 的 night 覆盖没改变取色,R11 守卫会恒真",
            app.getColor(R.color.colorCodebg),
            night.getColor(R.color.colorCodebg),
        )
        assertEquals(
            "行内 code 底色必须取调用方(夜间)的 colorCodebg",
            night.getColor(R.color.colorCodebg),
            codeBackground(night),
        )
        assertEquals(
            "链接色必须取调用方(夜间)的 colorPrimary",
            night.getColor(R.color.colorPrimary),
            linkColor(Markdown.render(night, "[文案](https://example.com/a)")),
        )
    }

    @Test
    fun markwonRebuildsWhenTheEffectiveUiModeChanges() {
        Markdown.resetForTest()
        val day = ctxWithNight(false)
        val night = ctxWithNight(true)
        assertNotEquals(day.getColor(R.color.colorCodebg), night.getColor(R.color.colorCodebg))
        assertEquals(day.getColor(R.color.colorCodebg), codeBackground(day))
        assertEquals(night.getColor(R.color.colorCodebg), codeBackground(night))
        assertEquals(
            "切回日间必须再次命中日间色:缓存键只能是**生效** uiMode(进程内单例,切主题不杀进程)",
            day.getColor(R.color.colorCodebg),
            codeBackground(day),
        )
    }

    @Test
    fun applicationContextCallersStillFollowTheApplicationConfiguration() {
        Markdown.resetForTest()
        assertEquals(
            "传 applicationContext 的调用方必须仍跟随系统配置(不得为修 R11 而硬编码夜间)",
            app.getColor(R.color.colorCodebg),
            codeBackground(app),
        )
    }
}
