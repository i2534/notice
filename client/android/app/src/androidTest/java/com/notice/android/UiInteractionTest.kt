package com.notice.android

import android.content.Context
import android.os.SystemClock
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.notice.android.data.NoticeConfigStore
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.not
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Espresso **交互测试**(仅本地真机):
 *
 *     make -C client/android ui-test
 *     (等价: rebuild-ui.sh -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true :app:connectedDebugAndroidTest)
 *
 * 警告: 必须带 -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true, 否则 connectedDebugAndroidTest
 *   跑完会**卸载** App 与测试 APK(AGP 默认清理), 真机上的消息库 / 连接配置 / 加密 token 会一并丢失。
 *   Makefile 的 ui-test 目标已内置该参数, 优先用它。
 *
 * 定位 —— 补上"App 内 UI 交互"这一层, 不替代 client/android/e2e/run-e2e.sh:
 *  - run-e2e.sh: 跨进程端到端(broker / MQTT / 通知栏 / token 加密落盘), 用 adb + uiautomator 驱动;
 *  - 本文件: 进程内交互(点击 -> 状态变化 -> 断言), 语义定位 + 自动同步, 不依赖坐标与 sleep。
 *
 * 与其余测试的分工:
 *  - DesignTokenTest(纯 JVM): 设计数值不漂移;
 *  - 本文件: 改动的"行为不变量"不被回退;
 *  - 自绘像素(如卡片左缘竖条)/ 审美版式: 仍需截图与像素取色, Espresso 测不到。
 *
 * 约束:所有用例**非破坏性**(清空消息只走到二次确认弹窗后点"取消"), 并会快照/还原用户偏好。
 * 依赖真实设备, 因此不进 CI(CI 无设备, 与 run-e2e.sh 同理)。
 */
@RunWith(AndroidJUnit4::class)
class UiInteractionTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store: NoticeConfigStore get() = NoticeConfigStore(ctx)

    private var organizeBefore: String = "conv"
    private var notifyBefore: Boolean = true

    @Before
    fun snapshotUserPreferences() {
        organizeBefore = store.loadOrganize()
        notifyBefore = store.loadNotifyEnabled()
    }

    @After
    fun restoreUserPreferences() {
        store.saveOrganize(organizeBefore)
        store.saveNotifyEnabled(notifyBefore)
    }

    /** U7 的不变量:发送栏**默认收起**(只剩右下圆钮),点圆钮才展开,且**不弹键盘**;
     *  展开态切换组织方式不影响(不再随组织方式自动显隐)。 */
    @Test
    fun mainSendBarDefaultsCollapsedAndFabExpands() {
        onView(withId(R.id.convBtn)).perform(click())
        onView(withId(R.id.mainSendBar)).check(matches(not(isDisplayed())))
        onView(withId(R.id.composerFab)).check(matches(isDisplayed()))
        onView(withId(R.id.composerFab)).perform(click())
        onView(withId(R.id.mainSendBar)).check(matches(isDisplayed()))
        // 展开后断言 IME 未可见(给系统一点时间弹出,真弹了就会失败)
        SystemClock.sleep(400)
        activityRule.scenario.onActivity { activity ->
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)!!
            assertFalse("点圆钮不得弹出键盘", insets.isVisible(WindowInsetsCompat.Type.ime()))
        }
        onView(withId(R.id.flatBtn)).perform(click())
        onView(withId(R.id.mainSendBar)).check(matches(isDisplayed()))
    }

    /** G3:发送目标面板可弹出, 选候选 chip 后主界面"发送到"行文案随之更新。 */
    @Test
    fun sendTargetSheetOpensAndPicksCandidate() {
        onView(withId(R.id.flatBtn)).perform(click())
        // U7:发送栏默认收起 ⇒ 先点圆钮展开,targetRow 才可见可点。
        onView(withId(R.id.composerFab)).perform(click())
        onView(withId(R.id.targetRow)).perform(click())
        onView(withText("选择发送目标")).check(matches(isDisplayed()))
        onView(withText("notice/reply")).perform(click())
        onView(withId(R.id.targetRow)).check(matches(withText(containsString("notice/reply"))))
    }

    /** G6:消息通知开关可切换, 且落盘到 NoticeConfigStore.loadNotifyEnabled()。 */
    @Test
    fun notifySwitchTogglesAndPersists() {
        val before = store.loadNotifyEnabled()
        onView(withId(R.id.settingsBtn)).perform(click())
        onView(withId(R.id.notifySwitch)).perform(scrollTo(), click())
        assertEquals("开关点击后应落盘为取反值", !before, store.loadNotifyEnabled())
        onView(withId(R.id.notifySwitch)).perform(scrollTo(), click())
        assertEquals("再次点击应回到原值", before, store.loadNotifyEnabled())
    }

    /** 清空全部消息必须二次确认; 点"取消"不改变本地条数(非破坏性)。 */
    @Test
    fun clearAllRequiresConfirmationAndCancelKeepsData() {
        onView(withId(R.id.settingsBtn)).perform(click())
        val before = readStorageRow()
        onView(withText("清空全部消息")).perform(scrollTo(), click())
        onView(withText("将删除本地全部消息记录，删除后不会再从服务端补回。确定？"))
            .check(matches(isDisplayed()))
        onView(withText("取消")).perform(click())
        assertEquals("取消后本地条数不应变化", before, readStorageRow())
    }

    /** 读设置页"本地存储:当前 N 条 / 上限 500 条…"那一行文本, 作为本地条数的代理。 */
    private fun readStorageRow(): String {
        var got = ""
        onView(withText(containsString("本地存储:当前"))).perform(scrollTo()).check { view, e ->
            if (e != null) throw e
            got = (view as TextView).text.toString()
        }
        return got
    }
}
