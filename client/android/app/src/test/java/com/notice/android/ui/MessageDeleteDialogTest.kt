package com.notice.android.ui

import android.app.Application
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.MainActivity
import com.notice.android.NoticeApp
import com.notice.android.R
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowPopupMenu
import java.io.File

/**
 * Task 10 守卫:详情页删除 / 清空该会话 / 墓碑语义文案同步。
 *
 * 三条入口各自的**顺序与文案**是破坏性操作的最后一层保护,必须逐条钉住:
 *  1. 详情页「删除」⇒ 二次确认(标题/正文走 strings.xml)⇒ **先关详情页、再删**;
 *  2. 会话详情「⋮ → 清空该会话」⇒ 二次确认 ⇒ 只清该 topic(且先退出多选态);
 *  3. 设置页行 desc / 清空全部确认框正文 / androidTest 整句断言 = 同一句「不会再从服务端补回」。
 *
 * 构造依赖与 SelectionWiringTest 一致(Robolectric + 内存 Room + NoopKernelClient 接缝) ——
 * 删除必须真的落到库里,否则"确认后什么都没发生"也能绿。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDeleteDialogTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun installFakeRepository() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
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

    // ============================================================
    // 详情页删除
    // ============================================================

    private fun msg(id: String, topic: String = TOPIC) = NoticeMessageEntity(
        id = id,
        topic = topic,
        title = "标题 " + id,
        content = "正文 " + id,
        timestamp = 1_000L,
    )

    private fun viewModel() = NoticeViewModel(ctx, repo, NoticeConfigStore(ctx, FakeConfigCipher()))

    /** 详情页必须挂在 AppCompat Activity 上(appcompat 的 AlertDialog 需要主题)。 */
    private fun hostOverlay(
        onBack: () -> Unit = {},
        onDeleteMessages: ((List<String>) -> Unit)? = null,
    ): MessageDetailView {
        val activity = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val overlay = MessageDetailView(activity)
        overlay.bind(viewModel(), onBack = onBack, onDeleteMessages = onDeleteMessages)
        return overlay
    }

    private fun latestAlertDialog(): AlertDialog = requireNotNull(
        ShadowDialog.getLatestDialog() as? AlertDialog,
    ) { "必须弹出 appcompat AlertDialog(破坏性操作不能一键即删)" }

    private fun alertTitleOf(dialog: AlertDialog): String? =
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()

    private fun alertMessageOf(dialog: AlertDialog): String? =
        dialog.findViewById<TextView>(android.R.id.message)?.text?.toString()

    /**
     * 主线程消息泵:Room 的挂起事务在后台线程里完成,续体再投回主 Looper ——
     * 只 idle 一次可能还没完,故按"条件成立即返回"的方式轮询(上限 [timeoutMs])。
     */
    private fun drainMainLooperUntil(timeoutMs: Long = 3_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * ① 点详情页「删除」⇒ 确认框出现,且标题/正文**逐字**来自 strings.xml。
     * 未确认前不得动库(取消也不得动)—— 这是"破坏性操作要有二次确认"的最小验证。
     */
    @Test
    fun detailDeleteAsksForConfirmationWithCopyFromStrings() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"))) }
        val overlay = hostOverlay()
        overlay.show("m1")

        overlay.findViewById<TextView>(R.id.detailMimeDelete).performClick()
        val dialog = latestAlertDialog()
        assertEquals(
            "标题必须走 strings.xml 的 delete_confirm_title",
            ctx.getString(R.string.delete_confirm_title),
            alertTitleOf(dialog),
        )
        assertEquals(
            "正文必须走 strings.xml 的 delete_confirm_msg",
            ctx.getString(R.string.delete_confirm_msg),
            alertMessageOf(dialog),
        )
        assertEquals(
            "还没确认就删了(破坏性操作不得跳过二次确认)",
            1,
            runBlocking { db.dao().findByIds(listOf("m1")).size },
        )

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        drainMainLooperUntil(300) { false }
        assertEquals(
            "点「取消」不得删除任何行",
            1,
            runBlocking { db.dao().findByIds(listOf("m1")).size },
        )
    }

    /**
     * ② 确认后的**调用顺序**是裁定的硬要求:onBack() 先、deleteMessages 后。
     *
     * 顺序反了会出现"列表项已消失、详情页还停在原消息上"的空窗。这里用注入的删除动作
     * 记录两次调用的先后(删除本身是否真的落库由下一条用例守)。
     */
    @Test
    fun confirmClosesDetailBeforeDeletingAndPassesThatId() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"), msg("m2"))) }
        val order = mutableListOf<String>()
        var deleted: List<String>? = null
        val overlay = hostOverlay(
            onBack = { order += "back" },
            onDeleteMessages = { ids ->
                order += "delete"
                deleted = ids
            },
        )
        overlay.show("m2")

        overlay.findViewById<TextView>(R.id.detailMimeDelete).performClick()
        latestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        // AlertDialog 的按钮回调是 post 到主 Looper 的(ShadowDialog 不会同步执行)⇒ 必须先 idle。
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("必须先关详情页(onBack),再发起删除", listOf("back", "delete"), order)
        assertEquals("删除的必须正是详情页当前那条", listOf("m2"), deleted)
    }

    /**
     * ③ 生产默认路径(不注入):确认后 vm.deleteMessages 真的把该条删掉,别的那条不动。
     * 只测注入回调会让"bind 默认分支没接 vm"这种缺陷漏网。
     */
    @Test
    fun confirmDeletesThroughViewModelWithoutInjection() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"), msg("m2"))) }
        val overlay = hostOverlay()
        overlay.show("m2")

        overlay.findViewById<TextView>(R.id.detailMimeDelete).performClick()
        latestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        drainMainLooperUntil { runBlocking { db.dao().findById("m2") } == null }

        assertNull("确认后必须真的从库里删掉详情页那条", runBlocking { db.dao().findById("m2") })
        assertNotNull("别的那条不得被删", runBlocking { db.dao().findById("m1") })
    }

    // ============================================================
    // 清空该会话(会话详情返回条的「⋮」)
    // ============================================================

    private fun MainActivity.openConversationForTest(topic: String) {
        MainActivity::class.java.getDeclaredMethod("openConversation", String::class.java).apply {
            isAccessible = true
        }.invoke(this, topic)
    }

    /**
     * ④ 「⋮ → 清空该会话」的完整生产链路:PopupMenu 单项 → 二次确认 →
     * vm.clearTopic(topic) 只清该会话;多选态下触发时**先退出多选**(Task 9 M-5)。
     */
    @Test
    fun clearTopicFromConversationHeaderClearsOnlyThatTopicAfterConfirm() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1", TOPIC), msg("m2", OTHER_TOPIC))) }
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.openConversationForTest(TOPIC)
        val detail = activity.findViewById<ConversationDetailView>(R.id.conversationDetail)
        detail.selection = SelectionState(mode = true, selected = setOf("m1"))

        detail.findViewById<TextView>(R.id.detailMoreBtn).performClick()
        val popup = requireNotNull(ShadowPopupMenu.getLatestPopupMenu()) { "点「⋮」必须弹 PopupMenu" }
        assertTrue("PopupMenu 必须真的 show", shadowOf(popup).isShowing)
        val item = (0 until popup.menu.size())
            .map { popup.menu.getItem(it) }
            .singleOrNull { it.title.toString() == ctx.getString(R.string.clear_topic) }
        assertNotNull("菜单里必须有「清空该会话」", item)

        popup.menu.performIdentifierAction(item!!.itemId, 0)
        assertFalse("清空会话前必须先退出多选态(Task 9 M-5)", detail.selection.mode)

        val dialog = latestAlertDialog()
        assertEquals(
            "清空会话的标题走 strings.xml",
            ctx.getString(R.string.clear_topic_confirm_title),
            alertTitleOf(dialog),
        )
        assertEquals(
            "清空会话的正文走 strings.xml",
            ctx.getString(R.string.clear_topic_confirm_msg),
            alertMessageOf(dialog),
        )

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        drainMainLooperUntil { runBlocking { db.dao().findById("m1") } == null }

        assertNull("确认后该会话的消息必须被清空", runBlocking { db.dao().findById("m1") })
        assertNotNull("其它会话不得被牵连清空", runBlocking { db.dao().findById("m2") })
    }

    // ============================================================
    // 文案同步(墓碑语义:删除后不会再从服务端补回)
    // ============================================================

    /** ⑤ 设置页「清空全部消息」行 desc = 新整句(逐字,不是"不含旧词")。 */
    @Test
    fun clearAllRowCopyStatesTombstoneSemanticsVerbatim() {
        val rows = SettingsRows.deviceRows(0, "状态", "白名单", {}, {}, {}, {}, {})
        val row = rows.filterIsInstance<SettingsRow.Action>()
            .single { it.title == "清空全部消息" }
        assertEquals(
            "设置页 desc 必须逐字写成墓碑语义",
            "删除本地全部消息记录,删除后不会再从服务端补回",
            row.subtitle,
        )
    }

    /** ⑥ 「清空全部消息」确认框正文 = 新整句(运行时读弹窗,不是读源码)。 */
    @Test
    fun clearAllConfirmMessageStatesTombstoneSemanticsVerbatim() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        MainActivity::class.java.getDeclaredMethod("confirmClearAll").apply {
            isAccessible = true
        }.invoke(activity)

        assertEquals(
            "清空全部的确认正文必须逐字写成墓碑语义",
            "将删除本地全部消息记录，删除后不会再从服务端补回。确定？",
            alertMessageOf(latestAlertDialog()),
        )
    }

    /**
     * ⑦ androidTest(UiInteractionTest)的整句断言同样同步。
     *
     * 该 androidTest **从不执行**(设备装 release 签名包,Espresso 要 debug 变体),
     * 所以这里用源码守卫防止它留着一句失效断言 —— 只断言"不含旧词"是假绿,
     * 必须断言**新整句**真的在文件里。
     */
    @Test
    fun androidTestAssertionUsesTheSameWholeSentence() {
        val src = File("src/androidTest/java/com/notice/android/UiInteractionTest.kt").readText()
        val sentence = "将删除本地全部消息记录，删除后不会再从服务端补回。确定？"
        assertTrue("androidTest 的整句断言必须与新文案逐字一致", src.contains(sentence))
        assertFalse(
            "不得残留旧的「不影响 broker 端已发布内容」断言",
            src.contains("不影响 broker 端已发布内容"),
        )
    }

    private companion object {
        const val TOPIC = "notice"
        const val OTHER_TOPIC = "notice/other"
    }
}
