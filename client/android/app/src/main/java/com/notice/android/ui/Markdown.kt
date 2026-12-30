package com.notice.android.ui

import android.content.Context
import android.content.res.Configuration
import android.text.Spanned
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import com.notice.android.ui.markdown.BareUrlLinker
import com.notice.android.ui.markdown.DesignMarkdownTheme
import com.notice.android.ui.markdown.DesignSpans
import com.notice.android.ui.markdown.MarkdownNormalizer
import com.notice.android.ui.markdown.MessageLinkResolver
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory

/**
 * Markwon 单例(Task 8 接线)。
 *
 * - 只用 **Application 派生的** Context 构造(`ctx.applicationContext.createConfigurationContext(生效配置)`,
 *   见下条;**不持有 Activity**):Markwon 会长期持有它,绝不能是 Activity(Task 5 评审同款约束);
 * - **按「生效主题」缓存/重建**(R11,2026-09-26 订正旧注释):Markwon 构建时就把 @color 解析成 int,
 *   而 App 内切主题走 AppCompatDelegate.setDefaultNightMode(只重建 Activity、不杀进程)⇒ 缓存必须按
 *   调用方 Context 的生效 uiMode 失效。**旧实现取的是 applicationContext 的 uiMode** —— 它只跟随系统,
 *   于是"App 内主题 ≠ 系统主题"时,Markwon 与正文各用一套色板(真机双向实测,见台账 §1.11 R11)。
 * - A2 起图片由 MessageBodyView 以块级 View 承载,本实例只负责**文本段**(样式/链接/引用/代码),
 *   不再注册任何图片 span factory,也没有内联 AsyncDrawable 需要调度。
 */
object Markdown {

    @Volatile
    private var cachedUiMode: Int = -1

    @Volatile
    private var cached: Markwon? = null

    @VisibleForTesting
    fun resetForTest() {
        cached = null
        cachedUiMode = -1
    }

    private fun markwon(ctx: Context): Markwon {
        // R11:颜色必须按**调用方 Context 的生效配置**解析,不能用 applicationContext ——
        // App 内主题经 AppCompatDelegate.setDefaultNightMode 施加在 **Activity** 的资源覆盖上
        // (appcompat 1.7.0:attachBaseContext2 对 ContextThemeWrapper 走 applyOverrideConfiguration),
        // application context 的 uiMode 只跟随系统。真机实测:两者不一致时 Markwon 侧取一套色板、
        // 正文 TextView 侧(用 Activity 上下文取 onSurface)取另一套 ⇒ 行内 code 变成
        // 夜间底 #262B34 + 日间字 #1C1F26(对比度 1.16:1)或反过来(1.05:1),文字看不见。
        val effective = ctx.resources.configuration
        val uiMode = effective.uiMode and Configuration.UI_MODE_NIGHT_MASK
        cached?.let { if (cachedUiMode == uiMode) return it }
        return synchronized(this) {
            cached?.let { if (cachedUiMode == uiMode) return it }
            // 用 createConfigurationContext(生效配置) 而不是直接持有 ctx:产出的是
            // "Application 级 Resources + 覆盖配置"的 Context,不持有 Activity ⇒ 进程内单例长期缓存
            // 不会泄漏 Activity(与原先用 applicationContext 同样的安全性),同时色板跟随 App 内设置。
            // Markwon core 全程不读 Theme/?attr/(只用 getColor + resources)⇒ 丢 AppCompat 主题不影响取色。
            val themed = ctx.applicationContext.createConfigurationContext(effective)
            val built = Markwon.builder(themed)
                .usePlugin(DesignMarkdownTheme(themed))
                .usePlugin(LinkResolverPlugin(themed))
                .usePlugin(BlockQuotePlugin(themed))
                .build()
            cached = built
            cachedUiMode = uiMode
            built
        }
    }

    /** 渲染为 Spanned(不绑定任何 View):内容先过规范化管线。 */
    fun render(ctx: Context, content: String): Spanned = markwon(ctx).toMarkdown(normalize(content))

    /**
     * 渲染**已归一化**的文本段(A2-1 切分器产出的 [MessageSegment.Text])。
     * 不再做 htmlToMarkdown / BareUrlLinker(切分器已做过);A2 下图片是块级 View,
     * 没有内联 AsyncDrawable 需要调度。
     */
    fun applyNormalized(tv: TextView, normalized: String) {
        val m = markwon(tv.context)
        m.setParsedMarkdown(tv, m.toMarkdown(normalized))
    }

    /**
     * 归一化管线:HTML → Markdown + 裸 URL 包 autolink。
     * A2-3 的渲染点要写 `MessageSegmenter.split(Markdown.normalize(content))`(A2-3 的写作用域
     * 不含本文件),故这里由 private 改为 public。
     */
    fun normalize(src: String): String = BareUrlLinker.link(MarkdownNormalizer.normalize(src))

    private class LinkResolverPlugin(private val ctx: Context) : AbstractMarkwonPlugin() {
        override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
            builder.linkResolver(MessageLinkResolver(ctx))
        }
    }

    private class BlockQuotePlugin(private val ctx: Context) : AbstractMarkwonPlugin() {
        override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
            DesignSpans.install(builder, ctx)
        }
    }
}
