package com.notice.android.ui

import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerView.AdapterDataObserver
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
import com.notice.android.ui.list.MessageItemView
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

/**
 * 列表多选接线(Task 9,spec §6.2):长按进多选 / 多选态点条目切换 / 返回键两个挂载点 /
 * 工具条 0 条置灰 / 删除回调。
 *
 * ## 为什么大部分断言落在 ConversationDetailView 上
 * 会话详情是**唯一**在本类内部完成"适配器 ←→ 选择态"接线的地方(它的适配器是私有字段);
 * 因此"长按进多选、点条目切换、0 条置灰、删除回调"都能沿**生产代码路径**断言,不需要在测试里
 * 复刻一份宿主逻辑(那种写法会让用例自己证明自己)。主列表(单列表)的宿主是 MainActivity,
 * 它的两个返回挂载点单独用真实启动的 Activity 断言(见文件末尾 §主列表)。
 *
 * ## 返回键的硬要求(评审 I10)
 * 多选态按返回**只看 mode、不看选中数**:已选 0 条时按返回同样必须"退出多选并消费"。
 * 因此 beforeHide 必须**执行 exit 并返回 true**,只返回 `selection.mode` 会让 0 条时退不掉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SelectionWiringTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before
    fun installFakeRepository() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = NoticeRepository(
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
    // 会话详情:适配器 ←→ 选择态的接线
    // ============================================================

    private fun msg(id: String, content: String = "正文 $id") = NoticeMessageEntity(
        id = id,
        topic = TOPIC,
        title = "标题 $id",
        content = content,
        timestamp = 1_000L,
    )

    /** 生产路径建 view:`load()` 设 topic 并装点击回调,`setMessages()` 过滤 + 反转(最新在下)。 */
    private fun detailWith(
        vararg messages: NoticeMessageEntity,
        opened: MutableList<String>? = null,
    ): ConversationDetailView {
        val view = ConversationDetailView(ctx)
        view.load(
            TOPIC,
            onBack = {},
            onSend = { _, _, _ -> },
            onOpenMessage = { opened?.add(it) },
        )
        view.setMessages(messages.toList())
        return view
    }

    private fun adapterOf(view: ConversationDetailView): ConversationAdapter {
        val list = view.findViewById<RecyclerView>(R.id.detailList)
        return list.adapter as ConversationAdapter
    }

    /** 直接驱动真实适配器实例的绑定(与 MessageRenderPointsTest 同款:不依赖测量/布局)。 */
    private fun boundHolder(view: ConversationDetailView, index: Int): RecyclerView.ViewHolder {
        val adapter = adapterOf(view)
        // ListAdapter 异步 diff:等 submit 落地后再绑定(断言不变)。
        adapter.awaitIndexReady(index)
        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.onBindViewHolder(holder, index)
        return holder
    }

    private fun barOf(view: ConversationDetailView): View = view.findViewById(R.id.selectionBar)

    /** ① 长按条目进入多选,且该条被选中(真实适配器 + 真实选择态)。 */
    @Test
    fun longPressOnBubbleEntersSelectionAndSelectsThatItem() {
        val view = detailWith(msg("m1"))
        assertFalse("初始不在多选态", view.selection.mode)

        val holder = boundHolder(view, 0)
        assertTrue("长按必须被消费(否则会弹出系统上下文菜单)", holder.itemView.performLongClick())

        assertTrue("长按条目必须进入多选态", view.selection.mode)
        assertEquals("长按的那条必须被选中", setOf("m1"), view.selection.selected)
        assertEquals("工具条必须显示出来", View.VISIBLE, barOf(view).visibility)
        assertEquals(
            "工具条文案走 strings.xml(已选 %1\$d 条)",
            "已选 1 条",
            barOf(view).findViewById<TextView>(R.id.selectionCount).text.toString(),
        )
    }

    /**
     * ①b 正文上的长按也必须进多选:MessageBodyView 的子 View 已把长按转发给容器(Task 8),
     * 适配器只要在**正文容器**上挂监听即可 —— 本条钉住那个监听确实挂了。
     */
    @Test
    fun longPressOnBubbleBodyEntersSelectionToo() {
        val view = detailWith(msg("m1"))
        val holder = boundHolder(view, 0)
        val body = holder.itemView.findViewById<View>(R.id.bubbleBody)

        assertTrue("正文上的长按同样要被消费", body.performLongClick())
        assertTrue("在正文上长按也必须进入多选态", view.selection.mode)
        assertEquals(setOf("m1"), view.selection.selected)
    }

    /** ② 多选态点条目 = 切换勾选(不再是"打开详情")。 */
    @Test
    fun tapInSelectionModeTogglesSelection() {
        val opened = mutableListOf<String>()
        // setMessages 会 reversed(最新在下)⇒ index 0 是 m2、index 1 是 m1。
        val view = detailWith(msg("m1"), msg("m2"), opened = opened)
        view.selection = SelectionState(mode = true, selected = setOf("m1"))

        val holder = boundHolder(view, 0) // m2
        holder.itemView.performClick()
        assertEquals("多选态点未选条目应把它加进来", setOf("m1", "m2"), view.selection.selected)
        assertTrue("切换勾选不得退出多选态", view.selection.mode)
        assertTrue("多选态点条目不得打开消息详情", opened.isEmpty())

        boundHolder(view, 0).itemView.performClick()
        assertEquals("再点一次应取消该条", setOf("m1"), view.selection.selected)
    }

    /** ⑦(回归)非多选态点条目仍走既有的打开详情语义。 */
    @Test
    fun tapOutsideSelectionModeStillOpensMessage() {
        val opened = mutableListOf<String>()
        val view = detailWith(msg("m1"), opened = opened)

        boundHolder(view, 0).itemView.performClick()
        assertEquals("非多选态点条目必须仍打开消息详情", listOf("m1"), opened)
        assertFalse("点条目不得意外进入多选态", view.selection.mode)
    }

    /**
     * ③ 多选态 + **已选 0 条** 时按返回:必须退出多选并消费返回键(评审 I10)。
     * 同时用真实 [OverlayStack] 走一遍覆盖层挂载点:层不得关闭。
     */
    @Test
    fun backInSelectionModeWithZeroSelectedStillExitsSelection() {
        val view = detailWith(msg("m1"))
        view.selection = SelectionState(mode = true, selected = emptySet())

        val stack = OverlayStack<View>({ it.visibility == View.VISIBLE }, { it.visibility = View.GONE })
        stack.register(view, beforeHide = { view.onBackIntercept() })
        view.visibility = View.VISIBLE

        assertTrue("0 条时按返回也必须消费", stack.handleBack())
        assertFalse("0 条时按返回也必须退出多选态(只看 mode,不看选中数)", view.selection.mode)
        assertEquals("覆盖层不得被关闭(多选优先于关层)", View.VISIBLE, view.visibility)
        assertEquals("退出多选后工具条必须收起", View.GONE, barOf(view).visibility)
    }

    /** ④ 已选 0 条时「删除」置灰;有选中项时才可用(且仍不弹窗)。 */
    @Test
    fun deleteButtonIsDisabledWhenNothingSelected() {
        val view = detailWith(msg("m1"))
        var deletes = 0
        view.onDeleteSelected = { deletes++ }

        view.selection = SelectionState(mode = true, selected = emptySet())
        val delete = barOf(view).findViewById<View>(R.id.selectionDelete)
        assertEquals("0 条时工具条仍显示(只是删除置灰)", View.VISIBLE, barOf(view).visibility)
        assertFalse("已选 0 条时删除按钮必须 disabled", delete.isEnabled)
        delete.performClick()
        assertEquals("disabled 的删除按钮不得触发删除", 0, deletes)

        view.selection = SelectionState(mode = true, selected = setOf("m1"))
        assertTrue("有选中项时删除按钮必须可用", delete.isEnabled)
    }

    /**
     * ⑤ 删除回调:工具条「删除」→ 适配器的 onDeleteSelected → 宿主注入的 onDeleteSelected。
     * (确认框与 `vm.deleteMessages` 在宿主 MainActivity 侧;本层只保证回调链通。)
     */
    @Test
    fun deleteButtonInvokesOnDeleteSelected() {
        val view = detailWith(msg("m1"))
        var deletes = 0
        view.onDeleteSelected = { deletes++ }
        assertNotNull("适配器必须接上宿主的删除回调", adapterOf(view).onDeleteSelected)
        view.selection = SelectionState(mode = true, selected = setOf("m1"))

        barOf(view).findViewById<View>(R.id.selectionDelete).performClick()
        assertEquals("点删除必须回调宿主(由宿主弹确认框)", 1, deletes)
    }

    /** 工具条「取消」= 退出多选(选中项一并清空)。 */
    @Test
    fun cancelButtonExitsSelection() {
        val view = detailWith(msg("m1"))
        view.selection = SelectionState(mode = true, selected = setOf("m1"))

        barOf(view).findViewById<View>(R.id.selectionCancel).performClick()
        assertFalse("取消必须退出多选", view.selection.mode)
        assertTrue("取消必须清空选中项", view.selection.selected.isEmpty())
        assertEquals(View.GONE, barOf(view).visibility)
    }

    // ============================================================
    // 勾选态视觉标记(评审 I-1:破坏性删除前必须看得见"要删哪条")
    // ============================================================

    /**
     * 选中气泡行必须**看得见**:`isActivated = true` 且 `foreground != null`;
     * 未选中行两者都必须是 false/null。
     *
     * 为什么要有这条:删除是破坏性操作,而工具条只报"已选 N 条" —— 列表一滚,用户就不知道
     * 要删的是哪几条。**变异验证**:删掉适配器里 `isActivated`/`foreground` 两行,本例必红。
     */
    @Test
    fun selectedBubbleRowIsVisuallyMarked() {
        val view = detailWith(msg("m1"), msg("m2"))
        view.selection = SelectionState(mode = true, selected = setOf("m1"))

        // setMessages 反转(最新在下)⇒ index 0 = m2(未选)、index 1 = m1(选中)。
        val picked = boundHolder(view, 1)
        assertTrue("选中气泡行必须 isActivated", picked.itemView.isActivated)
        assertNotNull("选中气泡行必须有可见的勾选标记(foreground 覆盖层)", picked.itemView.foreground)

        val unpicked = boundHolder(view, 0)
        assertFalse("未选中的气泡行不得 isActivated", unpicked.itemView.isActivated)
        assertNull("未选中的气泡行不得带勾选标记", unpicked.itemView.foreground)
    }

    /** 会话详情适配器的 selection setter 同样必须刷新(与 MessageAdapter 那条对称,评审 M-6)。 */
    @Test
    fun conversationAdapterSelectionSetterRefreshesRows() {
        val view = detailWith(msg("m1"))
        val adapter = adapterOf(view)
        var observed = 0
        adapter.registerAdapterDataObserver(object : AdapterDataObserver() {
            override fun onChanged() { observed++ }
        })
        view.selection = SelectionState(mode = true, selected = setOf("m1"))
        assertTrue("会话详情 selection setter 必须 notifyDataSetChanged(否则勾选态不重绘)", observed >= 1)
    }

    // ============================================================
    // 主列表(单列表):MessageAdapter 的契约
    // ============================================================

    private fun listAdapter(first: NoticeMessageEntity) = MessageAdapter { }.apply {
        submit(listOf(first))
    }

    /** 主列表长按 = 请求宿主"进入多选并选中该条"(适配器不自己改状态,状态归宿主)。 */
    @Test
    fun listAdapterLongPressAsksHostToEnterSelection() {
        val adapter = listAdapter(msg("m1"))
        val entered = mutableListOf<NoticeMessageEntity>()
        adapter.onSelectionEnter = { entered += it }
        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.onBindViewHolder(holder, 0)

        assertTrue("列表条目的长按必须被消费", holder.itemView.performLongClick())
        assertEquals("长按必须把该条报给宿主 enter", listOf("m1"), entered.map { it.id })

        // 正文上的长按走的是同一条转发链(子 View → MessageBodyView → 适配器监听)。
        (holder.itemView as MessageItemView).bodyView.performLongClick()
        assertEquals("正文长按同样必须报给宿主", 2, entered.size)
    }

    /** 主列表在多选态下点条目 = 切换勾选;非多选态仍打开详情。 */
    @Test
    fun listAdapterTapTogglesOnlyInSelectionMode() {
        var clicked: NoticeMessageEntity? = null
        val adapter = MessageAdapter { clicked = it }
        adapter.submit(listOf(msg("m1")))
        adapter.awaitCurrentListSize(1)
        val toggles = mutableListOf<String>()
        adapter.onSelectionToggle = { toggles += it.id }
        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.onBindViewHolder(holder, 0)

        holder.itemView.performClick()
        assertEquals("非多选态点条目必须打开详情", "m1", clicked?.id)
        assertTrue("非多选态不得触发切换", toggles.isEmpty())

        adapter.selection = SelectionState(mode = true, selected = setOf("m1"))
        adapter.onBindViewHolder(holder, 0)
        holder.itemView.performClick()
        assertEquals("多选态点条目必须请求切换", listOf("m1"), toggles)
        assertEquals("多选态点条目不得再打开详情", "m1", clicked?.id)
    }

    /**
     * 主列表的 `selection` setter 必须刷新列表(勾选态重绘)。
     * 不刷新时,绑定过的条目会停在旧监听/旧勾选态上 —— 长按已经进多选、点条目却仍打开详情。
     */
    @Test
    fun listAdapterSelectionSetterRefreshesRows() {
        val adapter = listAdapter(msg("m1"))
        var observed = 0
        adapter.registerAdapterDataObserver(object : AdapterDataObserver() {
            override fun onChanged() { observed++ }
        })
        adapter.selection = SelectionState(mode = true, selected = setOf("m1"))
        assertTrue("selection setter 必须 notifyDataSetChanged(否则勾选态/监听不刷新)", observed >= 1)
    }

    /**
     * 主列表(MessageAdapter)的勾选态视觉标记 —— 与会话详情同构。
     * 额外守一条**列表复用**分支:同一个 holder 重绑到未选中行时,标记必须被清掉
     * (只写 `if (picked) ...` 不写 else,旧勾选会跟着滚动的行"串味")。
     */
    @Test
    fun listAdapterSelectedRowIsVisuallyMarked() {
        val adapter = MessageAdapter { }
        adapter.submit(listOf(msg("m1"), msg("m2")))
        adapter.awaitCurrentListSize(2)
        adapter.selection = SelectionState(mode = true, selected = setOf("m2"))

        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.onBindViewHolder(holder, 1) // m2(选中)
        assertTrue("列表选中行必须 isActivated", holder.itemView.isActivated)
        assertNotNull("列表选中行必须有可见的勾选标记(foreground 覆盖层)", holder.itemView.foreground)

        adapter.onBindViewHolder(holder, 0) // 复用同一 holder → m1(未选中)
        assertFalse("复用绑到未选中行必须清掉 isActivated", holder.itemView.isActivated)
        assertNull("复用绑到未选中行必须清掉 foreground", holder.itemView.foreground)
    }

    // ============================================================
    // 主列表:两个返回挂载点(真实启动 MainActivity)
    // ============================================================

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

    private fun MainActivity.back() = onBackPressedDispatcher.onBackPressed()

    private fun MainActivity.setListSelectionForTest(state: SelectionState) {
        MainActivity::class.java.getDeclaredField("listSelection").apply { isAccessible = true }.set(this, state)
        MainActivity::class.java.getDeclaredMethod("renderListSelection").apply { isAccessible = true }.invoke(this)
    }

    private fun MainActivity.listSelectionForTest(): SelectionState =
        MainActivity::class.java.getDeclaredField("listSelection").apply { isAccessible = true }
            .get(this) as SelectionState

    private fun MainActivity.openConversation(topic: String) {
        MainActivity::class.java.getDeclaredMethod("openConversation", String::class.java).apply {
            isAccessible = true
            invoke(this@openConversation, topic)
        }
    }

    /**
     * 挂载点 2(系统返回分发处):主列表多选态按返回 ⇒ 退出多选并消费,**不得**关覆盖层/退出 App。
     */
    @Test
    fun mainListBackConsumesSelectionBeforeOverlay() {
        val activity = launch()
        activity.setListSelectionForTest(SelectionState(mode = true, selected = setOf("m1")))
        val bar = activity.findViewById<View>(R.id.listSelectionBar)
        assertEquals("多选态工具条必须显示", View.VISIBLE, bar.visibility)

        activity.back()

        assertFalse("系统返回必须先消费主列表多选态", activity.listSelectionForTest().mode)
        assertEquals("退出多选后工具条必须收起", View.GONE, bar.visibility)
        assertFalse("消费返回键后不得退出 App", activity.isFinishing)
    }

    /**
     * 挂载点 1(会话详情覆盖层的 `beforeHide`):多选态按返回 ⇒ 退出多选,**页面不关**。
     * 这条钉的是 MainActivity 注册时真的传了 `beforeHide = { detailView.onBackIntercept() }`。
     */
    @Test
    fun conversationBackExitsSelectionWithoutClosingOverlay() {
        val activity = launch()
        val detail = activity.findViewById<View>(R.id.conversationDetail)
        activity.openConversation(TOPIC)
        assertEquals("开会话后覆盖层必须可见", View.VISIBLE, detail.visibility)
        val conversation = detail as ConversationDetailView
        conversation.selection = SelectionState(mode = true, selected = setOf("m1"))

        activity.back()

        assertFalse("会话详情多选态按返回必须退出多选", conversation.selection.mode)
        assertEquals("退出多选时不得关闭会话详情覆盖层", View.VISIBLE, detail.visibility)
        assertFalse("消费返回键后不得退出 App", activity.isFinishing)
    }

    // ============================================================
    // 过滤切换(终审 F1:可见集合缩小 ⇒ 不得留不可见选中项)
    // ============================================================

    /**
     * 点「未读」必须先丢弃多选态。
     *
     * 缺陷形态(评审实测):单列表多选选中 N 条 → 切「未读」→ `listSelection` 原样保留 ⇒ 工具条仍报
     * 「已选 N 条」、删除仍可用,但被过滤掉的行**已不可见**;极端情形在「全部」里选 5 条已读、切到
     * 「未读」(0 条可见)再删 ⇒ 5 条不可见消息被删。这违反本分支自己的验收口径
     * "破坏性删除前必须让用户看得见要删哪几条"。
     */
    @Test
    fun switchingToUnreadFilterExitsListSelection() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"))) }
        val activity = launch()
        activity.setListSelectionForTest(SelectionState(mode = true, selected = setOf("m1")))
        val bar = activity.findViewById<View>(R.id.listSelectionBar)
        assertEquals("前置:多选态工具条必须显示", View.VISIBLE, bar.visibility)

        activity.findViewById<View>(R.id.filterUnreadBtn).performClick()

        assertFalse(
            "切「未读」必须退出多选(被过滤掉的行不可见,不能留着选中态)",
            activity.listSelectionForTest().mode,
        )
        assertEquals("退出多选后工具条必须收起", View.GONE, bar.visibility)
    }

    /** 对称守卫:点「全部」同样先丢弃多选态 —— 两个按钮都得 exit,只修一个会留下另一半缺陷。 */
    @Test
    fun switchingToAllFilterExitsListSelection() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"))) }
        val activity = launch()
        activity.setListSelectionForTest(SelectionState(mode = true, selected = setOf("m1")))
        val bar = activity.findViewById<View>(R.id.listSelectionBar)

        activity.findViewById<View>(R.id.filterAllBtn).performClick()

        assertFalse("切「全部」同样必须退出多选", activity.listSelectionForTest().mode)
        assertEquals("退出多选后工具条必须收起", View.GONE, bar.visibility)
    }

    /**
     * 过滤值**任何来源**的变化(不只按钮点击)都不得留下不可见选中项 —— 守
     * [MainActivity.observeViewModel] 里 filter collect 的那道保险:直接改 ViewModel
     * (模拟将来的深链/恢复偏好等入口)也必须 exit。
     *
     * ⚠ 本条的点击路径不经过按钮监听(直接 setFilter),故它单独守住 collect 那一处;
     * 上面两条守按钮监听。两处都拆掉才等于把 F1 改回去。
     */
    @Test
    fun filterChangeFromViewModelExitsListSelectionToo() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"))) }
        val activity = launch()
        activity.setListSelectionForTest(SelectionState(mode = true, selected = setOf("m1")))
        val bar = activity.findViewById<View>(R.id.listSelectionBar)

        activity.viewModel.setFilter(FilterMode.UNREAD)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("过滤值变化(非按钮路径)同样必须退出多选", activity.listSelectionForTest().mode)
        assertEquals("退出多选后工具条必须收起", View.GONE, bar.visibility)
    }

    // ============================================================
    // 删除主链路(评审 I-2:确认框 → viewModel.deleteMessages → 落库 + 退出多选)
    // ============================================================

    /**
     * 确认框的标题文本。宿主用的是 **appcompat** 的 AlertDialog(不是 framework 的),所以
     * Robolectric 的 ShadowAlertDialog.getLatestAlertDialog() 拿不到它 —— 必须走
     * ShadowDialog.getLatestDialog() + 标题 TextView(appcompat 的 R.id.alertTitle)。
     */
    private fun alertTitleOf(dialog: AlertDialog): String? =
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()

    private fun MainActivity.messageAdapterForTest(): MessageAdapter =
        MainActivity::class.java.getDeclaredField("messageAdapter").apply { isAccessible = true }
            .get(this) as MessageAdapter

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
     * **删除主链路**的自动化守卫(评审 I-2)。
     *
     * 此前 13 例只测到"工具条 → 适配器 onDeleteSelected"这一层,把 MainActivity 里
     * `messageAdapter.onDeleteSelected = …` 与确认框里的 `viewModel.deleteMessages(ids)` 删掉,
     * 全量仍绿 —— 一条破坏性路径零守卫。本条用**真实 MainActivity**走完整条链路:
     * 预置 2 条消息 → 多选态选中 1 条 → 点工具条「删除」→ 确认框「删除」→
     * ① 那条从库里消失、另一条还在;② 多选态退出、工具条收起。
     */
    @Test
    fun deletingFromMainListToolbarRemovesTheRowAndExitsSelection() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"), msg("m2"))) }
        val activity = launch()
        val adapter = activity.messageAdapterForTest()
        assertNotNull(
            "宿主必须在 onCreate 里给 messageAdapter 注入 onDeleteSelected(否则工具条删除是死按钮)",
            adapter.onDeleteSelected,
        )

        // 多选态 + 选中 m2;renderListSelection 是生产的"状态 → 适配器/工具条"唯一落点。
        activity.setListSelectionForTest(SelectionState(mode = true, selected = setOf("m2")))
        assertEquals(
            "renderListSelection 必须把选择态同步给适配器",
            setOf("m2"),
            adapter.selection.selected,
        )

        // ⚠ 必须**在 listSelectionBar 作用域内**取按钮:会话详情覆盖层里也有同 id 的
        // selectionDelete(它是 activity_main 的子 View,只是 GONE),Activity 级 findViewById
        // 可能先命中那一个 —— 命中它会让本条"静默通过点击断言却什么也没发生"。
        val delete = activity.findViewById<View>(R.id.listSelectionBar)
            .findViewById<View>(R.id.selectionDelete)
        assertTrue("有选中项时工具条删除必须可用", delete.isEnabled)
        delete.performClick()

        val dialog = requireNotNull(ShadowDialog.getLatestDialog() as? AlertDialog) {
            "点删除必须弹二次确认框(破坏性操作不能一键即删)"
        }
        assertEquals(
            "单条删除的标题保持「这条」口径",
            activity.getString(R.string.delete_confirm_title),
            alertTitleOf(dialog),
        )

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        drainMainLooperUntil { runBlocking { db.dao().findById("m2") } == null }

        assertNull("确认后必须真的从库里删掉选中那条", runBlocking { db.dao().findById("m2") })
        assertNotNull("未选中的那条不得被删", runBlocking { db.dao().findById("m1") })
        assertFalse("删除确认后必须退出多选", activity.listSelectionForTest().mode)
        assertEquals(
            "退出多选后主列表工具条必须收起",
            View.GONE,
            activity.findViewById<View>(R.id.listSelectionBar).visibility,
        )
    }

    /**
     * 确认框标题按条数分档(评审 M-3):N>1 必须报数,否则"删 5 条"的弹窗看起来只删一条。
     * 否定按钮同时守一条:**取消确认框不得改数据、也不得退出多选**。
     */
    @Test
    fun deleteConfirmTitleReportsCountWhenMultipleRowsSelected() {
        runBlocking { db.dao().upsertAll(listOf(msg("m1"), msg("m2"))) }
        val activity = launch()
        activity.setListSelectionForTest(SelectionState(mode = true, selected = setOf("m1", "m2")))

        activity.findViewById<View>(R.id.listSelectionBar)
            .findViewById<View>(R.id.selectionDelete)
            .performClick()
        val dialog = requireNotNull(ShadowDialog.getLatestDialog() as? AlertDialog) {
            "点删除必须弹二次确认框"
        }
        assertEquals(
            "多条删除的标题必须报数(删除 %1\$d 条消息？)",
            activity.getString(R.string.delete_selected_title, 2),
            alertTitleOf(dialog),
        )

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertEquals(
            "取消确认框不得删除任何行",
            2,
            runBlocking { db.dao().findByIds(listOf("m1", "m2")).size },
        )
        assertTrue("取消确认框不得退出多选", activity.listSelectionForTest().mode)
    }

    private companion object {
        const val TOPIC = "notice"
    }
}
