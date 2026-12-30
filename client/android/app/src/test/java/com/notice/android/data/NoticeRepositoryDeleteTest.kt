package com.notice.android.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Task 3(spec §3):删除入口的**端到端**接线 —— 仓库 → DAO 事务(写墓碑 + 删行) → 刷新/提醒接缝。
 *
 * 为什么在仓库层测而不是只测 DAO:「写墓碑」若只接在 DAO 而漏接仓库/清空入口,
 * 被删的消息下一次实时重投或历史补洞就会**复活**;这个类的每条用例都从 [NoticeRepository] 入口走。
 *
 * 范式与 [NoticeRepositoryConnectTest] 一致(Robolectric + 内存 Room + 假内核客户端),
 * 但 `@After` **不**调 `db.close()`(本仓有该调用导致的 Robolectric 死锁 flake 记录)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryDeleteTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private lateinit var repo: NoticeRepository

    /** 墙钟接缝的当前值(用例可推进,用于断言「重复删除不改墓碑时间戳」)。 */
    private var clock = 1_700_000_000_000L

    /** `onReminderStateChanged` 接缝的调用计数(⑦:删未读重要行后必须重算排期/1003)。 */
    private var reminderCalls = 0

    /** 递增时间戳:同一次用例内多行要有不同 `timestamp`(列表按它倒序)。 */
    private var ts = 0L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
        repo = newRepo()
    }

    /**
     * 按生产同形构造仓库;需要观察 DAO 调用时传 [RecordingDao](F2/④)。
     * 单抽一个工厂是为了让「仓库 + 委托 spy」不引入任何新的生产接缝。
     */
    private fun newRepo(
        dao: MessageDao = this.dao,
        onReminderStateChanged: suspend () -> Unit = { reminderCalls++ },
    ): NoticeRepository = NoticeRepository(
        dao = dao,
        cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
        context = ctx,
        client = NoopKernelClient(),
        publisher = { _, _ -> },
        validator = { true },
        nowMs = { clock },
        onReminderStateChanged = onReminderStateChanged,
    )

    /**
     * 委托 spy:只记录**仓库实际调用 DAO 事务的批次大小**,其余一律原样委托。
     *
     * 为什么必须这样测:「500 一批」在 600 个 id 上与「一次事务塞 600 个」的**可观察结果完全相同**
     * (SQLite 变量上限远大于 600)⇒ 只有数「事务被调用几次、每批多少个 id」才能判别分批真的生效。
     */
    private class RecordingDao(private val delegate: MessageDao) : MessageDao by delegate {
        /** 每次 DAO 事务的 id 个数(仓库应依次给出 500、100 …)。 */
        val deleteBatchSizes = mutableListOf<Int>()

        /** `recent()` 的调用次数 —— `reloadMessages()` 的唯一出口(F3 用它判别「是否刷新了快照」)。 */
        private val recentCallsAtomic = AtomicInteger(0)
        val recentCalls: Int get() = recentCallsAtomic.get()

        override suspend fun deleteWithTombstones(ids: List<String>, nowMs: Long): Int {
            deleteBatchSizes += ids.size
            return delegate.deleteWithTombstones(ids, nowMs)
        }

        override suspend fun recent(n: Int): List<NoticeMessageEntity> {
            recentCallsAtomic.incrementAndGet()
            return delegate.recent(n)
        }
    }

    // 不 db.close():见类注释(既有的 close 死锁 flake)。

    private fun msg(
        id: String,
        topic: String = "notice",
        content: String = "c-$id",
        outgoing: Boolean = false,
        read: Boolean = true,
        priority: String? = null,
    ) = NoticeMessageEntity(
        id = id,
        topic = topic,
        title = "T",
        content = content,
        timestamp = clock + (ts++),
        isOutgoing = outgoing,
        isRead = read,
        fingerprint = NoticeMessageEntity.fingerprintOf(topic, content),
        priority = priority,
        firstUnreadAtMs = if (priority == null) 0L else clock,
    )

    /** ① 删 2 条:返回 2、`messages` 少 2、墓碑是 `("id", id, fp)`、仓库快照已刷新。 */
    @Test
    fun deleteMessagesRemovesRowsAndWritesIdTombstones() = runBlocking {
        dao.upsertAll(listOf(msg("1"), msg("2"), msg("3")))

        val deleted = repo.deleteMessages(listOf("1", "2"))

        assertEquals(2, deleted)
        assertEquals(listOf("3"), dao.allMessages().map { it.id })
        val stones = dao.findTombstonesByIds(listOf("1", "2"))
        assertEquals(setOf("1", "2"), stones.map { it.keyValue }.toSet())
        stones.forEach {
            assertEquals(TombstoneKeys.KIND_ID, it.keyKind)
            // id 维必须带 fp 自校验(服务端 id 复用/回退时靠它放行新消息,见 TombstoneKeys.decide)。
            assertEquals("notice|c-" + it.keyValue, it.fp)
            assertEquals(clock, it.deletedAt)
        }
        // reloadMessages 已接线:其它行必须仍在仓库快照里(空快照也能满足"少 2"的说法,故断言这一条)。
        assertEquals(listOf("3"), repo.messages.value.map { it.id })
    }

    /** ② 再删同一批:返回 0(行已不在),且**墓碑的 deleted_at 不被覆盖**(幂等,不刷新"删除时间")。 */
    @Test
    fun deletingSameIdsAgainReturnsZeroAndKeepsTombstoneTimestamp() = runBlocking {
        dao.upsertAll(listOf(msg("1"), msg("2")))
        repo.deleteMessages(listOf("1", "2"))
        val before = dao.findTombstonesByIds(listOf("1", "2")).associate { it.keyValue to it.deletedAt }

        clock += 60_000L
        val again = repo.deleteMessages(listOf("1", "2"))

        assertEquals(0, again)
        val after = dao.findTombstonesByIds(listOf("1", "2")).associate { it.keyValue to it.deletedAt }
        assertEquals(before, after)
        assertEquals(2, dao.tombstoneCount())
    }

    /**
     * ③ 删本机发送行(`local-…` 无稳定服务端 id)⇒ 只写 `("fp", fingerprint, null)`,**不写** id 维。
     * 写 id 维会造出一个服务端永远给不出的键(白占上限),写 fp 为 null 是因为键本身已经是指纹。
     */
    @Test
    fun deletingOutgoingLocalRowWritesOnlyFingerprintTombstone() = runBlocking {
        dao.upsert(msg("local-1700000000000", content = "hello", outgoing = true))

        val deleted = repo.deleteMessages(listOf("local-1700000000000"))

        assertEquals(1, deleted)
        assertEquals(1, dao.tombstoneCount())
        val stone = dao
            .findTombstonesByFingerprints(listOf("notice|hello"), clock - TombstoneKeys.FP_WINDOW_MS)
            .single()
        assertEquals(TombstoneKeys.KIND_FP, stone.keyKind)
        assertEquals("notice|hello", stone.keyValue)
        assertNull("fp 维不重复存指纹", stone.fp)
        assertTrue(dao.findTombstonesByIds(listOf("local-1700000000000")).isEmpty())
    }

    /**
     * ④ + F2 + F6:600 条(> 500 的分批上限)⇒ **恰好两批 `[500, 100]`**、全删、全部落墓碑、
     * 上限未触发清理;且**多批也只重算一次排期**。
     *
     * 用 [RecordingDao] 数批大小:600 个 id 即使一次事务塞完,结果也完全相同(SQLite 变量上限远大于 600),
     * 光看「删了 600 条」无法判别分批是否真的生效。
     */
    @Test
    fun deleteMessagesBatchesFiveHundredAtATimeAndNotifiesOnce() = runBlocking {
        val recording = RecordingDao(dao)
        val batchedRepo = newRepo(dao = recording)
        // 用纯数字 id(服务端 id 的正常形态):这种行落 id 维墓碑,能直接按 id 查回来。
        val rows = (0 until 600).map { msg((it + 1).toString()) }
        dao.upsertAll(rows)
        assertEquals("前置:这之前没有走任何删除入口", 0, reminderCalls)

        val deleted = batchedRepo.deleteMessages(rows.map { it.id })

        assertEquals(600, deleted)
        assertEquals("必须 500 一批(500 + 100)", listOf(500, 100), recording.deleteBatchSizes)
        assertTrue("表必须清空", dao.allMessages().isEmpty())
        assertEquals("每条被删消息一个墓碑(600 < CAP ⇒ 不清理)", 600, dao.tombstoneCount())
        assertEquals(600, dao.findTombstonesByIds(rows.map { it.id }).size)
        assertEquals("两批也只重算一次排期/1003", 1, reminderCalls)
    }

    /**
     * F1:墓碑**超上限**时 gate 真的会清理 —— 造 CAP+1 行墓碑,再走一次**真实删除路径**。
     *
     * 为什么旧用例判别不了:600 行远小于 CAP,「不清理」与「无条件清理」都是 600 行
     * ⇒ 把 `trimTombstonesIfOverCap` 的整个 `if` 删掉,旧断言**仍然全绿**。
     * 这里删除后共 CAP+2 行(预置 CAP+1 + 本次 1 条),只有真的裁到 CAP 才通过。
     */
    @Test
    fun tombstoneGateTrimsToCapWhenOverCapOnRealDelete() = runBlocking {
        val old = clock - 1_000L
        dao.insertTombstones(
            (0 until TombstoneKeys.CAP + 1).map { i ->
                DeletedMsgEntity(TombstoneKeys.KIND_ID, "t" + i, "notice|t" + i, old)
            },
        )
        assertEquals(TombstoneKeys.CAP + 1, dao.tombstoneCount())
        dao.upsert(msg("1"))

        val deleted = repo.deleteMessages(listOf("1"))

        assertEquals(1, deleted)
        assertEquals("超 CAP ⇒ 清理到恰好 CAP", TombstoneKeys.CAP, dao.tombstoneCount())
        // 本次删除的墓碑(deleted_at 最新)必须留下;被挤掉的是最旧的两条(同 deleted_at ⇒ rowid 兜底)。
        assertEquals("notice|c-1", dao.findTombstonesByIds(listOf("1")).single().fp)
        assertTrue("最旧的两条被淘汰", dao.findTombstonesByIds(listOf("t0", "t1")).isEmpty())
        assertEquals("t2", dao.findTombstonesByIds(listOf("t2")).single().keyValue)
    }

    /**
     * F1 边界:写入后**恰好 CAP** 行时 gate 不清理(`> CAP` 而非 `>= CAP`)。
     *
     * 诚实标注:`trimTombstones(CAP)` 在恰好 CAP 行上本就是 no-op ⇒ 「`>` 与 `>=`」在**黑盒结果上不可区分**;
     * 本用例钉住的是**结果边界** —— 仍是 CAP 行、一条预置行都没丢、本次墓碑已写入 ——
     * 防止有人把 keep 改成别的值、或让清理在未超限时按更小的 keep 生效。
     */
    @Test
    fun tombstoneGateDoesNotTrimAtExactlyCap() = runBlocking {
        val old = clock - 1_000L
        val preCount = TombstoneKeys.CAP - 1
        dao.insertTombstones(
            (0 until preCount).map { i ->
                DeletedMsgEntity(TombstoneKeys.KIND_ID, "t" + i, "notice|t" + i, old)
            },
        )
        dao.upsert(msg("1"))

        repo.deleteMessages(listOf("1"))

        // 预置 CAP-1 + 本次 1 = 恰好 CAP;若清理按更小的 keep 生效,条数会低于 CAP。
        assertEquals("恰好 CAP ⇒ 不清理", TombstoneKeys.CAP, dao.tombstoneCount())
        assertEquals("最旧的行也必须在(没被清理)", "t0", dao.findTombstonesByIds(listOf("t0")).single().keyValue)
        assertEquals("notice|c-1", dao.findTombstonesByIds(listOf("1")).single().fp)
    }

    /**
     * F3:`deleteMessages(emptyList())` 的行为钉死 —— 返回 0、**不写墓碑、不删行**,
     * 但**仍然**刷新仓库快照并重算一次排期。
     *
     * 为什么钉住「仍然触发」:当前实现为遵守「三个删除方法结尾统一」,没有为 0 个 id 加早退
     * (多一次无意义的排期重算;UI 不会用空选择调用)。这是**有意保留**的现状:
     * 若后续要优化成早退,必须先改这条用例并在报告里说明,不让行为偷偷漂移。
     */
    @Test
    fun deleteMessagesWithEmptyIdsReturnsZeroAndStillNotifiesOnce() = runBlocking {
        val recording = RecordingDao(dao)
        val noIdRepo = newRepo(dao = recording)
        // 仓库 init 会异步 reload 一次(`recent()` 的唯一并发来源);等它落定,调用次数基线才不抖。
        withTimeout(5_000) { while (recording.recentCalls == 0) delay(1) }
        assertEquals("前置:init 已 reload 一次", 1, recording.recentCalls)

        dao.upsert(msg("1"))
        dao.insertTombstones(listOf(DeletedMsgEntity(TombstoneKeys.KIND_ID, "9", "notice|c-9", clock - 1L)))

        val deleted = noIdRepo.deleteMessages(emptyList())

        assertEquals(0, deleted)
        assertEquals("空集不得写墓碑", 1, dao.tombstoneCount())
        assertEquals("空集不得删行", listOf("1"), dao.allMessages().map { it.id })
        assertEquals("reloadMessages 仍被触发恰好一次", 2, recording.recentCalls)
        assertEquals("快照确实刷新到库中行", listOf("1"), noIdRepo.messages.value.map { it.id })
        assertEquals("onReminderStateChanged 仍被触发一次", 1, reminderCalls)
    }

    /** ⑤ clearAll 端到端:表空 + 墓碑条数 == 原条数(含本机发送行,两维键都要写)。 */
    @Test
    fun clearAllEmptiesTableAndWritesOneTombstonePerRow() = runBlocking {
        dao.upsertAll(
            listOf(
                msg("1", content = "a"),
                msg("2", content = "b"),
                msg("local-1700000000000", content = "mine", outgoing = true),
            ),
        )

        repo.clearAll()

        assertTrue("clearAll 后表必须为空", dao.allMessages().isEmpty())
        assertEquals(3, dao.tombstoneCount())
        assertEquals(setOf("1", "2"), dao.findTombstonesByIds(listOf("1", "2")).map { it.keyValue }.toSet())
        assertEquals(
            listOf("notice|mine"),
            dao.findTombstonesByFingerprints(listOf("notice|mine"), clock - TombstoneKeys.FP_WINDOW_MS)
                .map { it.keyValue },
        )
    }

    /** ⑥ clearTopic 只删该会话:别的 topic 的行与墓碑都不动。 */
    @Test
    fun clearTopicOnlyDeletesThatTopic() = runBlocking {
        dao.upsertAll(
            listOf(
                msg("1", topic = "notice/a", content = "a1"),
                msg("2", topic = "notice/a", content = "a2"),
                msg("3", topic = "notice/b", content = "b1"),
            ),
        )

        val deleted = repo.clearTopic("notice/a")

        assertEquals(2, deleted)
        assertEquals(listOf("3"), dao.allMessages().map { it.id })
        assertEquals(setOf("1", "2"), dao.findTombstonesByIds(listOf("1", "2", "3")).map { it.keyValue }.toSet())
        assertEquals("其它会话不得留墓碑", 2, dao.tombstoneCount())
    }

    /**
     * ⑦ 删一条未读重要行 ⇒ 提醒接缝被调用(排期可能变空 ⇒ 撤 alarm / 撤 1003)。
     *
     * 用仓库**既有的构造期接缝** `onReminderStateChanged` 计数(生产由 NoticeApp 接到
     * `ReminderWiring.recompute()`);1003 的实际退场由真机验收覆盖,这里只锁接线。
     */
    @Test
    fun deletingUnreadImportantRowTriggersReminderRecompute() = runBlocking {
        dao.upsert(msg("1", content = "urgent", read = false, priority = "important"))
        assertEquals(1, dao.unreadImportantCount(listOf("important")))
        assertEquals("前置:入库不经过仓库,接缝还没被调过", 0, reminderCalls)

        repo.deleteMessages(listOf("1"))

        assertEquals("删未读重要行后必须重算排期/1003", 1, reminderCalls)
        assertEquals(0, dao.unreadImportantCount(listOf("important")))
    }
}
