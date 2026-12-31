package com.notice.android.ui

import android.app.TimePickerDialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.BuildConfig
import com.notice.android.R
import com.notice.android.data.BrokerEndpoint
import com.notice.android.data.FreezeStats
import com.notice.android.data.HttpEndpoint
import com.notice.android.data.NoticeConfig
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeRepository
import com.notice.android.data.ReminderConfigStore
import com.notice.android.notify.NotificationHelper
import com.notice.android.service.reminder.ReminderConfig
import com.notice.android.service.reminder.ReminderScheduler
import com.notice.android.ui.AboutActivity
import com.notice.android.ui.MiuiNavTarget
import com.notice.android.ui.NoticeViewModel
import com.notice.android.ui.Organize
import com.notice.android.ui.OverlayStack
import com.notice.android.ui.SegmentAction
import com.notice.android.ui.SettingsAdapter
import com.notice.android.ui.SettingsRows
import com.notice.android.ui.ThemeMode
import com.notice.android.ui.settings.ConnectionField
import com.notice.android.ui.theme.ThemeController
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 设置页控制器(Wave 3 Batch 2:从 `MainActivity` 拆离的设置页视图控制器)。
 *
 * 职责:手写构建设置页(‹ 返回 + 显示/连接/通知/设备/重要消息提醒/关于 分组卡片),
 * 分段切换、连接配置保存、提醒参数与免打扰时间选择、MIUI 直连跳转、关于/日志入口。
 * 宿主 [MainActivity] 只通过构造器注入的回调与依赖委托:
 * - [onOrganizeSelected]:组织方式切换(宿主负责多选态/过滤复位/持久化);
 * - [onClearAll]:「清空全部消息」二次确认(宿主实现,单测经反射调用);
 * - [onBeforeShow]:打开设置页前收起发送栏并丢弃主列表多选态;
 * - [viewModelProvider]/[repositoryProvider]:宿主的 `lateinit`/惰性字段,按调用时刻读取。
 *
 * `settingsView` 的视图 ID、构建顺序与交互 100% 保持原样。
 */
class SettingsSheetController(
    private val activity: AppCompatActivity,
    private val configStore: NoticeConfigStore,
    private val freezeStats: FreezeStats,
    private val scope: CoroutineScope,
    private val viewModelProvider: () -> NoticeViewModel,
    private val repositoryProvider: () -> NoticeRepository,
    private val themeController: ThemeController,
    private val overlayStack: OverlayStack<View>,
    private val settingsParent: () -> ViewGroup,
    private val onOrganizeSelected: (Organize) -> Unit,
    private val onClearAll: () -> Unit,
    private val onBeforeShow: () -> Unit,
) {
    private val reminderConfigStore by lazy { ReminderConfigStore(activity) }

private lateinit var settingsView: LinearLayout
    private lateinit var brokerInput: EditText
    private lateinit var httpInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var topicInput: EditText

    /**
     * V6 卡片化:显示/设备分组拆成**两个独立 RecyclerView**,各置于一张圆角卡片
     * (`bg_msg_card`)内(见 buildSettingsView)。真机实测:ScrollView 内嵌套 RecyclerView
     * 会被 AT_MOST 截断,但单卡行数少(显示 2 行/设备 4 行)均可完整渲染;
     * 连接/通知为普通视图(卡片内程序化构建)。
     */
    private val displayAdapter = SettingsAdapter(
        onOrganize = onOrganizeSelected,
        onTheme = ::onThemeSelected,
        onClearAll = onClearAll,
    )
    private val deviceAdapter = SettingsAdapter(
        onOrganize = onOrganizeSelected,
        onTheme = ::onThemeSelected,
        onClearAll = onClearAll,
    )
    /** U4:关于分组(版本 / 开源许可 / 构建期生成的第三方组件)。 */
    private val aboutAdapter = SettingsAdapter(
        onOrganize = onOrganizeSelected,
        onTheme = ::onThemeSelected,
        onClearAll = onClearAll,
    )

    /** T12:提醒参数持久化 + 该分组的适配器(前三个回调在本组用不到,传空实现)。 */
    private val reminderAdapter = SettingsAdapter(
        onOrganize = {},
        onTheme = {},
        onClearAll = {},
        onReminderSegment = ::onReminderSegmentSelected,
    )

    /** 构建设置页(程序化,无新增 XML):‹ 返回 + 四分组卡片(显示/连接/通知/设备)。
     *  V6 卡片化:每组 = sectionTitle(colorPrimary) + `bg_msg_card` 圆角卡片
     *  (圆角 14dp + 1dp colorLine 描边)包裹组内元素,卡片间留间距。 */
    private fun buildSettingsView(): LinearLayout {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(activity, R.color.surface))
        }
        // ‹ 返回 条
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(ContextCompat.getColor(activity, R.color.surface))
            addView(TextView(activity).apply {
                text = "‹ 返回"
                setTextColor(ContextCompat.getColor(activity, R.color.colorPrimary))
                textSize = 16f
                setOnClickListener { hide() }
            })
            addView(TextView(activity).apply {
                text = "设置"
                setTextColor(ContextCompat.getColor(activity, R.color.onSurface))
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(12), 0, 0, 0)
            })
        })

        val scroll = ScrollView(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // G5: 卡片自带左右 12dp 外边距, 外层不再加水平 padding(否则净距会超出设计稿)
            setPadding(0, 0, 0, dp(24))
            // V6: mockup .sbody 背景 = panel 灰, 让 surface 白卡片(bg_msg_card)浮起
            setBackgroundColor(ContextCompat.getColor(activity, R.color.colorPanel))
        }

        // 显示分组:组织/主题分段 → 独立 RecyclerView,置于卡片内(行数少,ScrollView 嵌套可完整渲染)
        content.addView(sectionTitle("显示"))
        content.addView(groupCard().apply {
            addView(
                RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    adapter = displayAdapter
                    isNestedScrollingEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        })

        // 连接分组(G6): [图标盒][标签 + 输入框] 的行形态 —— 设计稿是 2 行只读信息行,
        // 这里保留 4 个可编辑输入(功能必要), 属"行形态对齐 + 保留增强"。
        content.addView(sectionTitle("连接"))
        content.addView(groupCard().apply {
            // 只改第一个实参(hint);第二个实参**原样保留**现有的 ifEmpty 默认值,别丢
            brokerInput = labeledEdit(ConnectionField.BROKER.hint, configStore.load().brokerUrl.ifEmpty { "tcp://127.0.0.1:9091" })
            addView(connectionRow(ConnectionField.BROKER, brokerInput))
            httpInput = labeledEdit(ConnectionField.HTTP.hint, configStore.load().httpUrl.ifEmpty { "http://127.0.0.1:9090" })
            addView(connectionRow(ConnectionField.HTTP, httpInput))
            tokenInput = labeledEdit(ConnectionField.TOKEN.hint, configStore.load().token)
            addView(connectionRow(ConnectionField.TOKEN, tokenInput))
            topicInput = labeledEdit(ConnectionField.TOPIC.hint, configStore.load().subscribeTopic)
            addView(connectionRow(ConnectionField.TOPIC, topicInput))
            addView(primaryButton("保存并重连") { saveConnection() })
        })

        // 通知分组(G6): 一行开关(对齐设计稿 .row + .sw); 说明段降为副标题;
        // "打开系统通知设置"保留为行式次级入口(设计稿无此项, 属保留增强)。
        content.addView(sectionTitle("通知"))
        content.addView(groupCard().apply {
            addView(notificationToggleRow())
            addView(actionRow("打开系统通知设置", "Android 13+ 需授予通知权限,否则消息通知不弹") { openNotificationSettings() })
        })

        // 设备分组:自启/电池/存储/清空 → 独立 RecyclerView 卡片
        content.addView(sectionTitle("设备"))
        content.addView(groupCard().apply {
            addView(autoConnectToggleRow())
            addView(
                RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    adapter = deviceAdapter
                    isNestedScrollingEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        })

        // 重要消息提醒(T12):位置按 spec §3.6 —— **设备组之后、关于之前**。
        content.addView(sectionTitle("重要消息提醒"))
        content.addView(groupCard().apply {
            addView(
                RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    adapter = reminderAdapter
                    isNestedScrollingEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        })

        // 关于分组(U4):组标题由 aboutRows 的 SettingsRow.Header 承担(不再叠 sectionTitle,避免重复)。
        content.addView(groupCard().apply {
            addView(
                RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    adapter = aboutAdapter
                    isNestedScrollingEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        })

        scroll.addView(content)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        return root
    }

    /** 惰性把设置页叠加到主界面根 FrameLayout(conversationDetail 的父容器,位于其之后 → 绘制在上层)。 */
    private fun ensureSettingsView() {
        if (!::settingsView.isInitialized) {
            settingsView = buildSettingsView()
            settingsParent().addView(
                settingsView,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            // U5-P2:设置页在会话详情之上(它是后加的子 View) ⇒ 最后注册 = 栈顶
            overlayStack.register(settingsView) { refresh() }
        }
    }

    fun show() {
        // U7/Task 9:打开前先收起发送栏并丢弃主列表多选态(宿主 onBeforeShow 委托)。
        onBeforeShow()
        ensureSettingsView()
        refresh()
        refreshConnectionInputs()
        settingsView.visibility = View.VISIBLE
    }

    fun hide() {
        if (::settingsView.isInitialized) settingsView.visibility = View.GONE
    }

    fun toggle() {
        if (::settingsView.isInitialized && settingsView.visibility == View.VISIBLE) {
            hide()
        } else {
            show()
        }
    }

    /** 刷新设置页分段/设备行(打开时与切换后调用;存储行显示当前消息数)。
     *  V6:显示/设备分组标题由 buildSettingsView 的 sectionTitle 承担(卡片外),
     *  adapter 只喂组内行(分段/操作行)。
     *  G3:状态行/白名单自检**每次打开设置页重读**(prefs/系统键都可能已变)。 */
    fun refresh() {
        val now = System.currentTimeMillis()
        displayAdapter.submit(SettingsRows.displayRows(viewModelProvider().organize.value, viewModelProvider().theme.value))
        // T12:提醒参数每次打开设置页都重读(与状态行同口径:prefs 可能已被别处改过)。
        reminderAdapter.submit(SettingsRows.reminderRows(reminderConfigStore.load()))
        deviceAdapter.submit(
            SettingsRows.deviceRows(
                messageCount = viewModelProvider().messages.value.size,
                freezeStatus = SettingsRows.freezeStatusText(
                    suspendCount24h = freezeStats.suspendCountIn24h(now),
                    lastGapMs = freezeStats.lastGapMs(),
                    lastResumeAtMs = freezeStats.lastResumeAtMs(),
                    lastInsertedCount = freezeStats.lastInsertedCount(),
                ),
                whitelistStatus = SettingsRows.whitelistSelfCheckText(readSystemWhitelist()),
                onAppDetails = ::openAutostartSettings,
                onBattery = ::openBatterySettings,
                onPowerSettings = ::openPowerSettings,
                onClearAll = onClearAll,
                onLogs = ::openLogs,
            )
        )
        aboutAdapter.submit(
            SettingsRows.aboutRows(
                version = BuildConfig.VERSION_NAME,
                onRepo = ::openRepoUrl,
                onLicense = ::openAboutLicense,
                onThirdParty = ::openAboutThirdParty,
            )
        )
    }

    /** 连接输入回填(打开设置页时从持久化配置刷新)。 */
    private fun refreshConnectionInputs() {
        val c = configStore.load()
        brokerInput.setText(c.brokerUrl)
        httpInput.setText(c.httpUrl)
        tokenInput.setText(c.token)
        topicInput.setText(c.subscribeTopic)
    }

    /** 连接配置保存 + 立即重连(失败静默,与 NoticeService 首启一致;保活调度后续兜底)。
     *  Task 3:落盘经 Keystore 加密,`save()` 失败**绝不降级写明文** → 这里容错提示而非崩溃。 */
    private fun saveConnection() {
        val broker = brokerInput.text.toString().trim()
        val http = httpInput.text.toString().trim()
        // 非法 URL 在入口拦下:不写盘、明确提示(spec §4.3);save() 内部还会再校验一次兜底。
        if (BrokerEndpoint.parse(broker) == null) {
            Toast.makeText(activity, "Broker 地址非法(仅支持 tcp/tls/ws/wss)", Toast.LENGTH_SHORT).show()
            return
        }
        if (HttpEndpoint.parse(http) == null) {
            Toast.makeText(activity, "HTTP 地址非法(需 http:// 或 https://)", Toast.LENGTH_SHORT).show()
            return
        }
        val token = tokenInput.text.toString().trim().ifEmpty { "notice123" }
        val topic = topicInput.text.toString().trim().ifEmpty { "notice/#" }
        val old = configStore.load()
        val saved = runCatching { configStore.save(NoticeConfig(broker, http, token, topic, old.autoConnect)) }
        if (saved.isFailure) {
            NoticeLog.e("CFG", "配置保存失败", saved.exceptionOrNull())
            Toast.makeText(activity, "配置保存失败,请重试", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch { runCatching { repositoryProvider().connect(configStore.load()) } }
        Toast.makeText(activity, "已保存,正在重连…", Toast.LENGTH_SHORT).show()
    }

    /** Task 2:打开「运行日志」查看/分享页(纯应用内入口,manifest exported=false)。 */
    private fun openLogs() {
        activity.startActivity(Intent(activity, com.notice.android.ui.LogsActivity::class.java))
    }

    /** 打开项目 GitHub 仓库主页。 */
    private fun openRepoUrl() {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SettingsRows.REPO_URL)))
        }
    }

    /** U4:打开「关于」页并定位到许可小节。 */
    private fun openAboutLicense() = openAbout(AboutActivity.FOCUS_LICENSE)

    /** U4:打开「关于」页并定位到第三方组件小节。 */
    private fun openAboutThirdParty() = openAbout(AboutActivity.FOCUS_THIRD_PARTY)

    private fun openAbout(focus: String) {
        activity.startActivity(
            Intent(activity, AboutActivity::class.java).putExtra(AboutActivity.EXTRA_FOCUS, focus),
        )
    }

    private fun openNotificationSettings() {
        runCatching {
            activity.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            )
        }
    }

    private fun openAppDetails() {
        runCatching {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:$activity.packageName"))
            )
        }
    }

    private fun openBatterySettings() {
        runCatching {
            // 打开系统「忽略电池优化」列表页(无需 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 权限)。
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    /** G3:自启管理引导 —— 优先 MIUI 直连组件,不可解析/启动失败回落应用详情页。 */
    private fun openAutostartSettings() {
        openMiuiOrAppDetails(SettingsRows.MIUI_AUTOSTART_ACTIVITY)
    }

    /** G3:省电策略页 —— 同上;注意 com.miui.powercenter **不是包**,该页属于 com.miui.securitycenter。 */
    private fun openPowerSettings() {
        openMiuiOrAppDetails(SettingsRows.MIUI_POWER_ACTIVITY)
    }

    /**
     * G3:MIUI 直连跳转(先解析再跳,失败回落应用详情页)。
     *
     * 用 [canResolveComponent] 先解析:换 ROM/机型没有该组件时**不硬跳**(避免 ActivityNotFoundException);
     * startActivity 仍包 runCatching,兜住"解析得到但启动被拒"的情况。
     * 跳系统页必须带 FLAG_ACTIVITY_NEW_TASK —— 否则设置页会落进本 App 的任务(R12 B14 实测)。
     */
    private fun openMiuiOrAppDetails(cls: String) {
        val target = SettingsRows.miuiTarget(SettingsRows.MIUI_PKG, cls, ::canResolveComponent)
        if (target is MiuiNavTarget.Component) {
            val ok = runCatching {
                activity.startActivity(
                    Intent()
                        .setComponent(ComponentName(target.pkg, target.cls))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            if (ok) return
        }
        openAppDetails()
    }

    /** 组件在本机是否可解析;解析抛异常一律按"不可解析"处理(回落应用详情页)。 */
    private fun canResolveComponent(pkg: String, cls: String): Boolean = runCatching {
        activity.packageManager.resolveActivity(Intent().setComponent(ComponentName(pkg, cls)), 0) != null
    }.getOrDefault(false)

    /**
     * G3:只读系统白名单键(Settings.System.getString 读**不需权限**;manifest 无 WRITE_SETTINGS)。
     * 只返回读到的原值(null = 未读到),不做任何"已加入 ⇒ 不会冻结"的推断。
     */
    private fun readSystemWhitelist(): Map<String, String?> =
        SettingsRows.WHITELIST_KEYS.associateWith { key ->
            runCatching { Settings.System.getString(activity.contentResolver, key) }.getOrNull()
        }

    // ---- 设置页小部件 helper(程序化) ----

    /** G7: 分组标题对齐 `mockup .sect{font-size:12px;color:var(--mut);padding:14px 16px 6px}`。
     *  左右内边距保持 12dp —— 外层 content 已无水平 padding, 叠加卡片 12dp 外边距后恰为设计稿的净 16dp(12+? 见 groupCard)。
     *  这里取 14/6 的上下内边距, 与设计稿一致。 */
    /** T12:提醒参数分段被点。 */
    private fun onReminderSegmentSelected(action: SegmentAction, index: Int) {
        if (action == SegmentAction.QUIET_HOURS && index == SettingsRows.ReminderOptions.QUIET_CUSTOM_INDEX) {
            pickQuietStart()
            return
        }
        val next = SettingsRows.applyReminderSegment(reminderConfigStore.load(), action, index)
        reminderConfigStore.save(next)
        applyReminderScheduling(next)
        refresh()
    }

    /**
     * 参数变更立即生效(spec §3.4②):
     * - 关闭 ⇒ 立刻撤 alarm + 撤 1003;
     * - 开启/改档/改间隔 ⇒ 排一次「马上要跑」的检查(交给 alarm → receiver 走正常链路),
     *   避免在设置页直接构造提醒运行时/跑检查。
     */
    private fun applyReminderScheduling(cfg: ReminderConfig) {
        if (!cfg.enabled) {
            ReminderScheduler.cancel(activity)
            NotificationHelper.cancelReminder(activity)
        } else {
            ReminderScheduler.ensureScheduled(activity, System.currentTimeMillis() + 1_000L)
        }
    }

    /** 免打扰「自定义」:先选起点,再选终点;任一步取消则不改(不半提交)。 */
    private fun pickQuietStart() {
        val cur = reminderConfigStore.load()
        val start = cur.quietStartMin.coerceAtLeast(0)
        TimePickerDialog(
            activity,
            { _, h, m -> pickQuietEnd(h * 60 + m, cur) },
            start / 60, start % 60, true,
        ).show()
    }

    private fun pickQuietEnd(startMin: Int, base: ReminderConfig) {
        val end = base.quietEndMin.coerceAtLeast(0)
        TimePickerDialog(
            activity,
            { _, h, m ->
                val next = base.copy(quietStartMin = startMin, quietEndMin = h * 60 + m)
                reminderConfigStore.save(next)
                applyReminderScheduling(next)
                refresh()
            },
            end / 60, end % 60, true,
        ).show()
    }

    private fun sectionTitle(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(activity, R.color.textSecondary))
        textSize = 12f
        setPadding(dp(4), dp(14), dp(4), dp(6))
    }

    private fun infoText(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(activity, R.color.textSecondary))
        textSize = 13f
        setPadding(dp(12), dp(4), dp(12), dp(4))
    }

    /** G5: 分组圆角卡片容器: `bg_msg_card`(圆角 14dp + 1dp 描边), 对齐 `mockup .card{margin:0 12px 10px}`。
     *  内部不再加 padding —— 行自身有 12px 14px 的内边距(`.row{padding:12px 14px}`), 叠加卡片 12dp 外边距
     *  后文字净左距 = 12 + 14 = 26dp, 与设计稿(卡片 margin 12px + row padding 14px)一致。 */
    private fun groupCard(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(activity, R.drawable.bg_msg_card)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lp.setMargins(dp(12), 0, dp(12), dp(10))
        layoutParams = lp
    }

    /** V6 设置页主按钮: 圆角(colorPrimary, 复用 bg_send_btn)全宽白字按钮。 */
    private fun primaryButton(text: String, onClick: () -> Unit): Button = Button(activity).apply {
        this.text = text
        isAllCaps = false
        setBackgroundResource(R.drawable.bg_send_btn)
        setTextColor(android.graphics.Color.WHITE)
        textSize = 14f
        minWidth = 0
        minHeight = 0
        gravity = android.view.Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(44),
        )
        setOnClickListener { onClick() }
    }

    private fun labeledEdit(label: String, value: String): EditText = EditText(activity).apply {
        hint = label
        setText(value)
        setTextColor(ContextCompat.getColor(activity, R.color.onSurface))
        setHintTextColor(ContextCompat.getColor(activity, R.color.textSecondary))
        // V6: 输入框圆角 20dp colorChip 底(复用 bg_send_input 同款, 语义独立文件 bg_setting_input)
        setBackgroundResource(R.drawable.bg_setting_input)
        textSize = 14f
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            // G6: 标签已由 connectionRow 渲染在输入框上方, 输入框只需 4dp 上间距
            setMargins(0, dp(4), 0, 0)
        }
    }

    // ---- G6 设置页行形态 helper ----

    /** 30dp 圆角图标盒 + 18dp 单色矢量(U6)。图标色由 tint 决定,故素材必须是单色矢量。 */
    private fun iconBox(@DrawableRes icon: Int, tintRes: Int = R.color.textSecondary): View =
        LinearLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(12) }
            gravity = android.view.Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                // 沿用现有 iconBox 的底色 token(仓库里**没有** surfaceVariant 这个色)
                setColor(ContextCompat.getColor(activity, R.color.colorSoftbg))
            }
            addView(ImageView(activity).apply {
                setImageResource(icon)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(activity, tintRes),
                )
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            })
        }

    private fun rowTitle(t: String): TextView = TextView(activity).apply {
        text = t
        textSize = 14f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(ContextCompat.getColor(activity, R.color.onSurface))
    }

    private fun rowSubtitle(t: String): TextView = TextView(activity).apply {
        text = t
        textSize = 12f
        setTextColor(ContextCompat.getColor(activity, R.color.textSecondary))
        setPadding(0, dp(2), 0, 0)
    }

    /** 连接组行: [图标盒] + [标签行(标题 + 右侧灰字说明) + 输入框]。U3:说明占用标签行右侧空白,不新增行高。 */
    private fun connectionRow(field: ConnectionField, edit: EditText): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(iconBox(field.icon))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(rowTitle(field.label))
                    addView(TextView(activity).apply {
                        text = field.desc
                        textSize = 12f   // spec §3 U3 明写 12sp
                        setTextColor(ContextCompat.getColor(activity, R.color.textSecondary))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = android.view.Gravity.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { marginStart = dp(8) }
                    })
                })
                addView(edit)
            })
        }

    /**
     * G6 通知开关行: [ic_ms_notifications] + [消息通知 / 高优先级 · 响铃/震动] + SwitchCompat。
     * 开关为**应用内偏好**(只抑制消息通知发射), on 态用 colorGreen 对齐设计稿 `.sw.on{background:var(--green)}`。
     */
    private fun notificationToggleRow(): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(iconBox(R.drawable.ic_ms_notifications))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(rowTitle("消息通知"))
                addView(rowSubtitle("高优先级 · 响铃/震动"))
            })
            addView(androidx.appcompat.widget.SwitchCompat(activity).apply {
                id = R.id.notifySwitch          // 供 Espresso 交互测试定位
                isChecked = configStore.loadNotifyEnabled()
                // 用 tint 而非自定义 track/thumb drawable: 自绘 drawable 与 SwitchCompat 的 thumb 偏移/
                // 尺寸计算不兼容(实测 thumb 被裁切)。tint 保留平台标准尺寸, 同时把 on 态染成 colorGreen
                // (设计稿 .sw.on{background:var(--green)}; 默认走 colorAccent 会是主题蓝, 明显不符)。
                val green = ContextCompat.getColor(activity, R.color.colorGreen)
                val chip = ContextCompat.getColor(activity, R.color.colorChip)
                trackTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(green, chip),
                )
                thumbTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(activity, android.R.color.white)
                )
                setOnCheckedChangeListener { _, checked -> configStore.saveNotifyEnabled(checked) }
            })
        }

/**
     * 开机自动连接开关(BootReceiver 收到 BOOT_COMPLETED 后是否拉起前台服务)。
     * 只写 autoConnect 这一偏好键:不碰 broker/http/token(未配置连接时也能安全开关)。
     */
    private fun autoConnectToggleRow(): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(iconBox(R.drawable.ic_ms_rocket_launch))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(rowTitle("开机自动连接"))
                addView(rowSubtitle("手机重启后自动恢复连接(需允许自启动,见上一行引导)"))
            })
            addView(androidx.appcompat.widget.SwitchCompat(activity).apply {
                id = R.id.autoConnectSwitch
                isChecked = configStore.loadAutoConnect()
                val green = ContextCompat.getColor(activity, R.color.colorGreen)
                val chip = ContextCompat.getColor(activity, R.color.colorChip)
                trackTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(green, chip),
                )
                thumbTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(activity, android.R.color.white)
                )
                setOnCheckedChangeListener { _, checked ->
                    configStore.saveAutoConnect(checked)
                    Toast.makeText(
                        activity,
                        if (checked) "已开启:重启手机后自动连接" else "已关闭:重启手机后不自动连接",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            })
        }

        /** 行式次级入口(主题色文字 + chevron), 替代过重的主按钮。 */
    private fun actionRow(title: String, subtitle: String?, onClick: () -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { onClick() }
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(activity).apply {
                    text = title
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(activity, R.color.colorPrimary))
                })
                subtitle?.let { addView(rowSubtitle(it)) }
            })
            addView(TextView(activity).apply {
                text = "›"
                textSize = 16f
                setTextColor(ContextCompat.getColor(activity, R.color.textSecondary))
            })
        }

    /** 设置页「主题」分段:切换即 setTheme + saveTheme + themeController.apply。
     *  apply 若触发 Activity 重建(模式与上次不同),设置页随重建关闭,偏好已持久化。 */
    private fun onThemeSelected(mode: ThemeMode) {
        viewModelProvider().setTheme(mode)
        configStore.saveTheme(mode.name.lowercase())
        refresh()
        themeController.apply(mode)
        Toast.makeText(activity, "主题:${mode.name.lowercase()}", Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
}
