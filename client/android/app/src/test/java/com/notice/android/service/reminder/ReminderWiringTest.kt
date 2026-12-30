package com.notice.android.service.reminder

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.data.ReminderConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Task 11(spec §3.4②⑤):入库/读掉/清空之后,排期与 1003 是否被正确重算。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReminderWiringTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private val now = 1_800_000_000_000L
    private val min = 60_000L
    private val scheduled = mutableListOf<Long?>()
    private var cancelled = false
    private lateinit var wiring: ReminderWiring
    private lateinit var repoScope: CoroutineScope

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java).allowMainThreadQueries().build()
        val cfgStore = ReminderConfigStore(ctx).also { it.save(ReminderConfig.defaults()) }
        wiring = ReminderWiring({ repo }, cfgStore, { scheduled += it }, { cancelled = true })
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = db.dao(), cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope, context = ctx,
            client = NoopKernelClient(), publisher = { _, _ -> }, validator = { true }, nowMs = { now },
            onReminderStateChanged = { wiring.recompute() },
        )
    }

    @After
    fun tearDown() {
        repoScope.cancel()
        db.close()
    }

    @Test
    fun newImportantMessageSchedulesOneShotAlarm() = runBlocking {
        repo.injectIncomingForTest("notice", "T", "B", id = "1", extra = mapOf("priority" to "important"))
        assertEquals("入库后应排出「首次延迟到点」的 alarm", now + 15 * min, scheduled.last())
    }

    @Test
    fun markReadCancelsAlarmWhenNoPendingLeft() = runBlocking {
        repo.injectIncomingForTest("notice", "T", "B", id = "1", extra = mapOf("priority" to "important"))
        repo.markRead("1")
        assertNull("读掉后没有待到期行 ⇒ 撤排期", scheduled.last())
        assertTrue("同时撤 1003", cancelled)
    }

    @Test
    fun markAllReadTriggersReminderStateChanged() = runBlocking {
        repo.injectIncomingForTest("notice", "T", "B", id = "1", extra = mapOf("priority" to "important"))
        assertEquals("入库后应排出 alarm", now + 15 * min, scheduled.last())
        repo.markAllRead()
        assertNull("markAllRead 后没有待到期行 ⇒ 撤排期", scheduled.last())
        assertTrue("markAllRead 后应撤 1003", cancelled)
    }

    @Test
    fun clearAllCancelsAlarmAndNotification() = runBlocking {
        repo.injectIncomingForTest("notice", "T", "B", id = "1", extra = mapOf("priority" to "important"))
        repo.clearAll()
        assertNull(scheduled.last())
        assertTrue(cancelled)
    }

    /** F4:次数用尽但**仍未读**的重要行 ⇒ 撤 alarm,但**不得**撤 1003(与检查器同口径,spec §3.5)。 */
    @Test
    fun maxedButUnreadKeepsReminder() = runBlocking {
        db.dao().upsert(
            com.notice.android.data.NoticeMessageEntity(
                id = "maxed", topic = "notice/x", title = "T", content = "c", timestamp = now,
                isOutgoing = false, isRead = false, fingerprint = "notice/x|c", priority = "important",
                firstUnreadAtMs = now - 20 * min, remindCount = 3, lastRemindAtMs = 0,
            ),
        )
        wiring.recompute()
        assertNull("没有待到期行 ⇒ 撤 alarm", scheduled.last())
        assertEquals("次数用尽但未读仍算未读重要行 ⇒ 不撤 1003", false, cancelled)
    }
}
