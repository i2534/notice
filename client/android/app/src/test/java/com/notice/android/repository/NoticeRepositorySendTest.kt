package com.notice.android.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.MessageDao
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.ffi.NoHandle
import com.notice.android.ffi.NoticeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NoticeRepository 发送路径 JVM 单测(Robolectric + Room 内存数据库)。
 *
 * 覆盖 [NoticeRepository.sendReplyTo] 的回环链路:
 * - 成功:注入 publisher 发布 → lastSent 指纹/ts 记录 → isOutgoing 入库 → 表 trim → reload;
 * - 非法 topic:validator 判非法 → 不发布、不入库、返回 failure;
 * - publish 抛异常:吞掉转 Result.failure,不崩溃、不入库。
 *
 * 注:构造传注入的 publisher/validator,不触达 native(topicForPublish/isValidPublishTopic/client.publish)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositorySendTest {

    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private var repoScope: CoroutineScope? = null
    private var published = mutableListOf<Pair<String, String>>()
    private val okPublisher: suspend (String, String) -> Unit = { t, c -> published += t to c }
    private val failingPublisher: suspend (String, String) -> Unit = { _, _ -> throw IllegalStateException("boom") }

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java).allowMainThreadQueries().build()
        dao = db.dao()
    }

    @After
    fun tearDown() {
        repoScope?.cancel()
        db.close()
    }

    private fun repo(pub: suspend (String, String) -> Unit, valid: (String) -> Boolean) =
        NoticeRepository(
            dao,
            NoticeConfigStore(ApplicationProvider.getApplicationContext()),
            CoroutineScope(Dispatchers.Unconfined).also { repoScope = it },
            ApplicationProvider.getApplicationContext(),
            // 显式注入 NoHandle 假 client:默认 `NoticeClient()` 会触发 JNA 加载 native
            // (jna 为 @aar 仅含 Android ABI,桌面 JVM 下 UnsatisfiedLinkError)。sendReplyTo
            // 只走注入的 publisher/validator,不触达 client,NoHandle 假对象足矣。
            client = NoticeClient(NoHandle),
            publisher = pub,
            validator = valid,
        )

    @Test
    fun publishSuccessInsertsOutgoingAndRecordsEcho() = runBlocking {
        val r = repo(okPublisher) { true }.sendReplyTo("notice", "hi")
        assertTrue(r.isSuccess)
        assertEquals(listOf("notice" to "hi"), published)
        val rows = dao.recent(10)
        assertEquals(1, rows.size)
        assertTrue(rows.single().isOutgoing)
        assertEquals("notice|hi", rows.single().fingerprint)
    }

    @Test
    fun invalidTopicFailsWithoutPublish() = runBlocking {
        published.clear()
        val r = repo(okPublisher) { false }.sendReplyTo("notice/#", "hi")   // validator 判非法
        assertTrue(r.isFailure)
        assertTrue(published.isEmpty())
        assertTrue(dao.recent(10).isEmpty())
    }

    @Test
    fun publishFailureReturnsFailureWithoutInsert() = runBlocking {
        published.clear()
        val r = repo(failingPublisher) { true }.sendReplyTo("notice", "hi")
        assertTrue(r.isFailure)
        assertTrue(dao.recent(10).isEmpty())
    }

    @Test
    fun rapidSendsGetDistinctLocalIds() = runBlocking {
        // 同毫秒两次发送也必须各占一行(本地主键带 AtomicLong 序号)。
        assertTrue(repo(okPublisher) { true }.sendReplyTo("notice", "first").isSuccess)
        assertTrue(repo(okPublisher) { true }.sendReplyTo("notice", "second").isSuccess)
        val rows = dao.recent(10)
        assertEquals(2, rows.size)
        assertEquals(2, rows.map { it.id }.toSet().size)
        assertTrue(rows.all { it.id.matches(Regex("local-\\d+-\\d+")) })
    }
}
