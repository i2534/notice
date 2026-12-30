package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * U6 守卫:
 *  1) 工具图标一律矢量 —— 相关源码/布局里不得再有 emoji;
 *  2) 被引用的图标资源必须真实存在且是矢量。
 * 会话头像(TopicEmoji)与附件托盘按 spec §1 非目标,不在扫描范围内。
 */
class IconWiringTest {

    /**
     * emoji 判定。**必须用 codePoints()**:`String.any{}` 迭代的是 UTF-16 码元,
     * 而 🧩(U+1F9E9)/🎨(U+1F3A8)/🔔(U+1F514) 等经代理对编码,码元是 0xD83E/0xD83C/0xD83D,
     * 永远落在 0x1F300+ 之外 ⇒ 用 any{} 会**漏掉它最该抓的那批**(实测确认为假阴性)。
     */
    private fun hasEmoji(text: String): Boolean =
        text.codePoints().anyMatch { v ->
            (v in 0x1F300..0x1FAFF) || (v in 0x2600..0x27BF) || (v in 0x2B00..0x2BFF)
        }

    private fun textOf(rel: String): String = locate(rel).readText()

    @Test
    fun noEmojiLeftInToolIconSources() {
        val files = listOf(
            "src/main/java/com/notice/android/MainActivity.kt",
            "src/main/java/com/notice/android/ui/SettingsRows.kt",
            "src/main/java/com/notice/android/ui/settings/ConnectionField.kt",
            "src/main/java/com/notice/android/ui/LogsActivity.kt",
            "src/main/res/layout/activity_main.xml",
            "src/main/res/layout/activity_logs.xml",
            "src/main/res/layout/view_conversation_detail.xml",
        )
        val offenders = files.filter { hasEmoji(textOf(it)) }
        assertEquals("这些文件仍含 emoji 工具图标: " + offenders, emptyList<String>(), offenders)
    }

    /**
     * 显式排除(按 spec §1 非目标裁定,不是漏扫):
     *  - `ui/TopicEmoji.kt`:会话头像,是**内容身份标识**不是工具图标;
     *  - `ui/AttachTrayView.kt` 与 `strings.xml` 的 `md_audio_label`/`md_file_label`(🎙/📄):附件托盘与消息内容标签;
     *  - `ui/SendToPicker.kt:80` 的 `✕`(U+2715):关闭按钮的字形符号(不是 emoji),且不在本测试扫描清单内。
     * 若将来要把它们也矢量化,先改 spec §1/§3 U6 的范围,再往 files 里加。
     */
    @Test
    fun excludedSourcesAreDocumented() {
        listOf("src/main/java/com/notice/android/ui/TopicEmoji.kt").forEach {
            assertTrue("非目标文件应存在(防止清单过期): " + it, locate(it).isFile)
        }
    }

    /** R9/spec §4:monochrome 层"接线"此前无正向断言 —— 删掉 <monochrome> 不会红。 */
    @Test
    fun bothMipmapsWireMonochromeLayer() {
        listOf("ic_launcher.xml", "ic_launcher_round.xml").forEach { n ->
            val t = textOf("src/main/res/mipmap-anydpi-v26/" + n)
            assertTrue(n + " 未挂 <monochrome> 层", t.contains("<monochrome"))
            assertTrue(n + " monochrome 未指向 ic_launcher_monochrome", t.contains("@drawable/ic_launcher_monochrome"))
        }
    }

    @Test
    fun everyMaterialIconIsAVector() {
        val names = listOf(
            "settings", "dns", "public", "key", "podcasts", "view_list", "palette", "bolt",
            "battery_full", "delete", "description", "notifications", "rocket_launch",
            "calendar_month", "content_copy", "share", "chat_bubble", "expand_more",
        )
        names.forEach { n ->
            val f = locate("src/main/res/drawable/ic_ms_" + n + ".xml")
            val t = f.readText()
            assertTrue("ic_ms_" + n + " 不是矢量", t.contains("<vector"))
            assertTrue("ic_ms_" + n + " 缺 viewport", t.contains("android:viewportWidth"))
            assertTrue("ic_ms_" + n + " 必须单色填充(否则无法 tint)", t.contains("fillColor=\"#FF000000\""))
        }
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
