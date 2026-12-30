package com.notice.android.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 新增的 Markdown/资源 token 取值与设计稿 CSS 一致(纯文本比对,不需要 Robolectric)。
 *
 * 注意:本测试钉的是**字面量期望值**(值来自 mockup,但不解析 mockup 文件);真解析 mockup CSS
 * 并在漂移时报红的是 DesignTokenTest。
 */
class MarkdownTokenTest {
    // System.getProperty 返回 String?(可能为 null),对齐 DesignTokenTest.kt:39 的 `?: "."` 写法,消掉类型告警。
    private val root: File = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
        .first { File(it, "docs/superpowers/design/notice-android-ui-mockup-b.html").exists() }

    private fun dimen(name: String): String =
        File(root, "client/android/app/src/main/res/values/md_dimens.xml").readText()
            .lineSequence().first { it.contains("name=\"$name\"") }
            .substringAfter(">").substringBefore("<").trim()

    @Test
    fun placeholderTokensMatchMockup() {
        // mockup .md .img{height:90px;border-radius:10px;font-size:12px;margin-top:6px}
        assertEquals("90dp", dimen("md_img_h"))
        assertEquals("10dp", dimen("md_img_radius"))
        assertEquals("6dp", dimen("md_img_gap"))
        assertEquals("12sp", dimen("md_img_label"))
        // D3:真图高度上限(设计稿未定义,记为暂定值)
        assertEquals("240dp", dimen("md_img_max_h"))
    }

    @Test
    fun markdownTextTokensMatchMockup() {
        // mockup .md code{font-size:12.5px} / .quote{border-left:3px solid;padding-left:8px}
        assertEquals("12.5sp", dimen("md_code_text"))
        assertEquals("3dp", dimen("md_quote_width"))
        assertEquals("8dp", dimen("md_quote_pad"))
    }

    @Test
    fun placeholderGradientIsLiteralFromMockup() {
        val colors = File(root, "client/android/app/src/main/res/values/md_colors.xml").readText()
        assertTrue(colors.contains("<color name=\"md_img_from\">#CFE0F5</color>"))
        assertTrue(colors.contains("<color name=\"md_img_to\">#E7D8F5</color>"))
        // 设计稿是字面量色,不随主题变 => 不得出现在 values-night
        assertTrue(File(root, "client/android/app/src/main/res/values-night/md_colors.xml").exists().not())
    }
}
