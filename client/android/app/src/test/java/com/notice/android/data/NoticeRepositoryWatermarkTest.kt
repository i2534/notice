package com.notice.android.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Task 5:补洞的**墓碑过滤** + 水位线语义(= **已见过的最大数值 id**)接线级测试。
 *
 * 用既有的取页接缝([NoticeRepository] 构造参数 `historyFetcher`)+ 内存 Room + 可注入
 * [FreezeStats] / 墙钟接缝(`nowMs`),让下面三件在 JVM 上可判别:
 * 1. 水位线**只由入库推进**(`observeWatermark`),不再从表里推导 ⇒ 删掉本地最新行**不会**把它拖低;
 * 2. 「接上即停」= **证据驱动**(修复轮 I-1):该行**已知**(判重命中 / 命中非 `id-reuse` 的墓碑)
 *    且 `id <= watermark`,**且它之后本页再无未知行** —— 纯数值比较会被「实时消息推进水位线」骗,
 *    把水位线之下的缺口永久漏掉;
 * 3. 补洞每行入库前用 T4 同款「查墓碑 + [TombstoneKeys.decide]」拦截,且**被删 ≠ 已存在**
 *    —— 整页都是墓碑时不得走「某页全已存在即停」;
 * 4. 水位线只在 `upsertAll` **成功之后**逐行推进(I-2),且 id 重置命中会清掉旧 id 空间的断点(M-3)。
 *
 * 范式照 [NoticeRepositoryHistorySyncTest](Robolectric + 内存 Room + fake fetcher),
 * 但 `@After` **不**调 `db.close()`(本仓有该调用导致的 Robolectric 死锁 flake 记录)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryWatermarkTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private lateinit var repo: NoticeRepository
    private val fetcher = FakeHistoryFetcher()
    private val stats = FakeFreezeStats()

    private val base = "http://test.invalid"

    /** 墙钟接缝:墓碑写入时刻与 fp 维时间窗都从这里取,用例可精确推进。 */
    private var clock = 1_700_000_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
        fetcher.reset()
        repo = NoticeRepository(
            dao = dao,
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            historyFetcher = fetcher::fetch,
            stats = stats,
            nowMs = { clock },
        )
    }

    // 不 db.close():见类注释(既有的 close 死锁 flake)。

    // ---------------- ① 删掉本地最新数值行 ⇒ 水位线不下降 ----------------

    /**
     * 旧实现(Phase 1 收尾 `dao.newestNumericId()?.let { stats.setWatermarkId(it) }`)的缺陷:
     * 用户删掉本地最新的一条后,下一次补洞会读**表里剩下最大的旧 id**并把水位线写回去 ⇒ 水位线**下降**;
     * 「id 重置检测」写下的低值也会被抬回去,重置永不见效。
     *
     * 新语义 = **已见过的最大 id**:水位线只由**入库成功**推进(`observeWatermark`),删除与库内遗留行都不参与。
     *
     * 场景刻意做成**真实形态**:服务端不知道本地删除,第一页仍会返回被删的 100 ⇒
     * - 100 触发「接上即停」(id == watermark);
     * - 100 不得被补洞**复活**;
     * - 水位线不得因「表里最新只剩 99」而写成 99。
     * (只保留收尾 `newestNumericId()` 写回的实现会在这条上写完 99 ⇒ 变红;见报告「变异验证」。)
     */
    @Test
    fun deletingNewestNumericRowDoesNotLowerWatermark() = runBlocking {
        val now = System.currentTimeMillis()
        // 实时入库:两条数值 id(99、100)⇒ 水位线应推进到 100。
        repo.injectIncomingForTest("notice", "T", "a", id = "99", timestampMs = now - 2_000)
        repo.injectIncomingForTest("notice", "T", "b", id = "100", timestampMs = now - 1_000)

        assertEquals("前置:删掉本地最新行(100)", 1, repo.deleteMessages(listOf("100")))
        assertEquals("前置:库内剩下的最新数值 id 是 99", "99", dao.newestNumericId())

        fetcher.handler = { cursor ->
            if (cursor == null) {
                // 服务端第一页仍然带着被删的 100(删除只发生在本地)。
                page(
                    msg("100", "notice", "b", now - 1_000),
                    msg("99", "notice", "a", now - 2_000),
                    next = "c-old",
                )
            } else {
                null
            }
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("被删的 100 不得被补洞复活(旧实现会重新入库)", 0, inserted)
        assertEquals("接上即停:id=100 == watermark ⇒ 只取一页", 1, fetcher.count)
        assertEquals("表里只剩删除后剩下的 99", listOf("99"), dao.allMessages().map { it.id })
        assertEquals(
            "水位线 = 已见过的最大 id:不得被表里剩下的最新 id(99)拖低",
            "100",
            stats.watermark,
        )
    }

    // ---------------- ② 整页被墓碑过滤 ⇒ 在 id <= watermark 处停(请求数 == 1) ----------------

    /**
     * 页内两条都被删除过(101 在水位线之上、100 恰在水位线上):
     * - 101 必须被墓碑过滤(**不得**补回来);
     * - 100 触发「接上即停」⇒ 只取一页。
     */
    @Test
    fun tombstoneFilteredPageStopsAtWatermarkAfterOneFetch() = runBlocking {
        val now = System.currentTimeMillis()
        stats.watermark = "100"
        insertLocal("100", "notice", "anchor", now - 10_000)
        insertLocal("101", "notice", "deleted", now - 5_000)
        assertEquals("前置:两条本地行都删掉(各写一条 id 墓碑)", 2, repo.deleteMessages(listOf("100", "101")))
        assertTrue("前置:表已空", dao.allMessages().isEmpty())

        fetcher.handler = { _ ->
            page(
                msg("101", "notice", "deleted", now - 5_000),
                msg("100", "notice", "anchor", now - 10_000),
                next = "c-old",
            )
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("整页被墓碑过滤 ⇒ 一条都不得补回", 0, inserted)
        assertEquals("在 id <= watermark 处停 ⇒ 只取一页", 1, fetcher.count)
        assertTrue("被删的消息不得因补洞复活", dao.allMessages().isEmpty())
        assertEquals("水位线不因过滤/停止而变化", "100", stats.watermark)
    }

    /**
     * ②的守卫另一半:**被删 ≠ 已存在**。整页都是墓碑时必须 `pageAllExist = false`,继续往更旧翻,
     * 直到真正碰到 `id <= watermark` 才停。
     *
     * 若墓碑命中被误当成「已存在」⇒ 首页结束就判「某页全已存在」并停(只取 1 页),更旧的那段永远补不到。
     */
    @Test
    fun tombstoneFilteredPageDoesNotCountAsAllExistingAndKeepsPaging() = runBlocking {
        val now = System.currentTimeMillis()
        stats.watermark = "100"
        // 边界行 100 必须**本地已知**(否则按修复轮 I-1 的证据规则,它属于「水位线之下的缺口」,
        // 应当被补回 —— 那是另一条用例的语义)。这里 100 在库中,用于判「已接上」。
        insertLocal("100", "notice", "anchor", now - 10_000)
        insertLocal("102", "notice", "d102", now - 3_000)
        insertLocal("103", "notice", "d103", now - 2_000)
        assertEquals(2, repo.deleteMessages(listOf("102", "103")))

        fetcher.handler = { cursor ->
            if (cursor == null) {
                page(
                    msg("103", "notice", "d103", now - 2_000),
                    msg("102", "notice", "d102", now - 3_000),
                    next = "c2",
                )
            } else {
                page(msg("100", "notice", "anchor", now - 10_000))
            }
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("墓碑页不得入库", 0, inserted)
        assertEquals(
            "整页墓碑不得触发「某页全已存在即停」⇒ 必须继续翻页,到已知的 100 <= watermark 才停",
            2,
            fetcher.count,
        )
        assertEquals("只剩原来那条 100(被删的 102/103 没有被补回)", listOf("100"), dao.allMessages().map { it.id })
    }

    // ---------------- ②c 缺口 + 实时高 id 消息 ⇒ 证据驱动,不得在首页第一条就 break(I-1) ----------------

    /**
     * 评审 I-1 的实测形态:**水位线被实时消息推高,而它下面还有缺口**。
     *
     * 预置水位线 100、本地 1..100;用户实时收到 id=200(缺口 101..199 未投递)⇒ `observeWatermark` 把
     * 水位线推到 200。随后的补洞里,服务端首页**第一条正好就是 200**(它本地已存在 = 判重命中)——
     * 若只比数值(`id <= watermark`),在这里就 break,101..199 永远补不回来。
     *
     * 期望:200 虽已知,但它**之后本页还有未知行**(199、198…101)⇒ 不能判「已接上」;
     * 这些未知行即便 `id <= watermark` 也照常入库;直到 100(本地已知、且其后无未知行)才停。
     */
    @Test
    fun gapBelowRealtimeAdvancedWatermarkIsBackfilled() = runBlocking {
        val now = System.currentTimeMillis()
        for (n in 1..100) insertLocal("$n", "notice", "body-$n", now - 10_000 - n)
        stats.watermark = "100"

        // 实时收到 200(缺口 101..199 未投递)⇒ 水位线被推进到 200(设计如此,不是缺陷)。
        repo.injectIncomingForTest("notice", "T", "body-200", id = "200", timestampMs = now - 1_000)
        assertEquals("前置:实时入库 200 把水位线推到 200", "200", stats.watermark)

        fetcher.handler = { cursor ->
            if (cursor == null) {
                page(
                    // 首页第一条 = 实时收到的那条(id == 水位线,本地已存在)
                    msg("200", "notice", "body-200", now - 1_000),
                    *(199 downTo 101).map { msg("$it", "notice", "body-$it", now - 10_000 - it) }.toTypedArray(),
                    msg("100", "notice", "body-100", now - 10_000 - 100),
                    next = "c-old",
                )
            } else {
                null
            }
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("缺口 101..199(99 条)必须被补回", 99, inserted)
        assertEquals("不得在首页第一条 200 就 break", 1, fetcher.count)
        for (n in 101..199) assertNotNull("缺口行 $n 必须入库", dao.findById("$n"))
        assertEquals("100 已在库:保持原行,不得重复插入", "body-100", dao.findById("100")?.content)
        assertEquals("库里是 1..100 + 101..199 + 实时 200", 200, dao.allMessages().size)
        assertEquals("水位线仍是已见过的最大 id(不在收尾被重算)", "200", stats.watermark)
    }

    /**
     * ②c 的守卫另一半:**已知行之后出现未知行 ⇒ 那个「已知边界」作废**,必须继续往更旧翻。
     *
     * 首页 [200(已知), 199…101(未知)] 里没有任何「其后无未知行」的已知行;缺口最深处还差一条 100 才接上。
     * 若实现只看「本页出现过已知证据」就收工(不把未知行当成否证),会在第 1 页就判完成 ⇒ 只取 1 页。
     */
    @Test
    fun gapBelowWatermarkKeepsPagingUntilKnownTail() = runBlocking {
        val now = System.currentTimeMillis()
        for (n in 1..100) insertLocal("$n", "notice", "body-$n", now - 10_000 - n)
        stats.watermark = "100"
        repo.injectIncomingForTest("notice", "T", "body-200", id = "200", timestampMs = now - 1_000)

        fetcher.handler = { cursor ->
            if (cursor == null) {
                page(
                    msg("200", "notice", "body-200", now - 1_000),
                    *(199 downTo 101).map { msg("$it", "notice", "body-$it", now - 10_000 - it) }.toTypedArray(),
                    next = "c2",
                )
            } else {
                // 更旧的一页:100 本地已知 ⇒ 其后无未知行 ⇒ 真接上
                page(msg("100", "notice", "body-100", now - 10_000 - 100))
            }
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("缺口 101..199 必须被补回", 99, inserted)
        assertEquals("已知边界之后还有未知行 ⇒ 不得在第 1 页判完成", 2, fetcher.count)
        assertNotNull(dao.findById("100"))
    }

    // ---------------- ③ clearAll 后 sync ⇒ 0 入库 / 1 次请求 / 表仍空 ----------------

    /**
     * 删除全部(写墓碑)后水位线**不动**(= 已见过的最大 id)⇒ 下一次补洞第一页第一条就 `id <= watermark`
     * ⇒ 立刻「接上」并停:不得把删掉的那批补回来,也不得多翻页。
     */
    @Test
    fun syncAfterClearAllInsertsNothingAndFetchesOnePage() = runBlocking {
        val now = System.currentTimeMillis()
        repo.injectIncomingForTest("notice", "T", "a", id = "1", timestampMs = now - 3_000)
        repo.injectIncomingForTest("notice", "T", "b", id = "2", timestampMs = now - 2_000)
        repo.injectIncomingForTest("notice", "T", "c", id = "3", timestampMs = now - 1_000)
        repo.clearAll()
        assertTrue("前置:clearAll 后表必须为空", dao.allMessages().isEmpty())
        assertEquals("前置:三条行各一条墓碑", 3, dao.tombstoneCount())
        assertEquals("前置:水位线 = 已见过的最大 id(删除不动它)", "3", stats.watermark)

        fetcher.handler = { _ ->
            page(
                msg("3", "notice", "c", now - 1_000),
                msg("2", "notice", "b", now - 2_000),
                msg("1", "notice", "a", now - 3_000),
                next = "c-old",
            )
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("clearAll 后补洞不得把已清空的消息补回来", 0, inserted)
        assertEquals("接上即停:第一条 id=3 <= watermark ⇒ 只取一页", 1, fetcher.count)
        assertTrue("表仍为空", dao.allMessages().isEmpty())
        assertEquals("水位线不因 clearAll 下降", "3", stats.watermark)
    }

    // ---------------- ④ id 重置(首页 maxId < watermark)⇒ 水位线写成 maxId ----------------

    /**
     * 服务端存储被清理/从旧备份恢复 ⇒ id 回退。若水位线不重置,Phase 1 每条都会被判 `id <= watermark`
     * 而**立刻停住**,新消息永远补不到。
     *
     * 重置检测 = `stopAtWatermark` 的**首页**、未处理任何消息前:`maxPageId < old` ⇒
     * 本次 sync 内 `effectiveWatermark = null`(不再截停)+ 把水位线写成 maxId(**唯一允许写低的地方**)。
     */
    @Test
    fun idResetWritesLowerWatermarkToPageMaxId() = runBlocking {
        val now = System.currentTimeMillis()
        stats.watermark = "100"
        // 旧 id 空间遗留的续传断点:重置后已失效(M-3)。
        stats.cursor = "c-old-id-space"
        insertLocal("100", "notice", "old-anchor", now - 60_000)

        fetcher.handler = { _ ->
            page(
                msg("50", "notice", "fresh-50", now - 2_000),
                msg("49", "notice", "fresh-49", now - 3_000),
                next = null,
            )
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("重置后本页两条都必须入库(不再被旧水位线截停)", 2, inserted)
        assertEquals("水位线必须写成首页 maxId(回退生效)", "50", stats.watermark)
        assertNull("重置命中 ⇒ 旧 id 空间的断点必须清掉(M-3)", stats.cursor)
        assertEquals("断点被清掉 ⇒ 不得让 Phase 2 拿旧断点重扫一遍(M-3)", 1, fetcher.count)
        assertTrue(dao.allMessages().any { it.id == "50" })
        assertTrue(dao.allMessages().any { it.id == "49" })
    }

    // ---------------- ④b 补洞成功后水位线 = 本批实际写入的最大 id(M-2) ----------------

    /**
     * 钉住「逐行 `observeWatermark`」:补洞补回一条 id 高于原水位线的新行 ⇒ 水位线必须推进到它。
     *
     * 变异判别:删掉补洞路径的 `observeWatermark` 调用(或把它挪到别处不覆盖本批)时,
     * 水位线会停在 100 ⇒ 本用例变红(其余 7 例都不判别这一点:id 重置例由重置检测写低值兜住)。
     */
    @Test
    fun backfillAdvancesWatermarkToBatchMaxId() = runBlocking {
        val now = System.currentTimeMillis()
        stats.watermark = "100"
        insertLocal("100", "notice", "anchor", now - 10_000)

        fetcher.handler = { cursor ->
            if (cursor == null) {
                page(
                    msg("150", "notice", "fresh-150", now - 2_000),
                    msg("100", "notice", "anchor", now - 10_000),
                    next = "c-old",
                )
            } else {
                null
            }
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("水位线之上的新消息要补", 1, inserted)
        assertEquals(
            "补洞入库成功后水位线必须等于本批实际写入的最大 id(逐行推进,而不是停在原值)",
            "150",
            stats.watermark,
        )
        assertEquals("已知的 100 处接上 ⇒ 只取一页", 1, fetcher.count)
    }

    // ---------------- ⑤ watermark == null(首装)⇒ 走「某页全已存在即停」旧路径 ----------------

    /**
     * 首装/升级(本地行在但没有水位线)时不能因为「水位线为 null」而失去停止条件 ——
     * 仍由 `pageAllExist` 兜住:整页都已存在 ⇒ 只取一页。
     */
    @Test
    fun nullWatermarkKeepsPageAllExistingStopPath() = runBlocking {
        val now = System.currentTimeMillis()
        insertLocal("1", "notice", "A", now - 2_000)
        insertLocal("2", "notice", "B", now - 1_000)
        assertNull("前置:本地行直接入库 ⇒ 水位线仍为 null", stats.watermark)

        fetcher.handler = { _ ->
            page(
                msg("1", "notice", "A", now - 2_000),
                msg("2", "notice", "B", now - 1_000),
                next = "c-2",
            )
        }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("全已存在 ⇒ 0 入库", 0, inserted)
        assertEquals("水位线为 null ⇒ 走「某页全已存在即停」", 1, fetcher.count)
        assertEquals("两行都还在", 2, dao.allMessages().size)
        assertNull("没有任何新入库 ⇒ 水位线仍为 null(语义=已见过的最大 id)", stats.watermark)
    }

    // ---------------- ⑥ fp 窗过期后同内容 ⇒ 放行入库(与「窗内拦截」成对) ----------------

    /**
     * fp 维墓碑只在 [TombstoneKeys.FP_WINDOW_MS] 内生效:窗内同内容必须拦,窗**过期后**必须放行。
     * 放行这一侧是必需的 —— 指纹会随「同一主题周期性同文」重复出现(如定时签到),永久拦截会把之后所有
     * 同文消息**永久吞掉**。
     *
     * 本用例走**补洞路径**(Task 5 新增的拦截点),时钟走 `nowMs` 接缝(与 T4 实时路径同源):
     * 窗内同步 ⇒ 被拦;把墙钟推过 7 天后重跑 ⇒ 正常入库。
     */
    @Test
    fun fpTombstoneBlocksBackfillInsideWindowAndAllowsAfterExpiry() = runBlocking {
        // 本机发送行(local-…)删除只写 fp 维墓碑。
        val localId = "local-1700000000000"
        dao.upsert(
            NoticeMessageEntity(
                id = localId,
                topic = "notice",
                title = "T",
                content = "hi",
                timestamp = clock,
                isOutgoing = true,
                fingerprint = fingerprint("notice", "hi"),
            )
        )
        assertEquals("前置:删除本机发送行", 1, repo.deleteMessages(listOf(localId)))
        assertEquals(
            "前置:只写 fp 维墓碑",
            1,
            dao.findTombstonesByFingerprints(listOf("notice|hi"), clock - TombstoneKeys.FP_WINDOW_MS).size,
        )

        val now = System.currentTimeMillis()
        fetcher.handler = { _ -> page(msg("500", "notice", "hi", now - 1_000)) }

        assertEquals(
            "fp 墓碑仍在 7 天窗内 ⇒ 补洞不得把它补回来",
            0,
            repo.historySync(baseUrl = base, token = "t"),
        )
        assertTrue("窗内:表不得出现该行", dao.allMessages().isEmpty())

        // 推到窗过期(墓碑 deleted_at 落在 sinceMs 之前)。
        clock += TombstoneKeys.FP_WINDOW_MS + 1
        resetHistorySyncThrottle()

        assertEquals(
            "fp 窗过期后同内容必须放行(否则周期性同文消息被永久吞掉)",
            1,
            repo.historySync(baseUrl = base, token = "t"),
        )
        assertTrue("放行后应以服务端 id 入库", dao.allMessages().any { it.id == "500" })
    }

    /**
     * fp 维墓碑命中是否算「已知证据」—— 本轮判定 **算**(理由:该行确实是我们删的,且 id ≤ 水位线,
     * 与 id 维同权;`id-reuse` 仍是唯一例外)。本用例把这一选择钉住:
     *
     * 水位线 100、本机发送行(只写 fp 墓碑)被删;补洞首页回来一条同内容、id=100 的行 ⇒
     * 判重不命中(本地行已删)+ fp 墓碑命中 ⇒ 视为「已回到已知区」⇒ 只取 1 页、0 入库。
     * 若 fp 墓碑**不算**证据,该行会被当成未知行 ⇒ `pageAllExist = false` ⇒ 继续翻页(本 fake 恒返回同页)
     * ⇒ 请求数涨到 20 页上限,用例变红。
     */
    @Test
    fun fpTombstoneAtWatermarkCountsAsKnownEvidence() = runBlocking {
        val localId = "local-1700000000000"
        dao.upsert(
            NoticeMessageEntity(
                id = localId,
                topic = "notice",
                title = "T",
                content = "hi",
                timestamp = clock,
                isOutgoing = true,
                fingerprint = fingerprint("notice", "hi"),
            )
        )
        assertEquals(1, repo.deleteMessages(listOf(localId)))
        stats.watermark = "100"

        val now = System.currentTimeMillis()
        fetcher.handler = { _ -> page(msg("100", "notice", "hi", now - 1_000), next = "c-old") }
        val inserted = repo.historySync(baseUrl = base, token = "t")

        assertEquals("fp 墓碑仍拦着:不得入库", 0, inserted)
        assertEquals("fp 墓碑命中 + id <= watermark 算已知证据 ⇒ 只取 1 页", 1, fetcher.count)
        assertTrue(dao.allMessages().isEmpty())
    }

    // ---------------- helpers ----------------

    private suspend fun insertLocal(
        id: String,
        topic: String,
        content: String,
        ts: Long,
        isOutgoing: Boolean = false,
    ) {
        dao.upsert(
            NoticeMessageEntity(
                id = id,
                topic = topic,
                title = "T",
                content = content,
                timestamp = ts,
                isOutgoing = isOutgoing,
                fingerprint = fingerprint(topic, content),
            )
        )
    }

    private fun msg(id: String, topic: String, content: String, ts: Long) =
        HistoryMessage(id = id, topic = topic, title = "T", content = content, timestampMs = ts)

    private fun page(vararg messages: HistoryMessage, next: String? = null) =
        HistoryPage(messages = messages.toList(), nextId = next)

    /** 反射把补洞节流时间戳拨到指定时刻(依赖树没有 kotlinx-coroutines-test、也没有时钟接缝)。 */
    private fun setHistorySyncThrottle(ms: Long) {
        val f = NoticeRepository::class.java.getDeclaredField("lastHistorySyncAt")
        f.isAccessible = true
        f.setLong(repo, ms)
    }

    /** 模拟「距上次补洞已超过 60s」。 */
    private fun resetHistorySyncThrottle() = setHistorySyncThrottle(0L)

    /** 记录每次取页游标、按 handler 返回页的 fake 取页器(请求数 = [count])。 */
    private class FakeHistoryFetcher {
        private val lock = Any()
        private val _cursors = mutableListOf<String?>()
        val cursors: List<String?> get() = synchronized(lock) { _cursors.toList() }

        var handler: (String?) -> HistoryPage? = { null }

        val count: Int get() = synchronized(lock) { _cursors.size }

        fun reset() {
            synchronized(lock) { _cursors.clear() }
            handler = { null }
        }

        @Suppress("UNUSED_PARAMETER")
        fun fetch(baseUrl: String, token: String, cursor: String?): HistoryPage? {
            synchronized(lock) { _cursors += cursor }
            return handler(cursor)
        }
    }

    /** 可注入的 [FreezeStats]:水位线 / 断点 / 页数完全可控,且不落盘。 */
    private class FakeFreezeStats : FreezeStats {
        var watermark: String? = null
        var cursor: String? = null
        var pages: Int = 0

        override fun readLastSeenAtMs(): Long = 0L
        override fun writeLastSeenAtMs(nowMs: Long) {}
        override fun markSuspend(gapMs: Long, kind: SuspendKind, nowMs: Long) {}
        override fun noteResume(nowMs: Long) {}
        override fun noteBackfillInserted(n: Int, nowMs: Long) {}
        override fun suspendCountIn24h(nowMs: Long): Int = 0
        override fun lastGapMs(): Long = 0L
        override fun lastResumeAtMs(): Long = 0L
        override fun lastInsertedCount(): Int = 0
        override fun hintShownToday(nowMs: Long): Boolean = false
        override fun markHintShown(nowMs: Long) {}
        override fun resumeCursor(): String? = cursor
        override fun setResumeCursor(cursor: String?, nowMs: Long) { this.cursor = cursor }
        override fun watermarkId(): String? = watermark
        override fun setWatermarkId(id: String?) { watermark = id }
        override fun finishBackfill() { cursor = null }
        override fun pagesThisHour(nowMs: Long): Int = pages
        override fun recordPages(n: Int, nowMs: Long) { pages += n }
    }
}
