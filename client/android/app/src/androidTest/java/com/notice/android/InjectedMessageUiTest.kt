package com.notice.android

import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.hamcrest.CoreMatchers.containsString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 「仓库 -> UI」接线的真机测试。
 *
 * 用 [NoticeApp.overrideRepositoryForTest] 把进程级 repository 换成「内存 Room + 假内核客户端」,
 * 再经 [NoticeRepository.injectIncomingForTest] 注入一条消息, 断言它真的渲染到了列表里。
 *
 * 分工:本文件只验**接线**(repository.StateFlow -> NoticeViewModel -> MessageAdapter -> TextView);
 * 未读累计/去重/撞号派生主键等**语义**由 JVM 的 NoticeRepositoryIncomingTest 覆盖 —— 那里能精确控制
 * 前后台状态, 且不依赖设备。
 *
 * 注意:@Before 必须早于 Activity 启动(故不用 ActivityScenarioRule), 否则 MainActivity 已经拿到真单例。
 */
@RunWith(AndroidJUnit4::class)
class InjectedMessageUiTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository

    @Before
    fun installFakeRepository() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        app = ctx.applicationContext as NoticeApp
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = ctx,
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

    @Test
    fun injectedIncomingMessageRendersInList() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.flatBtn)).perform(click())
            runBlocking {
                repo.injectIncomingForTest("notice", "注入标题-UI", "注入正文-UI", id = "ui-1")
            }
            onView(withText("注入标题-UI")).check(matches(isDisplayed()))
            onView(withText(containsString("注入正文-UI"))).check(matches(isDisplayed()))
        }
    }

    @Test
    fun injectedMessageReachesRepositoryStateFlow() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking { repo.injectIncomingForTest("notice", "标题2", "正文2", id = "ui-2") }
            assertEquals(1, repo.messages.value.size)
        }
    }
}
