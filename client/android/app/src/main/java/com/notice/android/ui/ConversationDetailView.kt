package com.notice.android.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ffi.ConnectionState

/**
 * 会话详情 view(覆盖显示于主界面之上,与 spec §2 片内路由一致)。
 *
 * - 返回条(detailBack/detailTitle)+ 消息列表(detailList)+ 发送栏(对齐主界面: 托盘 + 发送目标行 + composer);
 * - 消息加载为**简化实现**:由宿主在 `viewModel.messages` collect 时经 [setMessages] 喂入全量消息,
 *   本 view 按当前 topic 过滤展示(复用已加载列表,不新开 suspend 拉取;`recentByTopic` 留给按需加载优化);
 * - 置读(markTopicRead)由宿主在 `openConversation` 时经 `viewModel.openConversation(topic)` 完成;
 * - **I-A 气泡**:用 [ConversationAdapter] 渲染会话式气泡(本机右蓝/收到左灰,spec §4),点气泡 →
 *   经注入的 onOpenMessage 触达 `viewModel.openMessage(id)` 置读;
 * - **I-A 最新在下**:[setMessages] 过滤后在 submit 前 reverse(不改数据层 recent DESC);
 * - **发送目标行**默认 = 当前会话 topic(与主界面一致可用 [SendToPicker] 切到候选/自定义 topic)。
 */
class ConversationDetailView(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    private val title: TextView
    private val list: RecyclerView
    private val input: EditText
    private val send: Button
    private val back: TextView
    private val addBtn: Button
    private val attachTray: LinearLayout
    private val targetRow: TextView
    private val connDot: View
    private val connLabel: TextView
    /** Task 9 多选工具条(view_conversation_detail.xml,返回条下方,默认 GONE)。 */
    private val selectionBar: View
    /** Task 10:返回条右侧的「⋮」入口(无文字图标,点击弹 PopupMenu)。 */
    private val moreBtn: TextView

    private var topic: String? = null
    private var currentTarget: String = ""
    private var onOpenMessage: (String) -> Unit = {}
    /** Task 10:宿主注入的「清空该会话」动作(确认之后才调用;本 View 不持有 ViewModel)。 */
    private var onClearTopic: (() -> Unit)? = null
    private var atBottom = true          // 默认 true: 首屏/首次加载滚到最新(底部)
    private var loadedOnce = false
    private val adapter = ConversationAdapter { m -> onOpenMessage(m.id) }

    /**
     * 多选态(Task 9,spec §6.2)。**不可变状态的整体替换**:setter 里同步给适配器并重画工具条
     * (适配器的 setter 会 notifyDataSetChanged,勾选态与点击语义一起刷新)。
     */
    var selection: SelectionState = SelectionState()
        set(value) {
            field = value
            renderSelection()
        }

    /**
     * 宿主注入的「删除选中」动作(确认框 + `vm.deleteMessages` 都在宿主:本 View 不持有 ViewModel)。
     * 工具条点「删除」经 [ConversationAdapter.onDeleteSelected] 走到这里。
     */
    var onDeleteSelected: (() -> Unit)? = null

    init {
        LayoutInflater.from(context).inflate(R.layout.view_conversation_detail, this, true)
        title = findViewById(R.id.detailTitle)
        list = findViewById(R.id.detailList)
        input = findViewById(R.id.detailInput)
        send = findViewById(R.id.detailSend)
        back = findViewById(R.id.detailBack)
        addBtn = findViewById(R.id.detailAddBtn)
        attachTray = findViewById(R.id.detailAttachTray)
        targetRow = findViewById(R.id.detailTargetRow)
        connDot = findViewById(R.id.detailConnDot)
        connLabel = findViewById(R.id.detailConnLabel)
        selectionBar = findViewById(R.id.selectionBar)
        moreBtn = findViewById(R.id.detailMoreBtn)
        // Task 10:「⋮」在**构造期**接线(与返回键同理),不依赖 load() —— 单测可直接点它验菜单。
        moreBtn.setOnClickListener { anchor -> buildMoreMenu(anchor).show() }
        // 连接状态芯片(与主界面 connChip **同构**):colorChip 圆角底 + colorLine 1dp 描边 + 7dp 圆点 + 状态文字。
        // 底色/描边/圆点沿用主界面的程序化 GradientDrawable 口径(V1:不为 chip 新增 drawable 文件)。
        findViewById<LinearLayout>(R.id.detailConnChip).background =
            roundedBg(R.color.colorChip, 12, strokeColor = R.color.colorLine, strokeWidthDp = 1)
        connDot.background = ovalBg(R.color.colorGreen)
        // 附件托盘内容(文件/录音/图片灰态占位)与主界面同款。
        attachTray.addView(
            AttachTrayView(context),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = adapter
        // Task 9:适配器只报"意图",选择态归本 View(长按 enter / 多选态点击 toggle)。
        adapter.onSelectionEnter = { m -> selection = selection.enter(m.id) }
        adapter.onSelectionToggle = { m -> selection = selection.toggle(m.id) }
        adapter.onDeleteSelected = { onDeleteSelected?.invoke() }
        renderSelection()
        // 跟踪用户是否停在底部: 翻看旧消息时不自动拉到底, 靠近底部才跟随最新消息(mockup「最新在下」)。
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                atBottom = lm.findLastCompletelyVisibleItemPosition() >= lm.itemCount - 2
            }
        })
    }

    /** 打开某会话:置标题 + 记录 topic/当前发送目标 + 绑定返回/发送/打开消息/托盘/目标选择。
     *  U7:**签名变更** —— onSend 带发送回执(onResult(Boolean)), 视图只在成功时清输入框。 */
    fun load(
        topic: String,
        onBack: () -> Unit,
        onSend: (content: String, target: String, onResult: (Boolean) -> Unit) -> Unit,
        onOpenMessage: (String) -> Unit,
        onClearTopic: (() -> Unit)? = null,
    ) {
        this.topic = topic
        this.currentTarget = topic
        this.onOpenMessage = onOpenMessage
        this.onClearTopic = onClearTopic
        title.text = topic
        renderTargetRow()
        back.setOnClickListener { onBack() }
        send.setOnClickListener {
            input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { content ->
                // U7:先提交、按结果再清空 —— 失败保持输入(否则草稿凭空消失)。
                onSend(content, currentTarget) { ok -> if (ok) input.setText("") }
            }
        }
        // 附件入口已隐藏(2026-09-15 决策,AGENTS.md §11):detailAddBtn 置 gone、托盘恒收起
        // (attachTray 的 AttachTrayView 填充代码保留);恢复时把 addBtn 的点击监听从这里加回。
        targetRow.setOnClickListener {
            SendToPicker.show(context, currentTarget, listOf(topic, "notice", "notice/reply")) { tp ->
                currentTarget = tp
                renderTargetRow()
            }
        }
    }

    /** U7/I3:点消息列表**空白**收起发送栏(与主界面同款判定:ACTION_UP 且未命中任何 item)。
     *  监听必须挂在 detailList 上 —— 挂在根容器收不到列表区域内的 ACTION_DOWN(RecyclerView 为滚动消费)。 */
    fun setOnEmptyTap(onEmptyTap: () -> Unit) {
        list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.action == MotionEvent.ACTION_UP && rv.findChildViewUnder(e.x, e.y) == null) {
                    onEmptyTap()
                }
                return false
            }
        })
    }

    /** 发送目标行 span 渲染(与主界面 MainActivity.renderTargetRow 一致):「发送到:」灰 + target 蓝加粗 + 「▾」灰。 */
    private fun renderTargetRow() {
        val secondary = ContextCompat.getColor(context, R.color.textSecondary)
        val primary = ContextCompat.getColor(context, R.color.colorPrimary)
        val label = "发送到: "
        val chev = " ▾"
        val s = SpannableString(label + currentTarget + chev)
        var start = label.length
        s.setSpan(ForegroundColorSpan(secondary), 0, start, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(ForegroundColorSpan(primary), start, start + currentTarget.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(StyleSpan(Typeface.BOLD), start, start + currentTarget.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        start += currentTarget.length
        s.setSpan(ForegroundColorSpan(secondary), start, s.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        targetRow.text = s
    }

    /**
     * 返回条「⋮」菜单的唯一定义点(Task 10):目前只有「清空该会话」一项。
     *
     * 抽成函数便于单测直接断言条目(与 `MessageDetailView.buildCopyMenu` 同款,不必真弹 PopupMenu);
     * 生产路径由 init 的点击监听走 `buildMoreMenu(anchor).show()`。
     */
    internal fun buildMoreMenu(anchor: View? = null): PopupMenu {
        val menu = PopupMenu(context, anchor ?: moreBtn)
        menu.menu.add(MENU_GROUP, MENU_CLEAR_TOPIC, 0, R.string.clear_topic)
        menu.setOnMenuItemClickListener { item ->
            if (item.itemId == MENU_CLEAR_TOPIC) {
                requestClearTopic()
                true
            } else {
                false
            }
        }
        return menu
    }

    /**
     * 「⋮ → 清空该会话」:先退出多选态(Task 9 M-5 提醒),再弹二次确认;确认后由宿主清 topic。
     *
     * 为什么先退多选:工具条与「清空会话」是两种批量语义,叠在一起时用户无法判断
     * "清空"是清已选那几条还是整个会话 —— 先收起多选,再问"清空该会话"。
     * 确认框文案唯一来源 = strings.xml(clear_topic_confirm_title / clear_topic_confirm_msg)。
     */
    private fun requestClearTopic() {
        if (topic == null) return
        if (selection.mode) exitSelection()
        AlertDialog.Builder(context)
            .setTitle(R.string.clear_topic_confirm_title)
            .setMessage(R.string.clear_topic_confirm_msg)
            .setPositiveButton(R.string.action_delete) { _, _ -> onClearTopic?.invoke() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** 由宿主在 viewModel.messages collect 时喂入全量消息;按当前 topic 过滤展示,I-A:submit 前 reverse 最新在下。
     *  首次加载或用户仍在底部时自动滚动到最新一条(底部)。 */
    fun setMessages(messages: List<NoticeMessageEntity>) {
        val t = topic
        val filtered = if (t == null) emptyList() else messages.filter { it.topic == t }.reversed()
        val shouldScroll = !loadedOnce || atBottom
        adapter.submit(filtered) {
            if (adapter.itemCount > 0 && shouldScroll) {
                list.scrollToPosition(adapter.itemCount - 1)
            }
        }
        if (filtered.isNotEmpty()) loadedOnce = true
    }

    /** 退出多选:选中项一并清空(取消按钮与返回键共用)。 */
    fun exitSelection() {
        selection = SelectionState()
    }

    /**
     * 返回键拦截(Task 9,spec §6.3 的挂载点 1)。
     *
     * 供 `OverlayStack<View>` 的 `beforeHide` 直接调用 —— 那个栈的元素类型是 **View**,
     * 上面没有 `selection`,在注册处做强转既脆又容易在将来换层时崩;改为本方法自证身份。
     *
     * ⚠ 只看 [SelectionState.mode],**不看选中数**:已选 0 条时按返回同样必须退出多选
     * (评审 I10;只返回 `selection.mode` 的实现会让 0 条时退不掉)。
     *
     * @return true = 已消费这次返回键(页面保持可见);false = 交回覆盖层栈
     */
    fun onBackIntercept(): Boolean = if (selection.mode) {
        exitSelection()
        true
    } else {
        false
    }

    /** 把选择态落到工具条 + 适配器(工具条渲染逻辑在 ui/SelectionBar.kt,与主列表共用)。 */
    private fun renderSelection() {
        adapter.selection = selection
        renderSelectionBar(
            bar = selectionBar,
            state = selection,
            onDelete = { adapter.onDeleteSelected?.invoke() },
            onCancel = { exitSelection() },
        )
    }

    /**
     * 连接状态更新(宿主在连接状态 collect 时调用):文案 / 文字色 / 圆点色三处一起变。
     *
     * K90 真机实测:本页此前只有一根写死「已连接」的纯文本(且无人更新),断连时仍显示已连接。
     * 现在与主界面共用 [ConnectionStatus],并在 MainActivity 的状态更新路径里被调用。
     */
    fun setConnectionState(state: ConnectionState) {
        val color = ContextCompat.getColor(context, ConnectionStatus.colorRes(state))
        connLabel.text = context.getString(ConnectionStatus.labelRes(state))
        connLabel.setTextColor(color)
        (connDot.background as? GradientDrawable)?.setColor(color)
    }

    /** 与 MainActivity 同款的圆角底色 helper(圆角矩形, 可选 1dp 描边)。 */
    private fun roundedBg(
        fillRes: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(ContextCompat.getColor(context, fillRes))
        if (strokeColor != null) {
            setStroke(dp(strokeWidthDp), ContextCompat.getColor(context, strokeColor))
        }
    }

    /** 圆形底色(连接状态点,与主界面 connDot 同款)。 */
    private fun ovalBg(fillRes: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ContextCompat.getColor(context, fillRes))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private companion object {
        /** 「⋮」菜单条目 id / 分组(Task 10;目前只有「清空该会话」一项)。 */
        const val MENU_GROUP = 0
        const val MENU_CLEAR_TOPIC = 1
    }
}
