package com.notice.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.notice.android.BuildConfig
import com.notice.android.R
import com.notice.android.ui.about.AboutNotices

/**
 * 「关于」页(U4):版本 + 开源许可(MIT 全文)+ 构建期生成的第三方依赖清单 + 素材署名。
 *
 * **整屏新页面 ⇒ 必须自己接 insets**:[WindowInsetPadding.padRoot] 见 client/AGENTS.md §11,
 * 否则顶栏会压进状态栏/刘海、底部内容压进导航栏。
 *
 * 设置页的两个入口(开源许可 / 第三方组件)都进本页,经 [EXTRA_FOCUS] 直接滚到对应小节。
 */
class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        // edge-to-edge(targetSdk=35)下系统栏/刘海会盖住内容;非 edge-to-edge 机型收到 0,严格 no-op。
        WindowInsetPadding.padRoot(findViewById(R.id.aboutRoot))

        findViewById<TextView>(R.id.aboutBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.aboutVersion).text = getString(
            R.string.about_version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )
        findViewById<TextView>(R.id.aboutRepoUrl).setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.about_repo_url))))
            }
        }

        // 许可全文 = res/raw 里的根 LICENSE(MIT);读不到给明确文案,不留白页。
        findViewById<TextView>(R.id.aboutLicense).text =
            readRaw(R.raw.notice_license).ifBlank { getString(R.string.about_read_failed) }

        // 第三方清单 = generateThirdPartyNotices 的产物(经 AGP assets 接线落在 assets 根)。
        // 解析后重排(sort by name)再渲染,页面与单测里 AboutNotices.parse/render 走同一条路径。
        findViewById<TextView>(R.id.aboutThirdParty).text =
            readAsset(ASSET_THIRD_PARTY)
                .takeIf { it.isNotBlank() }
                ?.let { AboutNotices.render(AboutNotices.parse(it)) }
                ?: getString(R.string.about_third_party_empty)

        // 素材署名以 res/raw 的手工文本为**唯一来源**;读不到时与上面许可全文同款,回落明确文案
        // (不再往 Kotlin 常量里再存一份 —— 单一来源,改一处不会漏一处)。
        findViewById<TextView>(R.id.aboutManual).text =
            readRaw(R.raw.about_manual_notices).ifBlank { getString(R.string.about_notices_read_failed) }

        scrollToRequestedSection()
    }

    /**
     * 设置页两个入口分别定位到许可 / 第三方小节;不带 focus 时停在页首。
     *
     * 用 OnPreDrawListener 而不是 View.post:onCreate 里 post 出去的可执行体通常**早于首帧布局**执行,
     * 那时 section.top 恒为 0(会静默不滚动);OnPreDraw 保证布局完成后再取 top。
     */
    private fun scrollToRequestedSection() {
        val targetId = when (intent.getStringExtra(EXTRA_FOCUS)) {
            FOCUS_LICENSE -> R.id.aboutLicenseSection
            FOCUS_THIRD_PARTY -> R.id.aboutThirdPartySection
            else -> return
        }
        val scroll = findViewById<View>(R.id.aboutScroll)
        val section = findViewById<View>(targetId)
        scroll.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    scroll.viewTreeObserver.removeOnPreDrawListener(this)
                    scroll.scrollTo(0, section.top)
                    return true
                }
            },
        )
    }

    private fun readRaw(id: Int): String = runCatching {
        resources.openRawResource(id).bufferedReader().use { it.readText() }
    }.getOrElse { "" }

    private fun readAsset(name: String): String = runCatching {
        assets.open(name).bufferedReader().use { it.readText() }
    }.getOrElse { "" }

    companion object {
        /** 打开时定位到哪个小节;缺省不滚动。 */
        const val EXTRA_FOCUS = "focus"
        const val FOCUS_LICENSE = "license"
        const val FOCUS_THIRD_PARTY = "third_party"

        /** 构建期生成物经 AGP assets 接线后位于 assets 根(见 app/build.gradle.kts)。 */
        const val ASSET_THIRD_PARTY = "third_party_notices.txt"
    }
}
