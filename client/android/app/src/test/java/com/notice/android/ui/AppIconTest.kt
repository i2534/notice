package com.notice.android.ui

import android.content.Context
import android.content.res.XmlResourceParser
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * 启动图标守卫(2026-09-20 用户拍板:拿 GitHub notice 的图标, 按本 App 风格微调)。
 *
 * 两条断言都**刻意不依赖** Robolectric 对 AndroidManifest → ApplicationInfo 的映射:
 * robolectric 4.10.3 的 LegacyManifestParser.createPackage() 只填 flags/targetSdkVersion/
 * packageName/processName/className/name/metaData/uid/theme/labelRes/nonLocalizedLabel,
 * **既不填 ApplicationInfo.icon 也不填 roundIcon**(javap 核对;13 个 robolectric jar 中
 * roundIcon 字符串零命中) ⇒ 若用 info.icon 断言, 会与本次改动无关地假红。
 *
 *  1. 两个 mipmap 资源都能取到, 根节点是 <adaptive-icon> 且同时含 background/foreground
 *     —— 钉住"图标确实是自适应图标", 而不是旧那种单层 vector;
 *  2. 源 AndroidManifest.xml 的 icon/roundIcon 指向这两个 mipmap, 且不再引用旧图
 *     —— 钉住"没人把 manifest 改回旧的可绘制资源"。
 *
 * 真机上的最终观感由 Task 6 Step 5 的桌面截图覆盖(本用例只管接线与资源结构)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppIconTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun launcherIconResourcesAreAdaptiveIcons() {
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val parser: XmlResourceParser = ctx.resources.getXml(id)
            val tags = ArrayList<String>()
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) tags += parser.name
            }
            assertEquals("根节点必须是 adaptive-icon, 实际: " + tags, "adaptive-icon", tags.firstOrNull())
            assertTrue(
                "必须同时含 background / foreground 两层, 实际: " + tags,
                tags.contains("background") && tags.contains("foreground"),
            )
        }
    }

    @Test
    fun manifestWiresTheNewLauncherIcons() {
        val text = locateManifest().readText()
        assertTrue("icon 必须指向 @mipmap/ic_launcher", text.contains("android:icon=\"@mipmap/ic_launcher\""))
        assertTrue(
            "roundIcon 必须指向 @mipmap/ic_launcher_round",
            text.contains("android:roundIcon=\"@mipmap/ic_launcher_round\""),
        )
        assertFalse("旧单层 vector 不应再被 manifest 引用", text.contains("ic_launcher_notice"))
    }

    /** 单测 JVM 工作目录是模块目录(client/android/app);兼顾从工程根跑的情况, 向上找三个候选路径。 */
    private fun locateManifest(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .mapNotNull { dir ->
                listOf(
                    "src/main/AndroidManifest.xml",
                    "app/src/main/AndroidManifest.xml",
                    "client/android/app/src/main/AndroidManifest.xml",
                ).map { File(dir, it) }.firstOrNull { it.isFile }
            }
            .firstOrNull()
            ?: error("向上找不到 src/main/AndroidManifest.xml(工作目录: " + File("").absolutePath + ")")
}
