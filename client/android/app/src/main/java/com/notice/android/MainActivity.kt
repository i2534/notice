package com.notice.android

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.data.NoticeConfig
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.PrefsFreezeStats
import com.notice.android.data.backlogHint
import com.notice.android.data.isSuspendedRecovery
import com.notice.android.ffi.ConnectionState
import com.notice.android.service.FgsStartGuard
import com.notice.android.service.KeepAliveScheduler
import com.notice.android.service.NoticeService
import com.notice.android.data.Priority
import com.notice.android.notify.NotificationHelper
import com.notice.android.ui.AttachTrayView
import com.notice.android.ui.ComposerController
import com.notice.android.ui.ConnectionStatus
import com.notice.android.ui.ConversationDetailView
import com.notice.android.ui.FilterMode
import com.notice.android.ui.MessageAdapter
import com.notice.android.ui.MessageDetailView
import com.notice.android.ui.NoticeViewModel
import com.notice.android.ui.Organize
import com.notice.android.ui.OverlayStack
import com.notice.android.ui.SelectionState
import com.notice.android.ui.SendToPicker
import com.notice.android.ui.SessionListAdapter
import com.notice.android.ui.SettingsSheetController
import com.notice.android.ui.ThemeMode
import com.notice.android.ui.WindowInsetPadding
import com.notice.android.ui.filterUnread
import com.notice.android.ui.renderSelectionBar
import com.notice.android.ui.theme.ThemeController
import com.notice.android.util.E2eLaunchConfig
import com.notice.android.util.E2eTrustRoot
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 主界面(Task 6:组织方式 UI):
 *
 * - 接入 [NoticeViewModel](**M2**:factory 形参是 Application,传 `application` 而非 this);
 * - 按 [Organize] 在「会话列表([SessionListAdapter])」与「单列表([MessageAdapter])」间切换
 *   `listView` 的 adapter(两个 RecyclerView 视图共用同一 RecyclerView,仅切 adapter);
 * - 顶栏「会话列表/单列表」+ 列表顶部「全部/未读」分段 → `viewModel.setOrganize/setFilter`;
 * - **I-1 未读过滤**:单列表 UNREAD 时 submit(filterUnread(messages)),非 UNREAD 原样 submit(messages);
 * - **I-A 最新在下**:单列表在 submit 前 UI 层 reverse(最新在下,spec §3;不改数据层 recent DESC);
 * - 会话列表条目 → 会话详情([ConversationDetailView] 覆盖显示,经 `viewModel.openConversation` 置读);
 * - 连接由前台服务 [NoticeService] 常驻发起(连接配置 UI 属 Task 8 设置页)。
 *
 * **Task 8(设置页整合 + 偏好持久化 + 启动恢复)**:
 * - 顶栏程序化追加「设置」入口 → 独立设置页 view(‹ 返回),分组:显示(组织方式/主题,
 *   [SettingsAdapter] 分段)/连接(host/port/token/subscribeTopic 输入 + 保存并重连)/
 *   通知(双 channel 说明 + 打开系统通知设置)/设备(自启引导/忽略电池优化/存储/清空全部消息);
 * - 「组织方式」「主题」切换即 `setOrganize/setTheme` + `saveOrganize/saveTheme` +
 *   [ThemeController.apply](主题切换 setDefaultNightMode 可能触发 Activity 重建,
 *   连接/权限/服务启动均为幂等逻辑,兼容重建;重建后设置页随重建关闭,偏好已持久化);
 * - 启动恢复:onCreate 读 [NoticeConfigStore] 偏好 → `viewModel.setOrganize/setTheme` → `themeController.apply`。
 *
 * **M3**:已删除旧 `private inner class MessageAdapter : BaseAdapter()`(旧占位清单),
 * 统一使用 `com.notice.android.ui.MessageAdapter`(Task 5)。
 *
 * **Task 9(列表多选接线 + 返回键优先级,spec §6.2/§6.3)**:
 * - 主列表(单列表)**不是覆盖层** ⇒ 选择态 [listSelection] 由本 Activity 持有;系统返回分发与
 *   [showList](消息详情的 ‹)两处入口都在 [OverlayStack.handleBack] **之前**先问它
 *   ([exitListSelectionIfNeeded],只看 `mode`:已选 0 条也要能退回);
 * - 会话详情**是覆盖层** ⇒ 注册时传 `beforeHide = { detailView.onBackIntercept() }`
 *   (栈的元素类型是 View,字段引用比强转稳;多选 > 发送栏 > 关层);
 * - 删除:两条列表共用 [confirmDeleteSelection](文案唯一来源 = strings.xml,Task 10 的详情页删除复用)。
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val configStore by lazy { NoticeConfigStore(this) }
    private val repository by lazy { (application as NoticeApp).repository }

    /**
     * G3/D3:后台冻结统计(独立 prefs `notice_freeze_stats` —— 与 Task 2/6 的写入方同一组键)。
     * 只持有 applicationContext 的 prefs,**不持有 Activity 引用**;读损坏值由 PrefsFreezeStats 内部降级。
     */
    private val freezeStats by lazy { PrefsFreezeStats(applicationContext) }

    /** Task 4 三模式主题控制器(Task 8 接线:setTheme → apply)。 */
    private val themeController = ThemeController()

    /** 对外暴露给消息详情页([MessageDetailView])读取消息快照并发送回复。 */
    lateinit var viewModel: NoticeViewModel

    private lateinit var convBtn: TextView
    private lateinit var flatBtn: TextView
    private lateinit var filterAllBtn: TextView
    private lateinit var filterUnreadBtn: TextView
    // (2026-09-20 顶栏合并) 原 stateText / listHint / topRowDivider 已删除:
    // 未读数由未读角标承载;组织切换与过滤分段同处顶栏第二行, 不再有「列表顶部提示行」。
    /** G2: 主界面发送区容器(会话式下隐藏, spec §3 发送栏在会话详情内)。 */
    private lateinit var mainSendBar: View
    /** 单列表(最新在下): 用户是否在底部; 在底部才自动滚到最新, 翻看旧消息不打断。 */
    private var singleListAtBottom = true
    // ---- V1 顶栏视觉:连接徽标(点 + 文字)/ 未读角标 / 设置入口(矢量 ic_ms_settings) ----
    private lateinit var connDot: View
    private lateinit var connLabel: TextView
    private lateinit var unreadBadge: TextView
    private lateinit var settingsBtn: ImageView
    private lateinit var listView: RecyclerView
    /** Wave 2 Batch 3:列表区空态(未配置引导 / 已配置但为空)。 */
    private lateinit var emptyState: View
    private lateinit var emptyText: TextView
    private lateinit var emptyGoSettings: View
    /** Task 9:主列表(单列表)的多选工具条(activity_main.xml,listView 上方)。 */
    private lateinit var listSelectionBar: View
    private lateinit var detailView: ConversationDetailView
    private lateinit var contentInput: EditText
    private lateinit var targetRow: TextView
    private lateinit var sendBtn: Button
    private lateinit var addBtn: Button
    private lateinit var attachTray: LinearLayout

    // ---- U7 发送栏展开/收起:两块屏幕**各持一个状态机**(草稿互不污染,返回键按屏消费) ----
    /** 主界面发送栏状态机(默认收起,只剩右下圆钮)。 */
    private val composer = ComposerController()

    /** 会话详情发送栏状态机(与主界面独立;切换时草稿不互相污染)。 */
    private val convComposer = ComposerController()

    /** Ruling R:上一次打开的会话 topic —— 只有 topic 真的变了才重置会话详情草稿(同一会话重进不清)。 */
    private var convTopic: String? = null


    /** U5-P2:覆盖层的 z 序即注册顺序(先注册者在下),返回键只关栈顶可见层。 */
    private val overlayStack = OverlayStack<View>(
        isVisible = { it.visibility == View.VISIBLE },
        hide = { it.visibility = View.GONE },
    )

    /** 设置页控制器(Wave 3 Batch 2 拆离);onCreate 里在 viewModel 就绪后初始化。 */
    private lateinit var settingsController: SettingsSheetController


    /** 当前发送目标(默认 `notice`,与 targetRow 初始文案一致;经 SendToPicker 候选/自定义切换)。 */
    private var currentTarget: String = "notice"

    private val sessionListAdapter = SessionListAdapter { item -> openConversation(item.topic) }
    private val messageAdapter = MessageAdapter { m -> openMessage(m.id) }

    // ---- Task 9 主列表多选态(spec §6.2) ----
    /**
     * 单列表的多选态。主列表**不是覆盖层**(全仓仅 3 处 register:会话详情/消息详情/设置页),
     * 所以选择态由 Activity 自己持有,返回键在 [registerBackHandler] 里先问它(挂载点 2)。
     */
    private var listSelection = SelectionState()

    /** API33+ POST_NOTIFICATIONS 运行时权限(manifest 已声明;结果回调仅打点,未授权不阻塞功能)。 */
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // 占位打点:未授权时通知不弹(Android 13+ 系统默认拒绝),连接/列表/发送不受影响。
        Toast.makeText(
            this,
            if (granted) "通知权限已授予" else "通知权限未授予(仅影响通知)",
            Toast.LENGTH_SHORT,
        ).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // 2026-09-23:targetSdk=35 在 Android 15+/16 被强制 edge-to-edge(K90/刘海屏报「顶栏点不到」),
        // 给根容器补系统栏/刘海 padding;非 edge-to-edge 机型 inset 已被 DecorView 消费 ⇒ 收到 0,严格 no-op。
        WindowInsetPadding.padRoot(findViewById(R.id.root))

        // E2E(仅 debug):adb 注入连接参数 → 走正常加密 store 落盘,随后 NoticeService 按新配置连接。
        if (BuildConfig.DEBUG) {
            E2eLaunchConfig.from(intent)?.let { e2e ->
                val old = configStore.load()
                // 两 URL 直接来自 extras(broker/http;旧 host/port 兼容推导见 E2eLaunchConfig.from)。
                // 必须容错:save() 加密失败会抛异常(策略是不降级写明文),不能让它崩掉 onCreate。
                val saved = runCatching {
                    configStore.save(NoticeConfig(e2e.brokerUrl, e2e.httpUrl, e2e.token, e2e.topic, old.autoConnect))
                }
                if (saved.isFailure) {
                    NoticeLog.e("E2E", "配置注入失败,后续断言必然失败", saved.exceptionOrNull())
                } else {
                    // organize 与 CA 注入各自容错:偏好写失败不该拖垮连接;非法 base64 更绝不能崩 onCreate
                    // (失败 = 不注入信任根,后续以清晰的 TLS 错误暴露,而不是启动即崩)。
                    runCatching { e2e.organize?.let { configStore.saveOrganize(it) } }   // flat = 单列表(第 9 步资源断言依赖)
                        .onFailure { NoticeLog.e("E2E", "organize 注入失败", it) }
                    runCatching {
                        E2eTrustRoot.pem = e2e.caPemBase64?.let {
                            String(android.util.Base64.decode(it, android.util.Base64.DEFAULT))
                        }
                    }.onFailure {
                        E2eTrustRoot.pem = null
                        NoticeLog.e("E2E", "CA base64 解码失败,不注入信任根(后续将以 TLS 错误暴露)", it)
                    }
                    NoticeLog.i("E2E", "config injected broker=" + e2e.brokerUrl + " http=" + e2e.httpUrl + " organize=" + e2e.organize + " topic=" + e2e.topic)
                }
            }
        }

        bindViews()
        // 注册顺序必须与真实 z 序一致(先注册 = 低 z)。
        // 实测 z 序:conversationDetail 是 activity_main.xml:325-329 的 XML 子 View(子 1),
        // 而 settingsView 由 SettingsSheetController 追加到同一父容器成为**子 2** ⇒ 设置页在会话详情之上。
        // 所以:先注册 detailView,再注册 settingsView。
        // U7:afterHide 只做「把会话详情发送栏收回默认收起态」;关闭动作本身仍由 OverlayStack 的
        // 通用 hide(visibility = GONE)完成 —— ‹ 与系统返回键都走 handleBack(), 不再各自隐藏。
        // Task 9:beforeHide = 会话详情的多选态拦截。**必须用字段引用** detailView ——
        // 本栈是 OverlayStack<View>,元素上没有 selection/onBackIntercept,在注册处强转既脆又易崩;
        // 由 ConversationDetailView.onBackIntercept() 自证身份(多选 > 发送栏 > 关层)。
        overlayStack.register(detailView, beforeHide = { detailView.onBackIntercept() }) {
            // U7:会话详情被覆盖层栈关闭(系统返回 / ‹)时,把该屏发送栏恢复为默认收起态 ——
            // 否则不可见屏幕的展开态会在下一次返回时先被消费(屏幕无变化)。
            convComposer.collapseByGrabber()
            applyComposerState(ComposerScreen.CONV)
        }
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = sessionListAdapter   // 默认会话式;按 organize 切换
        registerBackHandler()
        // Task 9:两处列表的多选接线。适配器只报意图(长按 enter / 多选态点击 toggle),
        // 状态与工具条归宿主;删除动作走同一条确认框(文案唯一来源 = strings.xml)。
        messageAdapter.onSelectionEnter = { m -> enterListSelection(m.id) }
        messageAdapter.onSelectionToggle = { m -> toggleListSelection(m.id) }
        messageAdapter.onDeleteSelected = {
            confirmDeleteSelection(listSelection) { exitListSelection() }
        }
        detailView.onDeleteSelected = {
            confirmDeleteSelection(detailView.selection) { detailView.exitSelection() }
        }
        renderListSelection()

        // M2:factory 形参是 Application,不是 Activity → 传 application。
        viewModel = ViewModelProvider(
            this,
            NoticeViewModel.factory(application, repository, NoticeConfigStore(this)),
        ).get(NoticeViewModel::class.java)

        settingsController = SettingsSheetController(
            activity = this,
            configStore = configStore,
            freezeStats = freezeStats,
            scope = scope,
            viewModelProvider = { viewModel },
            repositoryProvider = { repository },
            themeController = themeController,
            overlayStack = overlayStack,
            settingsParent = { detailView.parent as ViewGroup },
            onOrganizeSelected = ::onOrganizeSelected,
            onClearAll = ::confirmClearAll,
            onBeforeShow = {
                collapseComposersUnderOverlay()
                if (listSelection.mode) exitListSelection()
            },
        )

        // Task 8 启动恢复:偏好(organize/theme)→ ViewModel → 主题应用。
        // setDefaultNightMode 若与上次生效模式不同会触发 Activity 重建,onCreate 重跑后
        // restore 幂等(模式已一致不再重建);权限请求/前台服务启动均为幂等,连接由 NoticeService 常驻,兼容重建。
        restorePreferences()
        // G8: 状态栏/导航栏随主题(资源侧给底色, 这里按**实际生效的明暗**设置图标明暗)
        applySystemBars()

        observeViewModel()
        // R12 F8 + G3/D3:离线积压汇总提示 —— 回前台后窗口内补回的消息用 Toast 汇总告知(不改既有通知门控)。
        // G3 强化:①文案区分「后台挂起」/「普通离线」(suspended = FreezeStats 最近恢复时刻在窗口内);
        //          ②同日最多提示一次(hintShownToday/markHintShown);
        //          ③**抑制提示时仍必须消费**(backlogHint.consume)—— 否则 _backlog 跨天累积,
        //            次日提示会报出跨天累计数。清除点仍只有 consumeBacklog() 一个,不新增第二个。
        // Wave 2 Batch 3:与 observeViewModel 同款 repeatOnLifecycle(STARTED),后台不空转收集。
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.backlog.collect { n ->
                    val now = System.currentTimeMillis()
                    val suspended = isSuspendedRecovery(freezeStats.lastResumeAtMs(), now)
                    val hint = backlogHint(n, suspended, freezeStats.hintShownToday(now))
                    hint.text?.let {
                        Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                        freezeStats.markHintShown(now)
                    }
                    if (hint.consume) repository.consumeBacklog()
                }
            }
        }
        wireControls()
        // U7:两屏发送栏初态都是收起(只剩右下圆钮);展开只发生在点圆钮之后。
        applyComposerState(ComposerScreen.MAIN)
        applyComposerState(ComposerScreen.CONV)
        requestNotificationPermissionIfNeeded()
        // R12 F7:API31+ 未授予精确闹钟权限时给出最轻一档引导(Toast + 跳系统授权页)。
        guideExactAlarmIfNeeded()
        // 启动前台服务(常驻连接 + 后台消息通知;App 在前台时启动不受后台限制)。
        // R12 F3/F4:经 FgsStartGuard —— 系统拒绝时记日志并降级,不得崩溃。
        FgsStartGuard.start(this, NoticeService::class.java)
        // 再提醒深链:通知 PendingIntent 带 EXTRA_OPEN_MESSAGE_ID 时打开对应消息详情。
        handleOpenMessageDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenMessageDeepLink(intent)
    }

    /**
     * 消费提醒通知深链 [NotificationHelper.EXTRA_OPEN_MESSAGE_ID]:
     * 取出后立即 `removeExtra`(防旋转重建/重复投递时重复打开);
     * 已在内存列表里直接打开,否则异步等待该消息进入列表后打开,超时找不到则安全忽略。
     */
    private fun handleOpenMessageDeepLink(intent: Intent?) {
        val messageId = intent?.getStringExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID)
        if (!::viewModel.isInitialized) return
        if (viewModel.messages.value.any { it.id == messageId }) {
            openMessage(messageId)
            return
        }
        scope.launch {
            val found = withTimeoutOrNull(3_000L) {
                runCatching {
                    viewModel.messages.first { list -> list.any { it.id == messageId } }
                }.getOrNull()
            }
            if (found != null) openMessage(messageId)
        }
    }

    /**
     * G8 状态栏/导航栏跟随主题。
     *
     * 底色由主题的 `android:statusBarColor`/`android:navigationBarColor`(=@color/surface, 深浅自动覆盖)提供;
     * 这里按 `uiMode` 现算"当前是否深色"来设图标明暗 —— 比只靠 values-night 更稳:
     * 用户选「浅色」但系统是深色时, AppCompatDelegate 会把应用配置切到浅色, 此处以应用配置为准。
     */
    private fun applySystemBars() {
        val surface = ContextCompat.getColor(this, R.color.surface)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = surface
            window.navigationBarColor = surface
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    /** 返回键:交给覆盖层栈(只关栈顶可见层);栈内无可关层 ⇒ 重分发走系统默认(退出 App)。 */
    private fun registerBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Task 9(挂载点 2):主列表不是覆盖层,多选态必须在栈之前消费返回键 ——
                // 否则会先关掉底下的页面/直接退出 App。只看 mode:已选 0 条同样要能退回去(I10)。
                if (exitListSelectionIfNeeded()) return
                // U5-P2:覆盖层栈统一处理(栈顶可见层);处理不了 ⇒ 禁用自身并重分发,走系统默认(退出 App)。
                // 重分发后必须重新启用,否则回调永久禁用 → 之后按返回直接退出应用。
                if (!overlayStack.handleBack()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    private fun bindViews() {
        convBtn = findViewById(R.id.convBtn)
        flatBtn = findViewById(R.id.flatBtn)
        filterAllBtn = findViewById(R.id.filterAllBtn)
        filterUnreadBtn = findViewById(R.id.filterUnreadBtn)
        mainSendBar = findViewById(R.id.mainSendBar)
        // ---- V1 顶栏视觉绑定 ----
        connDot = findViewById(R.id.connDot)
        connLabel = findViewById(R.id.connLabel)
        unreadBadge = findViewById(R.id.unreadBadge)
        settingsBtn = findViewById(R.id.settingsBtn)
        listView = findViewById(R.id.listView)
        emptyState = findViewById(R.id.emptyState)
        emptyText = findViewById(R.id.emptyText)
        emptyGoSettings = findViewById(R.id.emptyGoSettings)
        // 未配置引导:点「去设置」直接打开设置页。
        emptyGoSettings.setOnClickListener { settingsController.show() }
        listSelectionBar = findViewById(R.id.listSelectionBar)
        detailView = findViewById(R.id.conversationDetail)
        // 跟踪单列表是否停在底部(最新在下): 在底部才随新消息自动滚到底, 翻看旧消息不打断。
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                singleListAtBottom = lm.findLastCompletelyVisibleItemPosition() >= lm.itemCount - 2
            }
        })
        contentInput = findViewById(R.id.contentInput)
        targetRow = findViewById(R.id.targetRow)
        sendBtn = findViewById(R.id.sendBtn)
        addBtn = findViewById(R.id.addBtn)
        attachTray = findViewById(R.id.attachTray)
        // 托盘内容由 AttachTrayView 填充(文件/录音/图片灰态占位;activity_main.xml 仅保留容器 id)。
        attachTray.addView(
            AttachTrayView(this),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        // V1:顶栏圆角底色由代码设置(GradientDrawable,避免新增 drawable 文件)——连接徽标
        // (圆角 12dp colorChip 底 + 1dp colorLine 描边)、未读角标(蓝底胶囊)、(内部为 ic_ms_settings 的 ImageView 34dp 圆角 10dp)、
        // 组织分段容器(colorChip 底)。「设置」入口改为布局内置 settingsBtn,不再程序化追加按钮。
        findViewById<LinearLayout>(R.id.connChip).background =
            roundedBg(R.color.colorChip, 12, strokeColor = R.color.colorLine, strokeWidthDp = 1)
        connDot.background = ovalBg(R.color.colorGreen)
        unreadBadge.background = roundedBg(R.color.colorUnread, 10)
        // G0: gear / 两个分段容器对齐 mockup .head .gear 与 .seg 的 --softbg(与 .conn 的 --chip 区分)
        settingsBtn.background = roundedBg(R.color.colorSoftbg, 10)
        findViewById<LinearLayout>(R.id.organizeSeg).background = roundedBg(R.color.colorSoftbg, 10)
        findViewById<LinearLayout>(R.id.filterSeg).background = roundedBg(R.color.colorSoftbg, 10)
        // 发送目标行默认文案用 span 渲染(灰标签 + 蓝值 + 灰▾), 覆盖布局内初始纯文本。
        renderTargetRow(currentTarget)
    }

    /** 观察 ViewModel:组织切换 / 会话列表 / 单列表(I-1 未读过滤)/ 会话详情消息 / 过滤按钮态。 */
    private fun observeViewModel() {
        // Wave 2 Batch 3:全部 UI Flow 收集收敛到 lifecycleScope + repeatOnLifecycle(STARTED):
        // 每个 Flow 各起一个子协程(在 STARTED 块内 launch),进后台即取消收集、不空转,
        // 回前台自动重订阅(StateFlow 首帧即当前值,无丢帧)。
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.organize.collect { org ->
                        listView.adapter = when (org) {
                            Organize.CONV -> sessionListAdapter
                            Organize.FLAT -> messageAdapter
                        }
                        updateOrganizeButtons(org)
                        // U7: 发送栏不再随组织方式自动可见 —— 默认收起, 只有点右下圆钮才展开。
                        // 切组织方式不会收起发送栏;若此刻正展开且在输入, 先把现场回存 draft,
                        // 否则 apply 的展开分支会用旧 draft 覆盖输入框(真机实测:整段未发输入被清空)。
                        if (composer.expanded) composer.draft = contentInput.text.toString()
                        applyComposerState(ComposerScreen.MAIN)
                        // 切到单列表: 重置"在底部"并立即滚到最新(底部)。post 延迟到布局完成。
                        if (org == Organize.FLAT) {
                            singleListAtBottom = true
                            listView.post { listView.scrollToPosition((messageAdapter.itemCount - 1).coerceAtLeast(0)) }
                        }
                    }
                }
                launch {
                    viewModel.sessions.collect {
                        val wasAtTop = listView.adapter === sessionListAdapter && !listView.canScrollVertically(-1)
                        sessionListAdapter.submit(it) {
                            if (wasAtTop && listView.adapter === sessionListAdapter && sessionListAdapter.itemCount > 0) {
                                listView.scrollToPosition(0)
                            }
                        }
                        updateEmptyState(hasItems = it.isNotEmpty())
                    }
                }
                launch {
                    // I-1:单列表未读过滤——UNREAD 时 submit(filterUnread(messages)),非 UNREAD 原样 submit(messages);
                    // I-A:UI 层 reverse 最新在下(spec §3;reversed() 返回新视图不改原列表,数据层 recent DESC 不动)。
                    // 用 combine(messages, filter):切换 filter 时无需等新消息即重过滤(与 sessions 内部 combine 行为一致)。
                    combine(viewModel.messages, viewModel.filter) { msgs, f ->
                        val base = if (f == FilterMode.UNREAD) filterUnread(msgs) else msgs
                        base.reversed()
                    }.collect {
                        // ListAdapter.submitList 为异步 diff:必须在 commit 回调里读最新 itemCount 并滚到底部,
                        // 否则同步行读到的仍是旧 itemCount,新消息会被顶到视口底边之外。
                        val shouldScrollToBottom = singleListAtBottom && listView.adapter === messageAdapter
                        messageAdapter.submit(it) {
                            if (shouldScrollToBottom && listView.adapter === messageAdapter && messageAdapter.itemCount > 0) {
                                listView.scrollToPosition(messageAdapter.itemCount - 1)
                            }
                        }
                        updateEmptyState(hasItems = it.isNotEmpty())
                    }
                }
                launch {
                    // 会话详情:喂入全量消息,由 ConversationDetailView 按 topic 过滤展示(简化实现,不新开 suspend)。
                    viewModel.messages.collect { detailView.setMessages(it) }
                }
                launch {
                    // 终审 F1:过滤值**任何来源**的变化都不得留下不可见选中项(按钮之外的入口,如恢复偏好/将来
                    // 的深链)。按钮点击处已 exit 一次,这里是第二道保险 —— 两处都只看 mode,0 条时同样 exit。
                    viewModel.filter.collect {
                        if (listSelection.mode) exitListSelection()
                        updateFilterButtons(it)
                        // 空态随过滤变化由 sessions / messages+filter 的 combine 收集刷新(带正确 hasItems)。
                    }
                }
                // 整支评审 I-C:顶栏状态行——连接状态 + 全局未读角标。
                launch {
                    combine(viewModel.connection, viewModel.unread) { c, u -> c to u }
                        .collect { (conn, unread) -> updateStateText(conn, unread) }
                }
            }
        }
    }

    /**
     * 列表区空态(Wave 2 Batch 3):只有**当前列表为空**时显示。
     * - 未配置 broker 地址([NoticeConfigStore.hasUserConfig] 为 false):「尚未配置服务器」+「去设置」;
     * - 已配置但为空:按过滤态区分「暂无消息」/「暂无未读消息」,不显示按钮。
     * 两条列表(sessions / 单列表)任一侧为空都走同一出口,由各自 collect 触发。
     */
    private fun updateEmptyState(hasItems: Boolean) {
        if (!::emptyState.isInitialized) return
        if (hasItems) {
            emptyState.visibility = View.GONE
            return
        }
        emptyState.visibility = View.VISIBLE
        if (!configStore.hasUserConfig()) {
            emptyText.text = getString(R.string.empty_no_config)
            emptyGoSettings.visibility = View.VISIBLE
        } else {
            emptyText.text = if (viewModel.filter.value == FilterMode.UNREAD) {
                getString(R.string.empty_no_unread)
            } else {
                getString(R.string.empty_no_messages)
            }
            emptyGoSettings.visibility = View.GONE
        }
    }

    /** 顶栏状态(整支评审 I-C + V1 视觉):驱动连接徽标(绿点 + 状态文字, 已连接=colorGreen/其它=textSecondary)
     *  与未读角标(蓝胶囊, >0 显示数字, 0 隐藏)。
     *  (2026-09-20) 原 stateText「未读 N」小字已删除 —— 与未读角标重复, 且顶栏第二行让位给过滤分段。 */
    private fun updateStateText(conn: ConnectionState, unread: Int) {
        // 文案/取色统一走纯函数 ui/ConnectionStatus.kt(会话详情返回条芯片共用同一份,不再两处各写一遍)。
        val label = getString(ConnectionStatus.labelRes(conn))
        val statusColor = ContextCompat.getColor(this, ConnectionStatus.colorRes(conn))
        connLabel.text = label
        connLabel.setTextColor(statusColor)
        (connDot.background as GradientDrawable).setColor(statusColor)
        // 会话详情返回条的同构芯片也必须随状态更新(此前写死「已连接」,断连时误导)。
        // 不变量:detailView 是 activity_main.xml 的**急加载**子 View(bindViews 早于 observeViewModel),
        // 且 viewModel.connection 是 StateFlow(collect 必发当前值)⇒ 该守卫恒真、芯片不会停在空值;
        // 若将来改成懒创建,必须在创建处补一次 setConnectionState(当前状态),否则会显示空/过期状态。
        if (::detailView.isInitialized) detailView.setConnectionState(conn)
        unreadBadge.visibility = if (unread > 0) View.VISIBLE else View.GONE
        unreadBadge.text = unread.toString()
    }

    private fun wireControls() {
        convBtn.setOnClickListener { switchOrganize(Organize.CONV) }
        flatBtn.setOnClickListener { switchOrganize(Organize.FLAT) }
        // 终审 F1:切过滤前**先丢多选态**。过滤是「可见集合缩小」的操作 —— 被滤掉的行已不可见,
        // 而工具条还会显示「已选 N 条」、删除仍可用 ⇒ 用户会删掉自己看不见的消息(违背本分支
        // 「破坏性删除前必须看得见要删哪几条」)。与 [switchOrganize] / SettingsSheetController.show() 同款处理。
        filterAllBtn.setOnClickListener {
            if (listSelection.mode) exitListSelection()
            viewModel.setFilter(FilterMode.ALL)
        }
        filterUnreadBtn.setOnClickListener {
            if (listSelection.mode) exitListSelection()
            viewModel.setFilter(FilterMode.UNREAD)
        }
        sendBtn.setOnClickListener { sendMainComposer() }
        // 发送目标选择:候选(notice/notice/reply)+ 当前目标 + 自定义任意合法 topic。
        targetRow.setOnClickListener {
            SendToPicker.show(this, currentTarget, listOf("notice", "notice/reply")) { tp ->
                currentTarget = tp
                renderTargetRow(tp)
            }
        }
        // 附件入口已隐藏(2026-09-15):＋ 不可见,托盘恒收起;恢复见 activity_main.xml 注释与 client/AGENTS.md §11。
        attachTray.visibility = View.GONE
        // V1 布局内置设置入口 ic_ms_settings(顶栏, 替代原程序化追加按钮)。
        settingsBtn.setOnClickListener { settingsController.toggle() }

        // ---- U7 发送栏展开/收起(两块屏幕各自接线, 缺一会让其中一屏永远打不开/收不起) ----
        // 1) 点圆钮:只展开。**不弹键盘** —— 严禁在这里 requestFocus()/showSoftInput()。
        findViewById<View>(R.id.composerFab).setOnClickListener {
            composer.expand()
            applyComposerState(ComposerScreen.MAIN)
        }
        // 2) 抓手条:收起(草稿与「发送到」目标由 applyComposerState 回存, 不丢)。
        findViewById<View>(R.id.composerGrabber).setOnClickListener {
            composer.collapseByGrabber()
            applyComposerState(ComposerScreen.MAIN)
        }
        // 3) 会话详情自己的圆钮/抓手:不接这里 CONV 永远打不开。
        detailView.findViewById<View>(R.id.convComposerFab).setOnClickListener {
            convComposer.expand()
            applyComposerState(ComposerScreen.CONV)
        }
        detailView.findViewById<View>(R.id.convComposerGrabber).setOnClickListener {
            convComposer.collapseByGrabber()
            applyComposerState(ComposerScreen.CONV)
        }
        // 4) 返回键:transient 层优先(Task 3 预留的钩子)。**必须按屏幕分别收起并各自刷新**:
        //    统一按 MAIN 刷新会让会话详情按返回后 convComposer 已收起、convSendBar 仍可见(屏幕没反应);
        //    也不能用 or:它不短路,会让不可见屏幕的 controller 吃掉返回键。
        overlayStack.dismissTransient = {
            when {
                composer.expanded -> {
                    composer.collapseByBack()
                    applyComposerState(ComposerScreen.MAIN)
                    true
                }
                convComposer.expanded -> {
                    convComposer.collapseByBack()
                    applyComposerState(ComposerScreen.CONV)
                    true
                }
                else -> false
            }
        }
        // 5) 点列表空白收起。不能挂根容器的 OnClickListener:RecyclerView 有 LayoutManager 时会消费
        //    列表区域内的 ACTION_DOWN(为了滚动),根容器收不到。改挂在 RecyclerView 上, 判定「没命中任何 item」。
        //    滚动不收起 —— 明确不放 OnScrollListener 里的收起逻辑。
        listView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.action == MotionEvent.ACTION_UP && composer.expanded &&
                    rv.findChildViewUnder(e.x, e.y) == null
                ) {
                    composer.collapseByEmptyTap()
                    applyComposerState(ComposerScreen.MAIN)
                }
                return false
            }
        })
        // 6) 点会话详情列表空白收起(I3):spec §3 U7 + §8 验收 6 要求该屏同样成立。
        //    判定与主界面一致(ACTION_UP 且未命中任何 item);监听挂在 detailList 本体(见 setOnEmptyTap)。
        detailView.setOnEmptyTap {
            if (convComposer.expanded) {
                convComposer.collapseByEmptyTap()
                applyComposerState(ComposerScreen.CONV)
            }
        }
    }

    /**
     * 发送目标行 span 渲染(mockup .sendto):「发送到:」灰标签 + topic 蓝加粗 + 「▾」灰。
     * XML 基线色 textSecondary, 值段用 ForegroundColorSpan(primary)+StyleSpan(BOLD) 覆盖。
     */
    private fun renderTargetRow(tp: String) {
        val secondary = ContextCompat.getColor(this, R.color.textSecondary)
        val primary = ContextCompat.getColor(this, R.color.colorPrimary)
        val label = "发送到: "
        val chev = " ▾"
        val s = SpannableString(label + tp + chev)
        var start = label.length
        s.setSpan(ForegroundColorSpan(secondary), 0, start, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(ForegroundColorSpan(primary), start, start + tp.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(StyleSpan(Typeface.BOLD), start, start + tp.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        start += tp.length
        s.setSpan(ForegroundColorSpan(secondary), start, s.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        targetRow.text = s
    }

    /** 组织方式切换;spec §12 未读过滤为内存临时态,切组织方式后回到「全部」。
     *  Task 8:同时持久化偏好(顶栏与设置页共用,spec §9 写发生在切换时)。 */
    private fun switchOrganize(org: Organize) {
        // Task 9:切「会话列表/单列表」时丢弃多选态 —— 否则工具条会悬在一个没有勾选项的列表上,
        // 「删除」还会删掉已经看不见的那些行。非多选态时是 no-op(不额外刷列表)。
        if (listSelection.mode) exitListSelection()
        viewModel.setOrganize(org)
        viewModel.setFilter(FilterMode.ALL)
        configStore.saveOrganize(org.name.lowercase())
    }

    /**
     * U7 发送栏所在屏幕。两块屏幕各持一个 [ComposerController], 刷新时必须指明是哪一屏 ——
     * 统一按 MAIN 刷新会让会话详情按返回后 convComposer 已收起、但 convSendBar 仍可见(屏幕没反应)。
     */
    private enum class ComposerScreen { MAIN, CONV }

    /**
     * U7:把状态机落到视图。**严禁**在这里调用 requestFocus()/showSoftInput() ——
     * 那会让「点圆钮」弹出键盘(硬约束:点圆钮只展开、不弹键盘)。
     *
     * 收起态把输入框里的文字回存进 [ComposerController.draft], 展开态再写回 ⇒ 收起不清草稿。
     */
    private fun applyComposerState(expandedTarget: ComposerScreen) {
        when (expandedTarget) {
            ComposerScreen.MAIN -> {
                mainSendBar.visibility = if (composer.expanded) View.VISIBLE else View.GONE
                findViewById<View>(R.id.composerFab).visibility =
                    if (composer.expanded) View.GONE else View.VISIBLE
                applyDraftToInput(mainSendBar.findViewById(R.id.contentInput), composer)
                // Ruling Q:切到收起态时收键盘 —— U7 省下的是「发送栏 + 键盘」≈98dp,键盘不收则收益不成立。
                if (!composer.expanded) hideImeIfVisible()
            }
            ComposerScreen.CONV -> {
                val bar = detailView.findViewById<View>(R.id.convSendBar)
                bar.visibility = if (convComposer.expanded) View.VISIBLE else View.GONE
                detailView.findViewById<View>(R.id.convComposerFab).visibility =
                    if (convComposer.expanded) View.GONE else View.VISIBLE
                // 与 MAIN 同款地读写草稿(输入框是会话详情发送栏里既有的那个)
                applyDraftToInput(detailView.findViewById(R.id.detailInput), convComposer)
                // Ruling Q:同 MAIN,收起态收键盘。
                if (!convComposer.expanded) hideImeIfVisible()
            }
        }
    }

    /**
     * 展开态把 [ComposerController.draft] 写回输入框;收起态把输入框文本回存成 draft。
     *
     * D3(整支评审):展开分支**draft 为空时不覆盖**输入框里已有的文本 —— 配置变更(旋转)时
     * 系统在 onRestoreInstanceState 里恢复 EditText 文本,而 onCreate 里的 applyComposerState(MAIN)
     * 已先把空输入框读成空 draft;若无条件 setText(draft) 就会把系统恢复的草稿清掉。
     */
    private fun applyDraftToInput(input: EditText, controller: ComposerController) {
        if (controller.expanded) {
            if (controller.draft.isNotEmpty() || input.text.isEmpty()) input.setText(controller.draft)
        } else {
            controller.draft = input.text.toString()
        }
    }

    /**
     * Ruling Q:收起发送栏时,若 IME 当前可见则主动收起。
     * 只在**切到收起态**时由 [applyComposerState] 调用 —— 展开态不调(否则点圆钮会弹键盘),
     * IME 本就不可见时也不做无谓调用(isVisible 判定)。
     */
    private fun hideImeIfVisible() {
        val insets = ViewCompat.getRootWindowInsets(window.decorView) ?: return
        if (!insets.isVisible(WindowInsetsCompat.Type.ime())) return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(window.decorView.windowToken, 0)
    }

    /**
     * U7:有覆盖层要压到某屏之上时,先把该屏(马上不可见)的发送栏收回。
     * 否则不可见的展开态会在下一次返回时被 dismissTransient 先消费 —— 用户看到「按了没反应」。
     * 只收起、不清草稿,target 也不动。
     */
    private fun collapseComposersUnderOverlay() {
        if (composer.expanded) {
            composer.collapseByGrabber()
            applyComposerState(ComposerScreen.MAIN)
        }
        if (convComposer.expanded) {
            convComposer.collapseByGrabber()
            applyComposerState(ComposerScreen.CONV)
        }
    }

    /** 主发送栏:内容 → 当前选中的发送目标(显式 topic 走 sendTo,非过滤器推导)。
     *  整支评审 I-B:经 [NoticeViewModel.sendToWithFeedback] 回传发送结果——成功才清空输入框;
     *  失败(主题非法/断连)保留输入 + Toast 提示,不再「消息凭空消失」。
     *  U7:成功同时收起发送栏(**先清输入框再收起**, 否则收起分支会把刚发的内容回存成草稿)。 */
    private fun sendMainComposer() {
        val content = contentInput.text.toString().trim()
        if (content.isEmpty()) return
        viewModel.sendToWithFeedback(currentTarget, content) { result ->
            if (result.isSuccess) {
                contentInput.setText("")
                composer.onSendResult(true)
                applyComposerState(ComposerScreen.MAIN)
            } else {
                Toast.makeText(
                    this,
                    "发送失败: ${result.exceptionOrNull()?.message ?: "主题非法或未连接"}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 打开会话详情:置读(viewModel.openConversation → markTopicRead)+ 覆盖显示详情 view。
     *  U7/Ruling O:‹ 与系统返回键**同走** [OverlayStack.handleBack](展开态先收起发送栏, 有可见变化);
     *  发送成功才收起 + 清输入框, 失败保持展开与输入。 */
    private fun openConversation(topic: String) {
        // Ruling R:convComposer 是全局单例 —— 只有 topic 变了才重置草稿,否则会话 A 的草稿会被带进 B。
        // 同一会话重进**不清**(与 Ruling P 对消息详情的口径一致:切对象清、重开同一对象保留)。
        // 必须同时清输入框本体:下面 applyComposerState(CONV) 的收起分支会把输入框文本回存成 draft。
        if (convTopic != topic) {
            convTopic = topic
            convComposer.draft = ""
            detailView.findViewById<EditText>(R.id.detailInput).setText("")
        }
        viewModel.openConversation(topic)
        // 进入前把可能展开的发送栏收回(不可见态不跨屏吃返回键);本屏进入即收起态,草稿与目标保留。
        collapseComposersUnderOverlay()
        detailView.load(
            topic,
            onBack = { overlayStack.handleBack() },
            onSend = { content, target, onResult ->
                viewModel.sendToWithFeedback(target, content) { r ->
                    // 先让视图按结果清输入框(成功才清),再收起 —— 否则收起分支会把刚发的内容回存成草稿。
                    onResult(r.isSuccess)
                    if (r.isSuccess) {
                        convComposer.onSendResult(true)
                        applyComposerState(ComposerScreen.CONV)
                    } else {
                        // I2/spec §3 U7:发送失败保持展开 + Toast + 保留输入(与主栏 sendMainComposer 同款)。
                        Toast.makeText(
                            this,
                            "发送失败: ${r.exceptionOrNull()?.message ?: "主题非法或未连接"}",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onOpenMessage = { id -> openMessage(id) },
            // Task 10:清空该会话的**确认与文案在 View 里**(与返回条同屏),宿主只负责真正删库;
            // topic 在此捕获 —— 重开别的会话会重新 load(),旧回调随之被替换。
            onClearTopic = { viewModel.clearTopic(topic) },
        )
        detailView.setMessages(viewModel.messages.value)
        detailView.visibility = View.VISIBLE
        applyComposerState(ComposerScreen.CONV)
    }

    /** 消息详情覆盖层:懒创建一次,切消息时复用(与设置页/会话详情同构)。 */
    private var messageOverlay: MessageDetailView? = null

    /** 打开单条消息详情:置读(viewModel.openMessage → markRead)+ 叠加 [MessageDetailView]
     *  (完整 Markdown/元信息/回复;经 android.R.id.content 叠加,‹ 返回 → [showList])。
     *
     *  U5-P2 第二步:本页由 Fragment 改为**覆盖层 View**,返回键统一由 [overlayStack] 处理。 */
    private fun openMessage(id: String) {
        viewModel.openMessage(id)
        // U7:消息详情发送栏常驻、不参与收起;打开它之前先收起下层的发送栏,
        // 否则返回键会先去收起被盖住的发送栏(屏幕无变化)。
        collapseComposersUnderOverlay()
        val overlay = messageOverlay ?: MessageDetailView(this).also { v ->
            v.bind(viewModel, onBack = { showList() })
            // 注意:必须挂到 **android.R.id.content**(即 Activity.addContentView),与旧 Fragment 的挂载点一致。
            // 不要挂到 R.id.root:root 已在 MainActivity:180 被 padRoot,
            // 而 MessageDetailView.init 里又自己 padRoot 了一次 ⇒ 真机上 inset 会**叠加两遍**
            // (Android 15+/16 返回条下移 2×topInset、回复栏上移 2×bottomInset)。
            // 同仓约定可作反证:ConversationDetailView 作为 R.id.root 子级**不**调 padRoot(client/AGENTS.md §11)。
            addContentView(
                v,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            overlayStack.register(v)      // 最后注册 ⇒ z 最高
            messageOverlay = v
        }
        overlay.show(id)
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()            // 兜底:确保在设置页/会话详情之上
    }

    /** U5-P2:关掉栈顶覆盖层(消息详情 → 露出会话详情或列表)。名字沿用历史调用点。
     *  Task 9:这是"返回"的另一个入口(消息详情的 ‹),同样先让主列表多选态消费。 */
    fun showList() {
        if (exitListSelectionIfNeeded()) return
        overlayStack.handleBack()
    }

    // ============================================================
    // Task 9:主列表(单列表)多选
    // ============================================================

    /** 长按条目:进入多选并选中该条(已在多选态时相当于"再加一条")。 */
    private fun enterListSelection(id: String) {
        listSelection = listSelection.enter(id)
        renderListSelection()
    }

    /** 多选态点条目:切换该条勾选(不改变 mode;0 条时工具条显示"已选 0 条"、删除置灰)。 */
    private fun toggleListSelection(id: String) {
        listSelection = listSelection.toggle(id)
        renderListSelection()
    }

    /** 退出多选(取消按钮 / 返回键 / 删除确认后共用同一出口,避免三处各写一遍)。 */
    private fun exitListSelection() {
        listSelection = listSelection.exit()
        renderListSelection()
    }

    /**
     * 返回键的前置拦截:多选态就退出并**消费**返回键。
     *
     * 注意:判据只有 [SelectionState.mode](评审 I10)——已选 0 条时同样要退出多选,
     * 不能写成 `if (listSelection.mode && listSelection.count > 0)`(那样 0 条时返回会关页面)。
     */
    private fun exitListSelectionIfNeeded(): Boolean {
        if (!listSelection.mode) return false
        exitListSelection()
        return true
    }

    /** 把多选态落到工具条 + 适配器(工具条渲染与会话详情共用 ui/SelectionBar.kt)。 */
    private fun renderListSelection() {
        messageAdapter.selection = listSelection
        renderSelectionBar(
            bar = listSelectionBar,
            state = listSelection,
            // 删除动作挂在适配器上:两条列表形态一致(onDeleteSelected 是宿主注入的"删除选中"),
            // 工具条只是它的触发器 —— 避免这里再写一份确认框分支。
            onDelete = { messageAdapter.onDeleteSelected?.invoke() },
            onCancel = { exitListSelection() },
        )
    }

    /**
     * 多选删除的二次确认(spec §6.2;文案唯一来源 = strings.xml,Task 10 的详情页删除复用)。
     *
     * **标题按选中条数分两档**(评审 M-3):单条沿用 `delete_confirm_title`「删除这条消息？」,
     * N>1 用带参的 `delete_selected_title`「删除 %1$d 条消息？」—— 固定单数文案会让
     * "删 5 条"的确认框看起来只删一条,是破坏性操作最不该有的歧义。
     *
     * 顺序固定为**先发起落库(viewModel.deleteMessages 是 launch 协程)、再退出多选**:
     * 反过来的话用户会先看到列表项"取消勾选"、却不知道删除是否真的发生。
     * 已选 0 条时直接返回(按钮此时本就 disabled,这里只是兜底,避免空集弹窗)。
     */
    private fun confirmDeleteSelection(state: SelectionState, onDeleted: () -> Unit) {
        if (state.count == 0) return
        val ids = state.selected.toList()
        // 单条保持"这条",多条才报数 —— 文案是破坏性操作的最后一层"范围"提示。
        val title = if (state.count > 1) {
            getString(R.string.delete_selected_title, state.count)
        } else {
            getString(R.string.delete_confirm_title)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(R.string.delete_confirm_msg)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                viewModel.deleteMessages(ids)
                onDeleted()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // ============================================================
    // Task 8:启动恢复 + 设置页整合
    // ============================================================

    /** 启动恢复(brief Step 3 / spec §9):偏好 → ViewModel → 主题应用。
     *  读值防御:损坏/未知字符串回退默认(conv/system)。 */
    private fun restorePreferences() {
        val org = runCatching { Organize.valueOf(configStore.loadOrganize().uppercase()) }
            .getOrDefault(Organize.CONV)
        val theme = runCatching { ThemeMode.valueOf(configStore.loadTheme().uppercase()) }
            .getOrDefault(ThemeMode.SYSTEM)
        viewModel.setOrganize(org)
        viewModel.setTheme(theme)
        themeController.apply(theme)
    }

    /** 设置页「组织方式」分段:切换即 setOrganize + saveOrganize + 刷新分段高亮。 */
    private fun onOrganizeSelected(org: Organize) {
        switchOrganize(org)
        settingsController.refresh()
    }

    /**
     * 设置页切换的宿主入口(顶栏 settingsBtn 经 [settingsController.toggle] 委托;
     * 保留此 private 委托以维持既有反射/查找路径:MainActivityBackNavigationGuardTest
     * 经反射调用 `toggleSettings()` 验证设置页注册顺序)。 */
    private fun toggleSettings() = settingsController.toggle()










    /** 「清空全部消息」二次确认 → viewModel.clearAll()(Task 2/3 已实现)。 */
    private fun confirmClearAll() {
        AlertDialog.Builder(this)
            .setTitle("清空全部消息")
            .setMessage("将删除本地全部消息记录，删除后不会再从服务端补回。确定？")
            .setPositiveButton("清空") { _, _ ->
                viewModel.clearAll()
                Toast.makeText(this, "已清空全部消息", Toast.LENGTH_SHORT).show()
                settingsController.refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }















    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** V1 顶栏圆角底色 helper:圆角矩形(GradientDrawable), 可选 1dp 描边。 */
    private fun roundedBg(
        fillRes: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(ContextCompat.getColor(this@MainActivity, fillRes))
        if (strokeColor != null) {
            setStroke(dp(strokeWidthDp), ContextCompat.getColor(this@MainActivity, strokeColor))
        }
    }

    /** 圆形底色(连接状态点 7dp)。 */
    private fun ovalBg(fillRes: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ContextCompat.getColor(this@MainActivity, fillRes))
    }

    /** 透明底色(分段控件未选中项)。 */
    private fun emptyBg(): GradientDrawable = GradientDrawable().apply {
        setColor(android.graphics.Color.TRANSPARENT)
    }

    /** 顶栏组织分段控件(会话列表/单列表, 便捷切换保留):选中 colorPrimary 文字 + 白底圆角块,
     *  未选 textSecondary 文字 + 透明底——对照 mockup .seg/.opt, 而非默认灰按钮。 */
    private fun updateOrganizeButtons(org: Organize) {
        val active = ContextCompat.getColor(this, R.color.colorPrimary)
        val inactive = ContextCompat.getColor(this, R.color.textSecondary)
        convBtn.setTextColor(if (org == Organize.CONV) active else inactive)
        flatBtn.setTextColor(if (org == Organize.FLAT) active else inactive)
        convBtn.typeface = if (org == Organize.CONV) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        flatBtn.typeface = if (org == Organize.FLAT) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        convBtn.background = if (org == Organize.CONV) roundedBg(R.color.surface, 8) else emptyBg()
        flatBtn.background = if (org == Organize.FLAT) roundedBg(R.color.surface, 8) else emptyBg()
    }

    /** 过滤分段(全部/未读)选中态——终审收尾: 与 organizeSeg 同款(对照 mockup .seg/.opt):
     *  选中 colorPrimary bold + surface 圆角块, 未选 textSecondary + 透明底。 */
    private fun updateFilterButtons(f: FilterMode) {
        val active = ContextCompat.getColor(this, R.color.colorPrimary)
        val inactive = ContextCompat.getColor(this, R.color.textSecondary)
        filterAllBtn.setTextColor(if (f == FilterMode.ALL) active else inactive)
        filterUnreadBtn.setTextColor(if (f == FilterMode.UNREAD) active else inactive)
        filterAllBtn.typeface = if (f == FilterMode.ALL) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        filterUnreadBtn.typeface = if (f == FilterMode.UNREAD) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        filterAllBtn.background = if (f == FilterMode.ALL) roundedBg(R.color.surface, 8) else emptyBg()
        filterUnreadBtn.background = if (f == FilterMode.UNREAD) roundedBg(R.color.surface, 8) else emptyBg()
    }

    /** API33+ 且未授予 POST_NOTIFICATIONS 时首启请求(低版本直接跳过)。 */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * R12 F7 精确闹钟引导(最轻一档):API31+ 未授予「闹钟与提醒」权限时,系统会把保活 Alarm
     * 降级为非精确闹钟 ⇒ Toast 说明并跳转系统授权页(部分 ROM 无该页,`runCatching` 包住)。
     *
     * **只提示一次**:本 Activity 没有 `android:configChanges`,旋转/主题重建会重跑 `onCreate`;
     * Android 14+ 又默认不授予 SCHEDULE_EXACT_ALARM ⇒ 若每次都提示+跳页,用户每次冷启/旋转都被踢出 App。
     * 故用 [NoticeConfigStore.loadExactAlarmPromptedOnce] 持久化"已提示过"标记,**仅从未提示过**时打扰用户
     * (授权状态与标记**每轮都记日志**,便于诊断"为什么这次没提示")。
     *
     * **诚实边界**:授权只解决"降级为非精确闹钟"这一层;**不能**把 Doze 下的节奏恢复到 5min ——
     * 深 Doze 下 while-idle alarm 被系统推迟是系统行为,与授权无关(**实测单次推迟 +240s**;
     * "周期 ≈9min"是**按挂起 alarm 的 `expectedWhenElapsed` 推算**,非第二次实测)。
     * 探测本身失败时按"已授权"处理(不打扰用户)。
     */
    private fun guideExactAlarmIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val canExact = runCatching {
            KeepAliveScheduler.canScheduleExact(Build.VERSION.SDK_INT) { am.canScheduleExactAlarms() }
        }.getOrDefault(true)
        val promptedOnce = configStore.loadExactAlarmPromptedOnce()
        NoticeLog.i("KEEPALIVE", "精确闹钟 canExact=" + canExact + " promptedOnce=" + promptedOnce)
        if (canExact || promptedOnce) return
        // 先落标记再打扰用户:即便随后 Toast/跳页失败(部分 ROM 无该页),也不会反复打扰。
        configStore.saveExactAlarmPromptedOnce(true)
        Toast.makeText(
            this,
            "未授予「闹钟与提醒」权限,后台保活会降级为非精确闹钟(授权不会改变 Doze 下的 5min 节奏)",
            Toast.LENGTH_LONG,
        ).show()
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:$packageName"))
                    // R12 B14:必须 NEW_TASK —— 否则系统设置页会被启动到**本 App 的任务**里,
                    // 此后 `am start -n com.notice.android/.MainActivity` 只把该任务拉到前台
                    // (its current task has been brought to the front),App 根本起不来(API 36 实测)。
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    override fun onDestroy() {
        // 只取消本 Activity 的 UI 观察;连接生命周期由进程级 repository + NoticeService 管理,不在此断开。
        scope.cancel()
        super.onDestroy()
    }
}
