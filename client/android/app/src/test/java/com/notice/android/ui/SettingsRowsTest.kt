package com.notice.android.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.MainActivity
import com.notice.android.NoticeApp
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.data.PrefsFreezeStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.Calendar

/**
 * 设置页行模型(U2, 纯函数)+ G3(状态行 / 白名单自检 / 文案 / 跳转)+ D3-C3 接线守卫。
 *
 * G3 的三条**诚实口径**在此钉死(改坏任一条即红):
 *  1. 状态行逐字匹配 spec §5.3 —— 时长取 `FreezeStats.lastGapMs`、时刻取 `lastResumeAtMs`
 *     (不得写成「X 分钟前」);
 *  2. 白名单自检只展示 是否读到 / 原值 / 实测状态;**禁止**「已加入 ⇒ 不会冻结」的推断;
 *  3. 文案按实测/未实测标注(含「开机 6 分钟无进程」这类实测结论)。
 *
 * 末例走**生产 MainActivity.onCreate** 的 backlog Toast 收集器(内存 Room + NoopKernelClient 接缝,
 * 与 MainActivityExactAlarmGuideTest 同款),断言 D3-C3 的「同日一次 + 抑制仍消费」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsRowsTest {

    @Test
    fun displayRows_haveNoSubtitle_andCarryExplicitAction() {
        val rows = SettingsRows.displayRows(Organize.CONV, ThemeMode.SYSTEM)
        assertEquals(2, rows.size)

        val organize = rows[0] as SettingsRow.Segment
        val theme = rows[1] as SettingsRow.Segment

        // U2 裁定:副标题删掉 —— 它把右侧分段选项逐字又列了一遍
        assertNull("组织方式行不得带副标题", organize.subtitle)
        assertNull("主题行不得带副标题", theme.subtitle)

        // 分派改为显式 action(原先按标题字符串分派, 改文案会静默改坏功能)
        assertEquals(SegmentAction.ORGANIZE, organize.action)
        assertEquals(SegmentAction.THEME, theme.action)

        assertEquals("消息组织方式", organize.title)
        assertEquals(listOf("会话列表", "单列表"), organize.options)
        assertEquals("主题", theme.title)
        assertEquals(listOf("浅色", "深色", "跟随系统"), theme.options)
        assertEquals(Organize.CONV.ordinal, organize.selectedIndex)
        assertEquals(ThemeMode.SYSTEM.ordinal, theme.selectedIndex)
    }

    /**
     * G3 加行后的行数与下标(新顺序:状态 / 自检 / 自启 / 电池 / 省电 / 加锁 / 存储 / 清空 / 日志)。
     * 原为 5 行、存储在下标 2、Action 在 0/1/3/4 —— 加行后必须整体重算,否则本 task 交付即红。
     */
    @Test
    fun deviceRows_keepExistingCopyAndRouteEachAction() {
        var app = 0
        var battery = 0
        var power = 0
        var clear = 0
        var logs = 0
        val rows = SettingsRows.deviceRows(
            messageCount = 42,
            freezeStatus = "后台冻结:近 24h 0 次 · 上次挂起 - · 上次补回 0 条",
            whitelistStatus = "系统白名单自检",
            onAppDetails = { app++ },
            onBattery = { battery++ },
            onPowerSettings = { power++ },
            onClearAll = { clear++ },
            onLogs = { logs++ },
        )
        assertEquals(9, rows.size)
        assertEquals(
            "状态行必须在设备组",
            "后台冻结:近 24h 0 次 · 上次挂起 - · 上次补回 0 条",
            (rows[0] as SettingsRow.Info).text,
        )
        assertEquals("白名单自检行必须在设备组", "系统白名单自检", (rows[1] as SettingsRow.Info).text)
        assertEquals(
            "本地存储:当前 42 条 / 上限 500 条(Room 自动清理最旧)",
            (rows[6] as SettingsRow.Info).text,
        )

        listOf(2, 3, 4, 7, 8).forEach { i -> (rows[i] as SettingsRow.Action).onClick() }
        assertEquals(1, app)
        assertEquals(1, battery)
        assertEquals(1, power)
        assertEquals(1, clear)
        assertEquals(1, logs)
    }

    /** G3 文案修订:补「省电策略 → 无限制」「最近任务加锁」,并全部按实测/未实测标注。 */
    @Test
    fun deviceCopyUsesMeasuredWordingAndNeverPromisesNoFreeze() {
        val rows = SettingsRows.deviceRows(0, "s", "w", {}, {}, {}, {}, {})
        val titles = rows.filterIsInstance<SettingsRow.Action>().map { it.title }
        assertTrue("必须补「省电策略 → 无限制」", "省电策略 → 无限制" in titles)

        val copy = buildString {
            rows.forEach { r ->
                when (r) {
                    is SettingsRow.Info -> append(r.text).append('\n')
                    is SettingsRow.Action -> append(r.title).append('\n').append(r.subtitle ?: "").append('\n')
                    else -> Unit
                }
            }
        }
        assertTrue("忽略电池优化必须改实测口径", copy.contains("已加入仍实测被冻结"))
        assertTrue("省电策略必须标注实测未阻止冻结", copy.contains("实测未阻止冻结"))
        assertTrue("最近任务加锁必须标注未实测", copy.contains("最近任务加锁:未实测"))
        assertTrue("自启动必须标注未授权时开机 6 分钟无进程", copy.contains("开机 6 分钟无进程"))
        assertFalse("不得出现「已加入 ⇒ 不会冻结」的推断措辞", copy.contains("不会冻结"))
    }

    /** G3 状态行:逐字匹配 spec §5.3 的示例格式(时长是毫秒差,时刻是 MM-dd HH:mm)。 */
    @Test
    fun freezeStatusTextMatchesSpecWording() {
        val cal = Calendar.getInstance()
        cal.set(2026, Calendar.OCTOBER, 8, 8, 3, 0)
        cal.set(Calendar.MILLISECOND, 0)
        assertEquals(
            "后台冻结:近 24h 12 次 · 上次挂起 96 分钟(10-08 08:03) · 上次补回 2 条",
            SettingsRows.freezeStatusText(12, 96L * 60_000L, cal.timeInMillis, 2),
        )
    }

    /** 无记录(全新安装)时不得崩,也不能编造时刻。 */
    @Test
    fun freezeStatusTextFallsBackWhenNoRecord() {
        assertEquals(
            "后台冻结:近 24h 0 次 · 上次挂起 - · 上次补回 0 条",
            SettingsRows.freezeStatusText(0, 0L, 0L, 0),
        )
        assertEquals(
            "后台冻结:近 24h 1 次 · 上次挂起 5 分钟(-) · 上次补回 0 条",
            SettingsRows.freezeStatusText(1, 5L * 60_000L, 0L, 0),
        )
    }

    /** G3 白名单自检:展示 是否读到 / 原值 / 实测状态,且不得出现免冻推断。 */
    @Test
    fun whitelistSelfCheckShowsReadStateRawValueAndMeasuredStatus() {
        val text = SettingsRows.whitelistSelfCheckText(
            mapOf(
                SettingsRows.KEY_PERF_PROC_PROTECT_LIST to "com.notice.android",
                SettingsRows.KEY_POWER_PROC_WHITE_LIST to null,
                SettingsRows.KEY_POWER_ALARM_WHITE_LIST to "com.android.providers.calendar, myapplication",
                SettingsRows.KEY_CLOUD_MEMORY_FREEZE_WHITELIST to "",
            )
        )
        assertTrue("必须展示原值", text.contains("perf_proc_protect_list[实测无效]: 原值 com.notice.android"))
        assertTrue("读不到必须写「未读到」", text.contains("power_proc_white_list[不可判]: 未读到"))
        assertTrue("空值不得伪装成未读到", text.contains("cloud_memory_freeze_whitelist[不可判]: 原值 (空)"))
        assertTrue("带空格原值必须整条展示", text.contains("com.android.providers.calendar, myapplication"))
        assertTrue("必须带「不代表免冻」声明", text.contains("不代表免冻"))
        assertFalse("不得出现「已加入 ⇒ 不会冻结」的推断", text.contains("不会冻结"))
        assertEquals("未在实测清单里的键一律未测", "未测", SettingsRows.whitelistProbeStatus("some_other_key"))
    }

    /**
     * G3 跳转:用 ShadowPackageManager 断言**目标组件** —— 可解析 ⇒ MIUI 直连;
     * 不可解析 ⇒ 回落应用详情页(不得硬跳,换 ROM 会抛 ActivityNotFoundException)。
     */
    @Test
    fun miuiNavigationTargetsSecurityCenterComponentAndFallsBackWhenUnresolvable() {
        val pm = ApplicationProvider.getApplicationContext<Context>().packageManager
        val canResolve: (String, String) -> Boolean = { pkg, cls ->
            pm.resolveActivity(Intent().setComponent(ComponentName(pkg, cls)), 0) != null
        }

        assertEquals(
            "组件不存在时必须回落应用详情页",
            MiuiNavTarget.AppDetails,
            SettingsRows.miuiTarget(SettingsRows.MIUI_PKG, SettingsRows.MIUI_AUTOSTART_ACTIVITY, canResolve),
        )

        shadowOf(pm).addActivityIfNotPresent(
            ComponentName(SettingsRows.MIUI_PKG, SettingsRows.MIUI_AUTOSTART_ACTIVITY)
        )
        shadowOf(pm).addActivityIfNotPresent(
            ComponentName(SettingsRows.MIUI_PKG, SettingsRows.MIUI_POWER_ACTIVITY)
        )

        assertEquals(
            MiuiNavTarget.Component(SettingsRows.MIUI_PKG, SettingsRows.MIUI_AUTOSTART_ACTIVITY),
            SettingsRows.miuiTarget(SettingsRows.MIUI_PKG, SettingsRows.MIUI_AUTOSTART_ACTIVITY, canResolve),
        )
        assertEquals(
            "省电页属于 com.miui.securitycenter;com.miui.powercenter 不是包",
            MiuiNavTarget.Component("com.miui.securitycenter", "com.miui.powercenter.PowerMainActivity"),
            SettingsRows.miuiTarget(SettingsRows.MIUI_PKG, SettingsRows.MIUI_POWER_ACTIVITY, canResolve),
        )
        assertEquals("自启页目标组件包名", "com.miui.securitycenter", SettingsRows.MIUI_PKG)
    }

    /**
     * D3-C3 **接线守卫**(走生产 onCreate 的收集器,不是纯函数):
     *  ① 挂起恢复 ⇒ 「后台挂起期间收到 N 条消息」,弹完即消费并落盘「今日已提示」;
     *  ② 同日第二批被抑制时**仍必须调 consumeBacklog()** —— 否则 _backlog 跨天累积,
     *     次日提示会报出跨天累计数(本 task 计划明确要求的那一条)。
     */
    @Test
    fun backlogToastIsShownOncePerDayAndSuppressedBatchIsStillConsumed() {
        val app = ApplicationProvider.getApplicationContext<NoticeApp>()
        val db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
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
        try {
            val stats = PrefsFreezeStats(app)
            // 挂起恢复信号:最近一次 resume 落在 RECOVERY_WINDOW_MS 内 ⇒ 文案走「后台挂起」
            stats.noteResume(System.currentTimeMillis())

            Robolectric.buildActivity(MainActivity::class.java).setup().get()
            ShadowToast.reset()   // 清掉启动期的精确闹钟引导等 Toast,只观察 backlog 通道

            // 第一批:弹一次「后台挂起」措辞,并消费
            driveOneBacklogMessage(repo, id = "g3-a", content = "第一条正文")
            assertEquals("后台挂起期间收到 1 条消息", ShadowToast.getTextOfLatestToast())
            assertEquals("弹完必须消费", 0, repo.backlog.value)
            assertTrue(
                "提示过必须落盘(否则同日会重复弹)",
                stats.hintShownToday(System.currentTimeMillis()),
            )

            // 第二批(同日):抑制 Toast,但**仍必须消费**
            ShadowToast.reset()
            stats.noteResume(System.currentTimeMillis())
            // ⚠ 两批必须用**不同正文**:同 topic 同正文在 5s 判重窗内会被 SKIP
            //   (这样第二批根本不会计数,断言会变成假绿 —— 本用例初版即踩过这个坑)。
            driveOneBacklogMessage(repo, id = "g3-b", content = "第二条正文")
            assertNull("同日已提示不得再弹", ShadowToast.getTextOfLatestToast())
            assertEquals("抑制提示时仍必须消费(否则跨天累积)", 0, repo.backlog.value)
        } finally {
            app.resetRepositoryForTest()
        }
    }

    @Test
    fun aboutRowsIncludeClickableRepoUrl() {
        var repoClicked = false
        val rows = SettingsRows.aboutRows(
            version = "1.1.5",
            onRepo = { repoClicked = true },
            onLicense = {},
            onThirdParty = {},
        )
        val repoRow = rows.filterIsInstance<SettingsRow.Action>().find { it.title == "项目仓库" }
        assertEquals("https://github.com/i2534/notice", repoRow?.subtitle)
        repoRow?.onClick?.invoke()
        assertTrue("点击项目仓库行应触发回调", repoClicked)
    }

    /** 造一条"回前台窗口内补回"的消息:走生产 injectIncomingForTest + 主线程 idle 让收集器跑。 */
    private fun driveOneBacklogMessage(repo: NoticeRepository, id: String, content: String) {
        repo.setForeground(false)
        repo.setForeground(true)
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)
        runBlocking { repo.injectIncomingForTest("notice", "标题", content, id = id) }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
