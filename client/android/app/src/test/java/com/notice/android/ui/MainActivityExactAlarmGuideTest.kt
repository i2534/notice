package com.notice.android.ui

import android.content.Intent
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.MainActivity
import com.notice.android.NoticeApp
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * R12 F7 精确闹钟引导「只提示一次」的守卫(修复环 1)。
 *
 * 背景:`MainActivity` 没有 `android:configChanges`,旋转/主题重建会重跑 `onCreate`;Android 14+
 * 又默认不授予 `SCHEDULE_EXACT_ALARM` ⇒ 修前**每次** `onCreate` 都 Toast + `startActivity`
 * 跳系统设置页,用户每次冷启/旋转都被踢出 App。
 *
 * 本用例走**生产 `onCreate`**(Robolectric 真启动 Activity,只把进程级 repository 换成内存 Room +
 * `NoopKernelClient`,与 `MainActivityBackNavigationGuardTest` 同款接缝),把
 * `AlarmManager.canScheduleExactAlarms()` 置为未授权,断言"首次跳转、随后重建不再跳转"。
 * 注:Robolectric 的 `ShadowAlarmManager` 每例前 reset 为 `false`,这里仍显式设置,不依赖默认值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainActivityExactAlarmGuideTest {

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

    /**
     * 取出该 Activity 启动过的**全部** Intent。
     * 不能只取一个:`onCreate` 里 `requestNotificationPermissionIfNeeded()` 会（在 RESUMED 后）
     * 也发一个 `REQUEST_PERMISSIONS` 的 Intent,单次 `nextStartedActivity` 会被它干扰。
     * 返回 `Intent` 而非 action,以便同时断言 flags(如 B14 要求的 `FLAG_ACTIVITY_NEW_TASK`)。
     */
    private fun startedIntents(activity: MainActivity): List<Intent> {
        val intents = mutableListOf<Intent>()
        val shadow = shadowOf(activity)
        while (true) {
            intents += (shadow.nextStartedActivity ?: break)
        }
        return intents
    }

    @Test
    fun guidesToExactAlarmSettingsOnlyOnFirstCreate() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        val first = launch()
        val guideIntent = startedIntents(first)
            .firstOrNull { it.action == Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM }
        assertTrue(
            "未授权时必须跳转一次精确闹钟授权页",
            guideIntent != null,
        )
        assertTrue(
            "跳系统设置页必须带 FLAG_ACTIVITY_NEW_TASK,否则设置页会被启动到本 App 的任务里" +
                "(此后 am start 只把该任务拉到前台、App 起不来,见 R12 B14)",
            guideIntent!!.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0,
        )
        assertTrue(
            "提示过就必须落盘标记(否则下次 onCreate 还会再弹)",
            NoticeConfigStore(app, FakeConfigCipher()).loadExactAlarmPromptedOnce(),
        )

        // 模拟旋转/主题重建/再次冷启:onCreate 会再跑,但已提示过 ⇒ 不得再把用户踢出 App
        val second = launch()
        assertFalse(
            "已提示过就不得再次跳转(否则每次冷启/旋转都跳系统页)",
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM in startedIntents(second).map { it.action },
        )
    }

    @Test
    fun doesNotGuideWhenExactAlarmIsAllowed() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        assertFalse(
            "已授权时不得打扰用户",
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM in startedIntents(launch()).map { it.action },
        )
    }
}
