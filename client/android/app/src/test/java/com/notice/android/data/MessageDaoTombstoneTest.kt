package com.notice.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MessageDao 的**墓碑面**单测(Robolectric + Room 内存数据库)。
 *
 * 覆盖:fp 键的 7 天时间窗边界([TombstoneKeys.FP_WINDOW_MS],`>=` 含边界)、
 * [MessageDao.insertTombstones] 的按 (key_kind,key_value) 覆盖写、
 * 以及 [MessageDao.trimTombstones] 的**真实 SQL** 上限清理(保留最新 CAP 条 + 同 `deleted_at` 按 rowid 兜底)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDaoTombstoneTest {

    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao

    private val now = 1_700_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun tombstone(kind: String, value: String, deletedAt: Long, fp: String? = null) =
        DeletedMsgEntity(keyKind = kind, keyValue = value, fp = fp, deletedAt = deletedAt)

    /**
     * 7 天窗边界:`deleted_at == now - FP_WINDOW_MS` **命中**(SQL 是 `>=`),再早 1ms 不命中。
     * 为什么卡这个边界:窗内外只差一个比较符,写错就会让「刚删的又被补回来」或「fp 墓碑永不过期」二者之一发生。
     */
    @Test
    fun findTombstonesByFingerprintsHonorsSevenDayWindowBoundary() = runBlocking {
        val since = now - TombstoneKeys.FP_WINDOW_MS
        dao.insertTombstones(
            listOf(
                tombstone(TombstoneKeys.KIND_FP, "a|exactly-on-boundary", since),
                tombstone(TombstoneKeys.KIND_FP, "a|one-ms-too-old", since - 1),
                tombstone(TombstoneKeys.KIND_FP, "a|fresh", now),
            )
        )

        val hit = dao.findTombstonesByFingerprints(
            fps = listOf("a|exactly-on-boundary", "a|one-ms-too-old", "a|fresh"),
            sinceMs = since,
        )

        assertEquals(listOf("a|exactly-on-boundary", "a|fresh"), hit.map { it.keyValue }.sorted())
    }

    /** 只查 fp 键:同值的 id 键墓碑不得混进 fp 结果(否则 fp 的时间窗会被 id 键绕过)。 */
    @Test
    fun findTombstonesByFingerprintsIgnoresIdKindRows() = runBlocking {
        dao.insertTombstones(
            listOf(
                tombstone(TombstoneKeys.KIND_ID, "same-key", now, fp = "a|x"),
                tombstone(TombstoneKeys.KIND_FP, "same-key", now),
            )
        )

        val hit = dao.findTombstonesByFingerprints(listOf("same-key"), now - TombstoneKeys.FP_WINDOW_MS)

        assertEquals(1, hit.size)
        assertEquals(TombstoneKeys.KIND_FP, hit.single().keyKind)
    }

    /** id 键不受时间窗限制:多久以前删的都要查得到(id 维不过期,靠 fp 自校验防 id 复用)。 */
    @Test
    fun findTombstonesByIdsHasNoTimeWindow() = runBlocking {
        dao.insertTombstones(
            listOf(
                tombstone(TombstoneKeys.KIND_ID, "1", deletedAt = 1L, fp = "a|ancient"),
                tombstone(TombstoneKeys.KIND_ID, "2", deletedAt = now, fp = "a|new"),
            )
        )

        val hit = dao.findTombstonesByIds(listOf("1", "2", "missing"))

        assertEquals(setOf("1", "2"), hit.map { it.keyValue }.toSet())
    }

    /** REPLACE 语义:同 (key_kind,key_value) 重复删除只覆盖一行(否则上限清理会被重复行挤爆)。 */
    @Test
    fun insertTombstonesReplacesSameKey() = runBlocking {
        dao.insertTombstones(listOf(tombstone(TombstoneKeys.KIND_ID, "9", deletedAt = 1L, fp = "a|old")))
        dao.insertTombstones(listOf(tombstone(TombstoneKeys.KIND_ID, "9", deletedAt = now, fp = "a|new")))

        assertEquals(1, dao.tombstoneCount())
        val row = dao.findTombstonesByIds(listOf("9")).single()
        assertEquals(now, row.deletedAt)
        assertEquals("a|new", row.fp)
    }

    /**
     * 上限清理(真实 SQL,不是 mock):插 CAP+300 条 ⇒ 保留最新 CAP 条,返回 300。
     * 断言边界:保留区间里最老的一条(第 300 号)仍在、刚被淘汰的一条(299 号)已删。
     */
    @Test
    fun trimTombstonesKeepsNewestCapRows() = runBlocking {
        val total = TombstoneKeys.CAP + 300
        val lastIndex = total - 1
        val rows = (0 until total).map { i ->
            tombstone(TombstoneKeys.KIND_ID, "k" + i, deletedAt = i.toLong(), fp = "a|" + i)
        }
        dao.insertTombstones(rows)
        assertEquals(total, dao.tombstoneCount())

        val deleted = dao.trimTombstones(TombstoneKeys.CAP)

        assertEquals(300, deleted)
        assertEquals(TombstoneKeys.CAP, dao.tombstoneCount())
        val left = dao.findTombstonesByIds(listOf("k0", "k299", "k300", "k" + lastIndex))
        assertEquals(setOf("k300", "k" + lastIndex), left.map { it.keyValue }.toSet())
    }

    /**
     * 同 `deleted_at` 的 tie-break:`ORDER BY deleted_at DESC, rowid DESC` ⇒ 保留**后插入**的。
     * 为什么必须定序:同一毫秒连删多个键时 `deleted_at` 分不出先后,没有确定性的第二排序键,
     * 每次清理可能留下不同的一批行(清理结果不可复现)。
     */
    @Test
    fun trimTombstonesTieBreaksByRowidDescending() = runBlocking {
        val sameMs = now
        dao.insertTombstones((0 until 10).map { i -> tombstone(TombstoneKeys.KIND_ID, "t" + i, deletedAt = sameMs) })

        val deleted = dao.trimTombstones(3)

        assertEquals(7, deleted)
        val left = dao.findTombstonesByIds((0 until 10).map { "t" + it })
        assertEquals(setOf("t7", "t8", "t9"), left.map { it.keyValue }.toSet())
    }

    /** 空表清理必须无害(返回 0,不抛)。 */
    @Test
    fun trimTombstonesOnEmptyTableDeletesNothing() = runBlocking {
        assertEquals(0, dao.trimTombstones(0))
        assertEquals(0, dao.tombstoneCount())
    }
}
