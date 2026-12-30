package com.notice.android.data

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Task 4(spec §3):**实时入库路径**的墓碑拦截 —— 已删除的消息不得被重投/回环写回来。
 *
 * 拦截点 = [NoticeRepository.injectIncomingForTest] → `handleIncoming`(生产 `onMessage` 同一条路径),
 * 位于「构造候选实体之后、`dao.upsert` 之前」;`when` 里的两处 upsert(NOTIFY 正常入库 / STORE_ONLY 回环补存)
 * 由同一次「批量查墓碑 + [TombstoneKeys.decide]」覆盖 —— 用例 ① 打在 NOTIFY 分支上,用例 ③ 打在 STORE_ONLY 分支上。
 *
 * 铁律(AGENTS §11 补充约束):
 * - **只拦入站**:[NoticeRepository.sendReplyTo](用户主动发送)不得被拦,故用例 ④ 专门守这条;
 * - id 复用(同 id 但**不同内容**)是另一条消息 ⇒ 放行,用例 ② 守这条(否则服务端 id 回退会永久吞消息);
 * - 拦下只 `return`:不动未读、不写库、不触发 reload、不额外调通知/徽标 API。
 *
 * 不在此断言「不弹通知」:该层没有 notifier 注入点(通知由宿主 Service 订阅 `newMessages` 弹),
 * 由 Task 11 真机验收覆盖。
 *
 * 范式与 [NoticeRepositoryIncomingTest] 一致(Robolectric + 内存 Room + 假内核客户端);
 * 但 `@After` **不**调 `db.close()`(本仓有该调用导致的 Robolectric 死锁 flake 记录)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeTombstoneLiveTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var dao: MessageDao
    private lateinit var repo: NoticeRepository

    /** 墙钟接缝:删除时刻(`deleted_at`)与指纹维时间窗都从 [NoticeRepository] 的同一来源取,用例可控。 */
    private var clock = 1_700_000_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
        repo = NoticeRepository(
            dao = dao,
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
            nowMs = { clock },
        )
    }

    // 不 db.close():见类注释(既有的 close 死锁 flake)。

    /**
     * ① 已删消息(id 墓碑)再次注入 ⇒ **不写库、未读不增**。
     *
     * 服务端不知道本地删除,重投/QoS1 重发很常见;没有拦截时这条会走 NOTIFY 分支
     * (行已删 ⇒ `existsId`/`existing` 都为空 ⇒ 判成新消息)被原样写回,用户看到「删了又回来」。
     */
    @Test
    fun deletedMessageReInjectedIsNotStoredAndKeepsUnreadAtZero() = runBlocking {
        repo.setForeground(false)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = clock)
        assertEquals("前置:首次入库 1 行", 1, dao.allMessages().size)
        awaitUnread("前置:首次入库应未读 +1", 1)

        assertEquals("前置:删除命中 1 行", 1, repo.deleteMessages(listOf("1")))
        awaitUnread("前置:删除后未读归零", 0)
        assertEquals("前置:删除写 1 条 id 墓碑", 1, dao.findTombstonesByIds(listOf("1")).size)

        // 同 id 同内容重投:id 维墓碑命中(且 fp 与删除时一致)⇒ 在 upsert 之前被拦下。
        repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = clock + 1_000)

        assertTrue("已删消息不得被重投写回来", dao.allMessages().isEmpty())
        assertTrue("仓库快照也不得出现该行", repo.messages.value.isEmpty())
        awaitUnread("拦截不得让未读增加", 0)
        assertEquals("拦截本身不写墓碑", 1, dao.tombstoneCount())
    }

    /**
     * ② 同 id **不同内容**(服务端 id 复用/回退)⇒ 正常入库,且库中是**新内容**。
     *
     * 服务端 id 只在其存储代际内单调;broker 存储被清理/从旧备份恢复后 id 会回退。若「这个 id 删过」
     * 就永久拦,新消息会被静默吞掉 ⇒ [TombstoneKeys.decide] 用墓碑里的 fp 自校验,判成 `id-reuse` 放行。
     */
    @Test
    fun sameIdDifferentContentAfterDeleteIsStoredAsNewRow() = runBlocking {
        repo.injectIncomingForTest("notice", "旧标题", "旧正文", id = "1", timestampMs = clock)
        assertEquals(1, repo.deleteMessages(listOf("1")))
        assertEquals("前置:id 墓碑(含删除时的 fp)已写入", 1, dao.findTombstonesByIds(listOf("1")).size)

        repo.injectIncomingForTest("notice", "新标题", "新正文", id = "1", timestampMs = clock + 60_000)

        val rows = dao.allMessages()
        assertEquals("id 复用是另一条消息 ⇒ 必须入库", 1, rows.size)
        assertEquals("1", rows.single().id)
        assertEquals("库里必须是新内容", "新正文", rows.single().content)
        assertEquals("仓库快照同样刷新为新内容", "新正文", repo.messages.value.single().content)
    }

    /**
     * ③ 本机发送行(`local-<now>`)删除后,它的**回声**(同 topic+content)⇒ 不写库。
     *
     * 这条打的是 `when` 的 **STORE_ONLY** 分支:回声落在 [com.notice.android.data.ECHO_WINDOW_MS] 内、
     * 本地行已删 ⇒ `existing` 为 null ⇒ 旧实现会把回环**补存**为 isOutgoing 行(删掉的对话又回来一条)。
     * 本机发送行没有服务端 id,删除只写 fp 维墓碑 ⇒ 这里同时验证 fp 维查询的接线。
     */
    @Test
    fun deletedSelfSentRowBlocksItsEchoViaFingerprintTombstone() = runBlocking {
        repo.setForeground(false)
        assertTrue("前置:发送应成功", repo.sendReplyTo("notice", "hi").isSuccess)
        val local = repo.messages.value.single()
        assertTrue("本机发送行应标 isOutgoing", local.isOutgoing)

        assertEquals(1, repo.deleteMessages(listOf(local.id)))
        assertEquals(
            "本机发送行删除只写 fp 维墓碑",
            1,
            dao.findTombstonesByFingerprints(
                listOf(NoticeMessageEntity.fingerprintOf("notice", "hi")),
                clock - TombstoneKeys.FP_WINDOW_MS,
            ).size,
        )

        // 回声:同 topic|content,但服务端/回环给的是数字 id + 另一侧时间戳(与本地行对不上)。
        repo.injectIncomingForTest("notice", "T", "hi", id = "srv-9", timestampMs = local.timestamp + 1_000)

        assertTrue("本机发送行删除后,回声不得被 STORE_ONLY 分支补存", dao.allMessages().isEmpty())
        assertTrue(repo.messages.value.isEmpty())
        awaitUnread("回声不得计未读", 0)
    }

    /**
     * ⑤ 撞号派生主键(`<id>#<ts>`)的 id 维拦截:查询键取**服务端 id 前缀**,不是整串。
     *
     * 删除时 [TombstoneKeys.of] 把 `7#123` 取成键 `7`;来件若**又**落到派生主键(库里另有同 id 行),
     * 查询键也必须取 `7` —— 拿整串当键永远匹配不到墓碑,这条消息就会复活(且是"删了又回来"的同类 bug)。
     */
    @Test
    fun derivedPrimaryKeyRowIsBlockedByServerIdPrefixTombstone() = runBlocking {
        // 先让库里有一条 id=7 的**别的**消息 ⇒ 之后 id=7 的来件会派生主键 `7#<ts>`。
        repo.injectIncomingForTest("notice", "旧", "别的正文", id = "7", timestampMs = clock)
        repo.injectIncomingForTest("notice", "T", "被删的正文", id = "7", timestampMs = clock + 1_000)
        val derived = dao.allMessages().single { it.id != "7" }
        assertTrue("前置:应派生主键,实际 " + derived.id, derived.id.startsWith("7#"))

        assertEquals(1, repo.deleteMessages(listOf(derived.id)))
        assertEquals("墓碑键取服务端 id 前缀", 1, dao.findTombstonesByIds(listOf("7")).size)

        // 同 id 同内容再来一次(仍派生主键)⇒ 必须被 id 维拦下。
        repo.injectIncomingForTest("notice", "T", "被删的正文", id = "7", timestampMs = clock + 2_000)
        assertEquals("派生主键行删除后,同内容重投不得复活", listOf("7"), dao.allMessages().map { it.id })
    }

    /**
     * ④ 回归守卫:**只拦入站**。同一条内容被用户再次主动发送时必须照常入库
     * (否则用户「删掉自己的消息后再发一遍」会发出去却看不到本地回显)。
     */
    @Test
    fun resendingAfterDeleteIsNotBlockedBecauseOnlyInboundIsIntercepted() = runBlocking {
        assertTrue(repo.sendReplyTo("notice", "hi").isSuccess)
        assertEquals(1, repo.deleteMessages(listOf(repo.messages.value.single().id)))

        assertTrue("用户主动发送不得被墓碑拦截", repo.sendReplyTo("notice", "hi").isSuccess)
        val rows = dao.allMessages()
        assertEquals("再次发送必须入库", 1, rows.size)
        assertTrue("入库行仍是本机发出", rows.single().isOutgoing)
        assertEquals("hi", rows.single().content)
    }

    // ---------------- F2:拦截打点必须带定位值,且绝不打印正文 ----------------

    /** 只取墓碑打点行(NoticeLog 的 logcat 出口 tag=Notice,行内含业务 tag [TOMBSTONE])。 */
    private fun tombstoneLogs(): List<String> =
        ShadowLog.getLogs().filter { it.tag == "Notice" && it.msg.contains("[TOMBSTONE]") }.map { it.msg }

    /**
     * id 维命中 ⇒ `skip=id:<key>`;同 id 不同内容(id 复用)⇒ `id-reuse id=<key>`。
     *
     * 为什么必须带值:只有 `skip=id` 时日志无法回答"删的是哪一条",而这条路径一旦误拦就是**新消息被
     * 永久吞掉**、只能靠日志复盘 —— 没有 id 就没有复盘入口。
     */
    @Test
    fun tombstoneLogCarriesIdForIdHitAndIdReuse() = runBlocking {
        repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = clock)
        assertEquals(1, repo.deleteMessages(listOf("1")))

        ShadowLog.clear()
        repo.injectIncomingForTest("notice", "标题", "正文", id = "1", timestampMs = clock + 1_000)
        assertTrue("前置:同 id 同内容必须被拦下", dao.allMessages().isEmpty())
        assertEquals(
            "id 维命中的日志必须带 id:<key>(只有 skip=id 定位不了是哪条)",
            listOf("[TOMBSTONE] skip=id:1"),
            tombstoneLogs().filter { it.contains("skip=") },
        )

        // 同 id 不同内容 = id 复用 ⇒ 放行,且归因必须与普通命中区分开、同样带 id。
        ShadowLog.clear()
        repo.injectIncomingForTest("notice", "新标题", "新正文", id = "1", timestampMs = clock + 2_000)
        assertFalse("前置:id 复用必须放行入库", dao.allMessages().isEmpty())
        assertEquals(
            "id 复用必须单独归因并带 id",
            listOf("[TOMBSTONE] id-reuse id=1"),
            tombstoneLogs().filter { it.contains("id-reuse") },
        )
    }

    /**
     * fp 维命中 ⇒ `skip=fp`,**绝不带值**:fp = `topic|content` 指纹,content 是整篇正文
     * ⇒ 打出来等于把用户消息正文写进运行日志(可被导出/分享)。
     */
    @Test
    fun tombstoneLogNeverPrintsFingerprintOrBody() = runBlocking {
        repo.setForeground(false)
        assertTrue("前置:发送应成功", repo.sendReplyTo("notice", "敏感正文XYZ").isSuccess)
        val local = repo.messages.value.single()
        assertEquals(1, repo.deleteMessages(listOf(local.id)))

        ShadowLog.clear()
        repo.injectIncomingForTest("notice", "T", "敏感正文XYZ", id = "srv-9", timestampMs = local.timestamp + 1_000)

        val logs = tombstoneLogs()
        assertTrue("fp 维命中必须打点,实际:" + logs.joinToString("|"), logs.any { it.contains("skip=fp") })
        assertFalse(
            "fp 维日志绝不能出现正文/指纹,实际:" + logs.joinToString("|"),
            logs.any { it.contains("敏感正文XYZ") || it.contains("notice|敏感正文XYZ") },
        )
    }

    /**
     * 等行级未读 Flow 收敛到 [expected](D7①:徽标是 Room Flow,写库后不同步可见)。
     * 依赖树没有 kotlinx-coroutines-test ⇒ 用 Robolectric idle looper + 有界轮询驱动,不引新依赖。
     */
    private fun awaitUnread(msg: String, expected: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (repo.unread.value == expected) return
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(msg, expected, repo.unread.value)
    }
}
