package com.notice.android.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * I1 守卫(spec §3 U7 交互表):抓手条**点按区域不小于 32dp 高**。
 *
 * 收起标记(向下的 chevron)本身只有 18dp(@dimen/composer_chevron),若把监听直接挂在它身上,
 * 点按区偏小(评审曾指出的 4dp 点按区问题)。实现把 18dp 图标包进 32dp 透明容器、监听挂容器 ⇒
 * 这里断言「MainActivity 挂监听的那个 id」的**布局高度 ≥ 32dp**,两块布局都要覆盖。
 *
 * 阈值 32dp 是 spec 的验收数字,这里按 density 换算成 px 后比较(不依赖具体 token 名)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ComposerGrabberTouchTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun assertTapAreaAtLeast32dp(root: View, id: Int, where: String) {
        val grabber = root.findViewById<View>(id)
        val minPx = (32 * ctx.resources.displayMetrics.density).toInt()
        assertTrue(
            where + " 抓手点按区高度 " + grabber.layoutParams.height + "px < 32dp(" + minPx + "px);" +
                " spec §3 U7 要求点按区域不小于 32dp 高",
            grabber.layoutParams.height >= minPx,
        )
    }

    @Test
    fun mainGrabberTapAreaAtLeast32dp() {
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null, false)
        assertTapAreaAtLeast32dp(root, R.id.composerGrabber, "主界面")
    }

    @Test
    fun conversationDetailGrabberTapAreaAtLeast32dp() {
        val root = LayoutInflater.from(ctx).inflate(R.layout.view_conversation_detail, null, false)
        assertTapAreaAtLeast32dp(root, R.id.convComposerGrabber, "会话详情")
    }
}
