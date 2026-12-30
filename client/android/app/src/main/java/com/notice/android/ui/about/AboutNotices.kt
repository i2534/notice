package com.notice.android.ui.about

/** 第三方依赖条目(构建期生成,见 app/build.gradle.kts 的 generateThirdPartyNotices)。 */
data class ThirdPartyNotice(val name: String, val version: String, val license: String)

/**
 * 「关于」页里的依赖/许可文本处理(U4)。
 *
 * 生成格式(每两条一行,便于人读与测试):
 *   group:artifact:version
 *     license: <SPDX 名或原名, 取不到时回落 "见项目主页">
 */
object AboutNotices {

    // 素材声明的**唯一来源** = res/raw/about_manual_notices.txt(页面直接读它,空白才回落
    // @string/about_read_failed)。此前这里另存一份 MANUAL_ATTRIBUTIONS,与 raw 各存一份、改一处漏一处,
    // 且「见下方」指向了并不存在的清单;2026-09-25 删除常量、改指向「上方『第三方组件』」。

    fun parse(text: String): List<ThirdPartyNotice> {
        val out = mutableListOf<ThirdPartyNotice>()
        var current: Pair<String, String>? = null
        text.lineSequence().forEach { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> Unit
                t.startsWith("license:") -> current?.let { (name, ver) ->
                    out += ThirdPartyNotice(name, ver, t.removePrefix("license:").trim())
                }
                else -> {
                    val parts = t.split(":")
                    if (parts.size >= 3) {
                        current = (parts[0] + ":" + parts[1]) to parts[2]
                    } else {
                        current = t to ""
                    }
                }
            }
        }
        return out
    }

    fun render(list: List<ThirdPartyNotice>): String =
        list.sortedBy { it.name }.joinToString("\n") { it.name + ":" + it.version + "\n  license: " + it.license }
}
