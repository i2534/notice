package com.notice.android.ui.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AboutNoticesTest {

    @Test
    fun parsesGroupedNotices() {
        val text = """
            androidx.fragment:fragment:1.5.4
              license: The Apache Software License, Version 2.0
            com.squareup.okio:okio:3.6.0
              license: 见项目主页
        """.trimIndent()
        val list = AboutNotices.parse(text)
        assertEquals(2, list.size)
        assertEquals("androidx.fragment:fragment", list[0].name)
        assertEquals("1.5.4", list[0].version)
        assertEquals("The Apache Software License, Version 2.0", list[0].license)
        assertEquals("见项目主页", list[1].license)
    }

    @Test
    fun renderIsStableAndSorted() {
        val list = listOf(
            ThirdPartyNotice("b:b", "2", "MIT"),
            ThirdPartyNotice("a:a", "1", "Apache-2.0"),
        )
        val out = AboutNotices.render(list)
        assertTrue(out.indexOf("a:a") < out.indexOf("b:b"))
    }

    /**
     * 素材声明的**唯一来源**是 `res/raw/about_manual_notices.txt`(页面直接读它,读不到才回落
     * `@string/about_read_failed`)—— 因此这里读同一个 raw 文件断言,而不是断言一份会与文案漂移的
     * Kotlin 常量(旧的 `AboutNotices.MANUAL_ATTRIBUTIONS` 已删除)。
     */
    @Test
    fun manualAttributionsCoverBundledAssets() {
        // spec U6 要求:Material Symbols 需在「关于」页署名;U1 的图标为自绘矢量,不额外署名。
        val text = locate("src/main/res/raw/about_manual_notices.txt").readText()
        assertTrue(
            "素材声明需署名 Material Symbols 并注明 Apache License 2.0",
            text.contains("Material Symbols") && text.contains("Apache License 2.0"),
        )
        // K90 真机实测:小节真实顺序是 开源许可 → 第三方组件 → 素材声明 ⇒ 「见下方」永远什么都没有。
        assertFalse("素材声明不得再指向不存在的「见下方」清单", text.contains("见下方"))
        // 正向断言(复核 Minor 5):文案必须真的指向存在的「上方『第三方组件』」,只断言"不含见下方"抓不住换个错的指代。
        assertTrue(
            "素材声明须正向指向位于其上方的「第三方组件」小节",
            text.contains("上方") && text.contains("第三方组件"),
        )
    }

    /** 单测 JVM 工作目录是模块目录(client/android/app)。 */
    private fun locate(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir.parentFile
        }
        error("向上找不到 " + rel)
    }
}
