package com.notice.android.ui

import android.app.Application
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 详情页「来源」的**接线**守卫(R10a/R10b,2026-09-25)。
 *
 * 为什么必须有它:`messageSourceLine` 的纯函数用例只证明"函数本身对",
 * **证明不了 `show()` 真的改调了它** —— 漏改 `show()` 时旧内联代码照样编译、
 * 纯函数用例照样全绿(假绿)。旧逻辑 `it.client?.ifEmpty { "-" } ?: "-"` 只兜**空串**、
 * 不兜**全空白**,故用 `client = "   "` 就能把两种实现区分开:
 *   新实现 → 「来源 - · …」;/ 旧实现 → 「来源    · …」。
 * 同一个 fixture 顺带覆盖"切换消息时来源必须刷新"(`show()` 可反复调用)。
 *
 * 构造依赖与 NoticeRepositoryConnectTest 完全一致(Robolectric + 内存 Room + NoopKernelClient)。
 * 已知既有 flake:其 `tearDown` 的 `db.close()` 偶发死锁(与 NoticeRepositoryConnectTest 同款)——
 * 重跑即可,但报告里须如实写明是否重跑过。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailSourceTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository
    private lateinit var repoScope: CoroutineScope

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
        )
    }

    @After
    fun tearDown() {
        // 先取消注入 scope(停止 unread 的 Eagerly 收集),再关库,避免 db.close() 死锁 flake。
        repoScope.cancel()
        db.close()
    }

    /** 走生产 onMessage 路径注入两条消息,返回按时间升序的 id(不硬编码 id —— 仓储可能派生存储键)。 */
    private fun seed(): List<String> = runBlocking {
        repo.injectIncomingForTest(
            topic = "notice/llama", title = "A", content = "a", id = "src-a",
            timestampMs = 1_700_000_000_000L, client = "   ",
        )
        repo.injectIncomingForTest(
            topic = "notice/test", title = "B", content = "b", id = "src-b",
            timestampMs = 1_700_000_100_000L, client = "android-e2e",
        )
        repo.messages.value.sortedBy { it.timestamp }.map { it.id }
    }

    private fun hostOverlay(): MessageDetailView {
        val activity = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val overlay = MessageDetailView(activity)
        // NoticeViewModel.messages 直接引用 repository.messages(:71),故 .value 即刻可读,无需收集者。
        overlay.bind(NoticeViewModel(ctx, repo, NoticeConfigStore(ctx, FakeConfigCipher())), onBack = {})
        return overlay
    }

    @Test
    fun showRendersDashForBlankClientProvingItUsesTheNewPath() {
        val ids = seed()
        val overlay = hostOverlay()
        overlay.show(ids[0])
        val text = overlay.findViewById<TextView>(R.id.detailMimeMeta).text.toString()
        assertTrue("全空白 client 必须显示「来源 -」,实际: " + text, text.startsWith("来源 - · "))
    }

    @Test
    fun showRefreshesSourceWhenSwitchingMessages() {
        val ids = seed()
        val overlay = hostOverlay()
        // 先真正展示前一条(全空白 client ⇒ 「来源 - · 」),再切到后一条,才能观察到「刷新」;
        // 只调一次 show(ids[1]) 时,一个忘记在 show() 里重写 TextView 的实现照样会绿(假绿)。
        overlay.show(ids[0])
        val first = overlay.findViewById<TextView>(R.id.detailMimeMeta).text.toString()
        assertTrue("先展示前一条时必须显示它自己的来源,实际: " + first, first.startsWith("来源 - · "))
        overlay.show(ids[1])
        val text = overlay.findViewById<TextView>(R.id.detailMimeMeta).text.toString()
        assertTrue("切换消息后来源必须刷新为后一条的 client,实际: " + text, text.startsWith("来源 android-e2e · "))
    }
}
