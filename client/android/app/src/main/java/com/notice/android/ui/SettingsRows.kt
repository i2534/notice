package com.notice.android.ui

import com.notice.android.BuildConfig
import com.notice.android.R
import com.notice.android.data.Priority
import com.notice.android.service.reminder.ReminderConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 分段控件的**显式分派键**(U2):不再用 when (row.title) 按标题字符串分派。 */
/** 分段控件的**显式分派键**(U2):不再用 when (row.title) 按标题字符串分派。 */
enum class SegmentAction {
    ORGANIZE,
    THEME,
    // Task 12:6 个提醒参数键。不要依赖 when 的穷尽性 —— Kotlin 对 NON_EXHAUSTIVE_WHEN_STATEMENT
    // 只给 warning,漏分支会「点了没反应」(故有逐 action 的守卫用例)。
    REMINDER_ENABLED,
    REMINDER_THRESHOLD,
    REMINDER_FIRST_DELAY,
    REMINDER_REPEAT,
    REMINDER_MAX,
    QUIET_HOURS,
}

/**
 * MIUI / HyperOS 直连跳转的解析结果(G3)。
 *
 * 纯数据(不含 Intent/Context),便于单测用 ShadowPackageManager 断言**目标组件**:
 * 组件可解析 ⇒ [Component](直连);换 ROM / 机型不存在 ⇒ [AppDetails](回落系统应用详情页)。
 */
sealed class MiuiNavTarget {
    data class Component(val pkg: String, val cls: String) : MiuiNavTarget()

    object AppDetails : MiuiNavTarget()
}

/** 设置页行模型的纯函数构建 —— 与 Activity 解耦, 便于单测(U2)。 */
object SettingsRows {

    // ---- G3:MIUI 直连组件(本机用 cmd package resolve-activity 复核可解析) ----

    /** MIUI 安全中心包名。 */
    const val MIUI_PKG = "com.miui.securitycenter"

    /** 自启管理页(spec §5.3 第 4 条,本机已确认存在)。 */
    const val MIUI_AUTOSTART_ACTIVITY = "com.miui.permcenter.autostart.AutoStartManagementActivity"

    /**
     * 省电策略页(spec §5.3 第 4 条)。
     * 注意:com.miui.powercenter **不是一个已安装的包** —— 该 Activity 属于 [MIUI_PKG]。
     */
    const val MIUI_POWER_ACTIVITY = "com.miui.powercenter.PowerMainActivity"

    /**
     * 解析 MIUI 直连目标:可解析则直连,否则回落应用详情页。
     *
     * [canResolve] 由调用方注入(PackageManager.resolveActivity),保持本函数纯、可单测;
     * **不得**在解析失败时仍硬跳(换 ROM 会抛 ActivityNotFoundException)。
     */
    fun miuiTarget(
        pkg: String,
        cls: String,
        canResolve: (String, String) -> Boolean,
    ): MiuiNavTarget = if (canResolve(pkg, cls)) MiuiNavTarget.Component(pkg, cls) else MiuiNavTarget.AppDetails

    // ---- G3:系统白名单自检(只读键) ----

    /** perf_proc_protect_list:实测**无效**(已写入仍被冻,spec §3 第 5 项)。 */
    const val KEY_PERF_PROC_PROTECT_LIST = "perf_proc_protect_list"

    /** 三个 power/cloud 键:实测**不可判**(A/B 拿不到基线,spec §3 第 6 项 / §7)。 */
    const val KEY_POWER_PROC_WHITE_LIST = "power_proc_white_list"
    const val KEY_POWER_ALARM_WHITE_LIST = "power_alarm_white_list"
    const val KEY_CLOUD_MEMORY_FREEZE_WHITELIST = "cloud_memory_freeze_whitelist"

    /** 自检读取的系统键(只读;读不需权限 —— manifest 无 WRITE_SETTINGS)。 */
    val WHITELIST_KEYS: List<String> = listOf(
        KEY_PERF_PROC_PROTECT_LIST,
        KEY_POWER_PROC_WHITE_LIST,
        KEY_POWER_ALARM_WHITE_LIST,
        KEY_CLOUD_MEMORY_FREEZE_WHITELIST,
    )

    /** 该项的**实测**状态(其余键一律"未测",不得推断)。 */
    fun whitelistProbeStatus(key: String): String = when (key) {
        KEY_PERF_PROC_PROTECT_LIST -> "实测无效"
        KEY_POWER_PROC_WHITE_LIST, KEY_POWER_ALARM_WHITE_LIST, KEY_CLOUD_MEMORY_FREEZE_WHITELIST -> "不可判"
        else -> "未测"
    }

    /**
     * 「系统白名单」自检文案:每键只展示 **是否读到 / 原值 / 实测状态**。
     *
     * **禁止**任何「已加入 ⇒ 不会冻结」的推断措辞(perf_proc_protect_list 实测无效),
     * 故文案显式声明"不代表免冻"。
     */
    fun whitelistSelfCheckText(values: Map<String, String?>): String {
        val sb = StringBuilder("系统白名单自检(只读;状态为本机实测,不代表免冻)")
        values.forEach { (key, raw) ->
            sb.append("\n")
                .append(key)
                .append('[').append(whitelistProbeStatus(key)).append("]: ")
                .append(if (raw == null) "未读到" else "原值 " + raw.ifEmpty { "(空)" })
        }
        return sb.toString()
    }

    // ---- G3:「后台运行状态」行(spec §5.3 逐字口径) ----

    /**
     * 后台冻结状态行。**时长取 FreezeStats.lastGapMs,时刻取 FreezeStats.lastResumeAtMs**
     * —— 不写成「X 分钟前」。
     *
     * 无记录(0)时对应段退化为 -,格式与有数据时保持一致。
     */
    fun freezeStatusText(
        suspendCount24h: Int,
        lastGapMs: Long,
        lastResumeAtMs: Long,
        lastInsertedCount: Int,
    ): String {
        val gap = if (lastGapMs > 0L) {
            val minutes = lastGapMs / 60_000L
            val at = if (lastResumeAtMs > 0L) {
                SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(lastResumeAtMs))
            } else {
                "-"
            }
            "$minutes 分钟($at)"
        } else {
            "-"
        }
        return "后台冻结:近 24h $suspendCount24h 次 · 上次挂起 $gap · 上次补回 $lastInsertedCount 条"
    }

    /** 显示分组。**不带副标题**:副标题与右侧分段选项逐字重复(U2 裁定)。 */
    fun displayRows(organize: Organize, theme: ThemeMode): List<SettingsRow> = listOf(
        SettingsRow.Segment(
            title = "消息组织方式",
            options = listOf("会话列表", "单列表"),
            selectedIndex = organize.ordinal,
            icon = R.drawable.ic_ms_view_list,
            action = SegmentAction.ORGANIZE,
        ),
        SettingsRow.Segment(
            title = "主题",
            options = listOf("浅色", "深色", "跟随系统"),
            selectedIndex = theme.ordinal,
            icon = R.drawable.ic_ms_palette,
            action = SegmentAction.THEME,
        ),
    )

    /**
     * 设备分组(顺序:状态 → 自检 → 各项引导 → 存储 → 清空 → 日志)。
     *
     * G3 文案修订(spec §5.3 第 3 条):所有副标题都按**本机实测**写,未做的一律标"未实测";
     * 不得出现「已加入 ⇒ 不会冻结」这类承诺。
     */
    fun deviceRows(
        messageCount: Int,
        freezeStatus: String,
        whitelistStatus: String,
        onAppDetails: () -> Unit,
        onBattery: () -> Unit,
        onPowerSettings: () -> Unit,
        onClearAll: () -> Unit,
        onLogs: () -> Unit,
    ): List<SettingsRow> = listOf(
        SettingsRow.Info(freezeStatus),
        SettingsRow.Info(whitelistStatus),
        SettingsRow.Action(
            "自启 / 后台运行引导",
            "未授权时实测开机 6 分钟无进程;兜底 job 能否拉起未验证",
            onAppDetails,
            icon = R.drawable.ic_ms_bolt,
        ),
        SettingsRow.Action(
            "忽略电池优化",
            "已加入仍实测被冻结(HyperOS 3);不承诺免冻",
            onBattery,
            icon = R.drawable.ic_ms_battery_full,
        ),
        SettingsRow.Action(
            "省电策略 → 无限制",
            "实测未阻止冻结(HyperOS 3)",
            onPowerSettings,
            icon = R.drawable.ic_ms_rocket_launch,
        ),
        SettingsRow.Info("最近任务加锁:未实测(社区称有效,本机未验证)"),
        SettingsRow.Info("本地存储:当前 " + messageCount + " 条 / 上限 500 条(Room 自动清理最旧)"),
        SettingsRow.Action("清空全部消息", "删除本地全部消息记录,删除后不会再从服务端补回", onClearAll, icon = R.drawable.ic_ms_delete),
        SettingsRow.Action("运行日志", "查看/按日期筛选/复制/分享最近日志(已脱敏,不含 token 明文)", onLogs, icon = R.drawable.ic_ms_description),
    )

    /** 项目仓库地址(设置页「关于」分组与「关于」详情页共用)。 */
    const val REPO_URL = "https://github.com/i2534/notice"

    /** 关于分组(spec §3 U4):版本行 + 项目仓库 / 开源许可 / 第三方组件三个行式入口。
     *  组标题由 SettingsRow.Header 承担(设置页里该组不再叠 sectionTitle,避免「关于」出现两次)。 */
    fun aboutRows(
        version: String,
        onRepo: () -> Unit,
        onLicense: () -> Unit,
        onThirdParty: () -> Unit,
    ): List<SettingsRow> = listOf(
        SettingsRow.Header("关于"),
        SettingsRow.Info("知了 " + version + "(versionCode " + BuildConfig.VERSION_CODE + ")"),
        SettingsRow.Action("项目仓库", REPO_URL, onRepo, icon = R.drawable.ic_ms_public),
        SettingsRow.Action("开源许可", "MIT License 全文", onLicense, icon = R.drawable.ic_ms_description),
        SettingsRow.Action("第三方组件", "构建期生成的依赖与许可清单", onThirdParty, icon = R.drawable.ic_ms_view_list),
    )

    // ---------------- Task 12:重要消息再提醒(设置页) ----------------

    /** 提醒参数的可选项:索引 → 取值 的唯一映射表(界面只按下标取这里,不在别处写死)。 */
    object ReminderOptions {
        val FIRST_DELAY_MIN = listOf(5, 15, 30, 60)
        val REPEAT_MIN = listOf(15, 30, 60, 120)

        /** 0 = 不限次数(内部编码,展示成「不限」)。 */
        val MAX_REMINDERS = listOf(1, 3, 5, 0)

        /** 免打扰预设:关(-1)/ 22:00-08:00;下标 == QUIET_CUSTOM_INDEX 由界面弹时间选择器。 */
        val QUIET_PRESETS = listOf(-1 to -1, 22 * 60 to 8 * 60)
        const val QUIET_CUSTOM_INDEX = 2

        val PRIORITY_LABELS = listOf("常规", "重要", "加急")
    }

    /**
     * 提醒分组的行(1 行说明 + 6 个分段)。
     *
     * 文案沿用本文件既有做法(硬编码中文):SettingsRows 是**无 Context 的纯函数对象**,
     * displayRows/deviceRows 同样硬编码;走 strings.xml 的只有**通知**文案(spec §3.6)。
     */
    fun reminderRows(cfg: ReminderConfig): List<SettingsRow> = listOf(
        SettingsRow.Info("支持集合:normal / important / urgent(含中文别名 常规/重要/加急);契约外的值不提醒"),
        SettingsRow.Segment(
            title = "重要消息提醒",
            options = listOf("开", "关"),
            selectedIndex = if (cfg.enabled) 0 else 1,
            icon = R.drawable.ic_ms_bolt,
            subtitle = "长时间未读时再响一次(可单独静音)",
            action = SegmentAction.REMINDER_ENABLED,
        ),
        SettingsRow.Segment(
            title = "提醒门槛",
            options = ReminderOptions.PRIORITY_LABELS,
            selectedIndex = cfg.priorityThreshold.ordinal,
            action = SegmentAction.REMINDER_THRESHOLD,
        ),
        SettingsRow.Segment(
            title = "首次提醒延迟",
            options = ReminderOptions.FIRST_DELAY_MIN.map { it.toString() + " 分钟" },
            selectedIndex = ReminderOptions.FIRST_DELAY_MIN.indexOfFirst { it * 60_000L == cfg.firstDelayMs }.coerceAtLeast(0),
            action = SegmentAction.REMINDER_FIRST_DELAY,
        ),
        SettingsRow.Segment(
            title = "重复间隔",
            options = ReminderOptions.REPEAT_MIN.map { it.toString() + " 分钟" },
            selectedIndex = ReminderOptions.REPEAT_MIN.indexOfFirst { it * 60_000L == cfg.repeatIntervalMs }.coerceAtLeast(0),
            action = SegmentAction.REMINDER_REPEAT,
        ),
        SettingsRow.Segment(
            title = "最多提醒次数",
            options = ReminderOptions.MAX_REMINDERS.map { if (it == 0) "不限" else it.toString() + " 次" },
            selectedIndex = ReminderOptions.MAX_REMINDERS.indexOf(cfg.maxReminders).coerceAtLeast(0),
            action = SegmentAction.REMINDER_MAX,
        ),
        SettingsRow.Segment(
            title = "免打扰时段",
            options = listOf("关", "22:00-08:00", "自定义"),
            selectedIndex = when {
                cfg.quietStartMin < 0 || cfg.quietEndMin < 0 -> 0
                cfg.quietStartMin == ReminderOptions.QUIET_PRESETS[1].first &&
                    cfg.quietEndMin == ReminderOptions.QUIET_PRESETS[1].second -> 1
                else -> ReminderOptions.QUIET_CUSTOM_INDEX
            },
            action = SegmentAction.QUIET_HOURS,
        ),
    )

    /**
     * 分段选择 → 新配置(**纯函数**;免打扰「自定义」由界面另走时间选择器,不经这里)。
     *
     * 越界下标按「不改」处理,不抛:设置页任何一次点击都不该让 App 崩。
     */
    fun applyReminderSegment(cfg: ReminderConfig, action: SegmentAction, index: Int): ReminderConfig = when (action) {
        SegmentAction.REMINDER_ENABLED -> when (index) {
            0 -> cfg.copy(enabled = true)
            1 -> cfg.copy(enabled = false)
            else -> cfg
        }

        SegmentAction.REMINDER_THRESHOLD ->
            Priority.values().getOrNull(index)?.let { cfg.copy(priorityThreshold = it) } ?: cfg

        SegmentAction.REMINDER_FIRST_DELAY ->
            ReminderOptions.FIRST_DELAY_MIN.getOrNull(index)?.let { cfg.copy(firstDelayMs = it * 60_000L) } ?: cfg

        SegmentAction.REMINDER_REPEAT ->
            ReminderOptions.REPEAT_MIN.getOrNull(index)?.let { cfg.copy(repeatIntervalMs = it * 60_000L) } ?: cfg

        SegmentAction.REMINDER_MAX ->
            ReminderOptions.MAX_REMINDERS.getOrNull(index)?.let { cfg.copy(maxReminders = it) } ?: cfg

        SegmentAction.QUIET_HOURS -> {
            // 自定义(下标 2)由界面另走时间选择器;这里只处理两个预设。
            val preset = ReminderOptions.QUIET_PRESETS.getOrNull(index)
            if (preset == null) cfg else cfg.copy(quietStartMin = preset.first, quietEndMin = preset.second)
        }

        else -> cfg
    }

}
