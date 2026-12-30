package com.notice.android.ui

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.MainActivity
import com.notice.android.NoticeApp
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.notify.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 再提醒深链守卫:携带 [NotificationHelper.EXTRA_OPEN_MESSAGE_ID] 的 Intent
 * 必须打开对应消息详情,且 extra 在消费后被移除(防旋转重建重复打开)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainActivityDeepLinkTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(app, FakeConfigCipher()),
            scope = repoScope,
            context = app,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
        )
        app.overrideRepositoryForTest(repo)
    }

    @After
    fun tearDown() {
        app.resetRepositoryForTest()
        repoScope.cancel()
        db.close()
    }

    private fun seed(id: String) = runBlocking {
        repo.injectIncomingForTest(
            topic = "notice",
            title = "T",
            content = "B",
            id = id,
            timestampMs = 1_700_000_000_000L,
        )
    }

    private fun MainActivity.messageOverlay(): MessageDetailView? {
        val content = findViewById<ViewGroup>(android.R.id.content)
        for (i in 0 until content.childCount) {
            (content.getChildAt(i) as? MessageDetailView)?.let { return it }
        }
        return null
    }

    @Test
    fun onCreateWithOpenMessageIdOpensDetailAndConsumesExtra() {
        seed("deep-1")
        val intent = Intent(app, MainActivity::class.java)
            .putExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID, "deep-1")
        val activity = Robolectric.buildActivity(MainActivity::class.java, intent).setup().get()

        val overlay = activity.messageOverlay()
        assertNotNull("深链应打开消息详情覆盖层", overlay)
        assertEquals(View.VISIBLE, overlay!!.visibility)
        assertNull("extra 消费后必须被移除,防旋转重建重复打开", activity.intent.getStringExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID))
    }

    @Test
    fun onNewIntentWithOpenMessageIdOpensDetailAndConsumesExtra() {
        seed("deep-2")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNull("初始无深链不应打开详情", activity.messageOverlay())

        val intent = Intent(app, MainActivity::class.java)
            .putExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID, "deep-2")
        // onNewIntent 为 protected:经 Robolectric controller 的 newIntent 走生产回调。
        controller.newIntent(intent)

        val overlay = activity.messageOverlay()
        assertNotNull("onNewIntent 深链应打开消息详情覆盖层", overlay)
        assertEquals(View.VISIBLE, overlay!!.visibility)
        assertNull("onNewIntent 消费后 extra 必须被移除", activity.intent.getStringExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID))
    }
}
