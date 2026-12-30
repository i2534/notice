package com.notice.android.ui

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.MainActivity
import com.notice.android.NoticeApp
import com.notice.android.R
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U5 / U7 **组合守卫**(整支评审 I2 补齐,2026-09-24)。
 *
 * 背景:spec §3 U5 与 §8 验收 4 明写的返回路径是
 * 「会话式 → 开会话 → 开消息 → 返回一次 → 消息详情已隐藏且会话详情仍可见 → 再返回 → 回到列表」,
 * 并覆盖「单列表一次返回即回列表」与「无栈时返回退出 App」。此前 332 例里没有任何用例
 * 跑过 [MainActivity] 的**真实注册顺序 + dismissTransient 组合** —— 把 register(detailView)
 * 挪到 settings 之后、或把 dismissTransient 的 when 分支写错,全量仍绿。
 *
 * 本用例用 Robolectric **真启动 MainActivity**(生产注册顺序、生产
 * [androidx.activity.OnBackPressedDispatcher] 返回路径),只把进程级 repository 换成
 * 内存 Room + NoopKernelClient(与 androidTest 的 InjectedMessageUiTest 同款接缝),
 * 因此不触达 JNA/native/网络。
 *
 * 「开会话 / 开消息」通过反射调用 MainActivity 的 private [openConversation]/[openMessage]/
 * [toggleSettings] —— 它们就是三个点击监听器**直接调用**的生产方法(见 MainActivity
 * 的 SessionListAdapter/MessageAdapter/settingsBtn 接线),反射只跳过「产生点击」这一步,
 * 不绕过任何导航逻辑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainActivityBackNavigationGuardTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase

    @Before
    fun installFakeRepository() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(app, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = app,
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

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

    // ---- 生产入口(点击监听器直接调用的 private 方法) ----

    private fun MainActivity.openConversation(topic: String) = callPrivate("openConversation", topic)

    private fun MainActivity.openMessage(id: String) = callPrivate("openMessage", id)

    private fun MainActivity.toggleSettings() = callPrivate0("toggleSettings")

    private fun MainActivity.callPrivate(name: String, arg: String) {
        MainActivity::class.java.getDeclaredMethod(name, String::class.java).apply {
            isAccessible = true
            invoke(this@callPrivate, arg)
        }
    }

    private fun MainActivity.callPrivate0(name: String) {
        MainActivity::class.java.getDeclaredMethod(name).apply {
            isAccessible = true
            invoke(this@callPrivate0)
        }
    }

    /** 返回键走生产路径:[androidx.activity.OnBackPressedDispatcher]。 */
    private fun MainActivity.back() {
        onBackPressedDispatcher.onBackPressed()
    }

    /** 消息详情覆盖层由 addContentView 挂到 android.R.id.content 下(生产挂载点)。 */
    private fun MainActivity.messageOverlay(): MessageDetailView? {
        val content = findViewById<ViewGroup>(android.R.id.content)
        for (i in 0 until content.childCount) {
            (content.getChildAt(i) as? MessageDetailView)?.let { return it }
        }
        return null
    }

    @Test
    fun conversationToMessage_backOnceHidesMessageKeepsConversation_backAgainReturnsToList() {
        val activity = launch()
        val detail = activity.findViewById<View>(R.id.conversationDetail)
        assertEquals("初始应在列表态", View.GONE, detail.visibility)

        // 会话式:开会话 → 开消息
        activity.openConversation("notice")
        assertEquals("开会话后会话详情必须可见", View.VISIBLE, detail.visibility)
        activity.openMessage("m-1")
        val overlay = activity.messageOverlay()
        assertNotNull("openMessage 必须把消息详情覆盖层挂到 content 下", overlay)
        assertEquals(View.VISIBLE, overlay!!.visibility)

        // 返回一次:关消息详情,会话详情**必须仍可见**(U5 核心 bug)
        activity.back()
        assertEquals("返回一次:消息详情必须隐藏", View.GONE, overlay.visibility)
        assertEquals("返回一次:被压住的会话详情必须仍可见(U5 核心 bug)", View.VISIBLE, detail.visibility)

        // 再返回:会话详情关闭 → 回到列表
        activity.back()
        assertEquals("再返回:会话详情隐藏,回到列表", View.GONE, detail.visibility)
        assertFalse("列表态第三次返回前不得结束", activity.isFinishing)

        // 无栈时返回:走系统默认(退出 App)
        activity.back()
        assertTrue("无栈时返回必须走系统默认行为(退出)", activity.isFinishing)
    }

    @Test
    fun singleList_backOnceHidesMessageAndStaysInList() {
        val activity = launch()
        val detail = activity.findViewById<View>(R.id.conversationDetail)

        // 单列表路径:直接开消息(没有会话详情这一层)
        activity.openMessage("m-1")
        val overlay = activity.messageOverlay()
        assertNotNull(overlay)

        activity.back()
        assertEquals("单列表:一次返回即关掉消息详情", View.GONE, overlay!!.visibility)
        assertEquals(View.GONE, detail.visibility)
        assertFalse("单列表一次返回后不得退出 App", activity.isFinishing)
    }

    @Test
    fun expandBothComposers_backConsumesMainBeforeConv() {
        val activity = launch()
        activity.openConversation("notice")
        val mainBar = activity.findViewById<View>(R.id.mainSendBar)
        val convBar = activity.findViewById<View>(R.id.convSendBar)

        // 两个发送栏各自展开(生产点击路径:圆钮 = expand)
        activity.findViewById<View>(R.id.composerFab).performClick()
        activity.findViewById<View>(R.id.convComposerFab).performClick()
        assertEquals(View.VISIBLE, mainBar.visibility)
        assertEquals(View.VISIBLE, convBar.visibility)

        activity.back()
        // dismissTransient 的 when 必须 MAIN 先于 CONV:先收主栏,会话详情栏保持展开
        assertEquals("dismissTransient 必须先消费 MAIN 分支", View.GONE, mainBar.visibility)
        assertEquals("MAIN 被消费时不得顺带收起 CONV 发送栏", View.VISIBLE, convBar.visibility)
        assertEquals(
            "transient 消费后不得关闭更下层的会话详情",
            View.VISIBLE,
            activity.findViewById<View>(R.id.conversationDetail).visibility,
        )
    }

    @Test
    fun rotationRestoredDraftIsNotOverwrittenOnExpand() {
        val activity = launch()
        val input = activity.findViewById<EditText>(R.id.contentInput)
        // 模拟配置变更:onCreate 已把空输入框读成空 draft,随后系统在 onRestoreInstanceState
        // 恢复 EditText 文本 —— 此时再展开,不得用空 draft 覆盖恢复的草稿(D3)。
        input.setText("旋转前没发完的半句话")
        activity.findViewById<View>(R.id.composerFab).performClick()
        assertEquals(
            "展开不得用空 draft 覆盖系统恢复的草稿",
            "旋转前没发完的半句话",
            input.text.toString(),
        )
    }

    @Test
    fun settingsAreRegisteredAboveConversationDetail() {
        val activity = launch()
        val detail = activity.findViewById<View>(R.id.conversationDetail)
        activity.openConversation("notice")
        val root = detail.parent as ViewGroup
        val before = root.childCount

        activity.toggleSettings()
        assertEquals("设置页应作为新子 View 追加到 root", before + 1, root.childCount)
        val settings = root.getChildAt(root.childCount - 1)
        assertEquals(View.VISIBLE, settings.visibility)
        assertEquals(View.VISIBLE, detail.visibility)

        // 设置页在会话详情之上 ⇒ 返回应先关设置页
        activity.back()
        assertEquals("返回应先关栈顶设置页", View.GONE, settings.visibility)
        assertEquals("被压住的会话详情必须保持可见", View.VISIBLE, detail.visibility)

        // 再返回才关会话详情
        activity.back()
        assertEquals(View.GONE, detail.visibility)
    }
}
