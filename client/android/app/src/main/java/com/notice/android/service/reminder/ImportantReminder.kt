package com.notice.android.service.reminder

import com.notice.android.data.NoticeMessageEntity
import com.notice.android.data.Priority
import com.notice.android.data.meetsReminderThreshold

/** 单条消息的提醒判定输入(纯数据 ⇒ 可表驱动测试)。 */
data class ReminderState(
    val priority: Priority?,
    val isRead: Boolean,
    val isOutgoing: Boolean,
    val firstUnreadAtMs: Long,
    val remindCount: Int,
    val lastRemindAtMs: Long,
)

/**
 * 判定结果。
 *
 * [NONE] = 不提醒(**理由由调用方打点**,spec §3.4);[FIRST]/[REPEAT] 决定打点里的 `first:`/`repeat:` 计数。
 */
enum class ReminderAction { NONE, FIRST, REPEAT }

/**
 * 是否处于免打扰时段(纯函数:按**传入**时区偏移算,不读系统时区 ⇒ 可测)。
 *
 * - `quietStartMin < 0 || quietEndMin < 0` ⇒ 未启用(spec §3.3 的 -1 约定,唯一事实来源);
 * - `start == end` ⇒ 空区间,同样视为未启用;
 * - 支持**跨零点**(如 `22:00–08:00`);
 * - 越界分钟数(存坏了)按未启用处理,不抛。
 */
fun isQuiet(nowMs: Long, cfg: ReminderConfig, tzOffsetMin: Int): Boolean {
    val start = cfg.quietStartMin
    val end = cfg.quietEndMin
    if (start < 0 || end < 0 || start == end) return false
    if (start !in 0 until MINUTES_PER_DAY || end !in 0 until MINUTES_PER_DAY) return false
    val minuteOfDay = (((nowMs / 60_000L + tzOffsetMin) % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY
    val m = minuteOfDay.toInt()
    return if (start < end) m >= start && m < end else m >= start || m < end
}

/**
 * 判定顺序(spec §3.3,**严格按此顺序** —— T9 的 `skip=` 理由依赖它):
 * 开关 → 门槛/无档位 → 已读/本机发出 → 无起点(迁移老行) → 时钟回拨 → 次数用尽 → 未到点 → 免打扰。
 *
 * `maxReminders = 0` 表示**不限次数**(不能写成 `remindCount >= maxReminders`,那会让"不限"静默变"永不提醒")。
 * 免打扰命中时只返回 [ReminderAction.NONE] —— **不递增计数**(由调用方保证,spec §3.3)。
 */
fun shouldRemind(state: ReminderState, nowMs: Long, cfg: ReminderConfig, tzOffsetMin: Int): ReminderAction {
    if (!cfg.enabled) return ReminderAction.NONE
    if (!meetsReminderThreshold(state.priority, cfg.priorityThreshold)) return ReminderAction.NONE
    if (state.isRead || state.isOutgoing) return ReminderAction.NONE
    if (state.firstUnreadAtMs <= 0L) return ReminderAction.NONE
    if (nowMs < state.firstUnreadAtMs) return ReminderAction.NONE
    if (cfg.maxReminders > 0 && state.remindCount >= cfg.maxReminders) return ReminderAction.NONE
    val due = if (state.remindCount == 0) {
        nowMs - state.firstUnreadAtMs >= cfg.firstDelayMs
    } else {
        nowMs - state.lastRemindAtMs >= cfg.repeatIntervalMs
    }
    if (!due) return ReminderAction.NONE
    if (isQuiet(nowMs, cfg, tzOffsetMin)) return ReminderAction.NONE
    return if (state.remindCount == 0) ReminderAction.FIRST else ReminderAction.REPEAT
}

/** 实体 → 判定输入:存库的档位按枚举名反解(为空/契约外 ⇒ null ⇒ 永不提醒)。 */
internal fun NoticeMessageEntity.toReminderState(): ReminderState = ReminderState(
    priority = priority?.let { raw -> Priority.values().firstOrNull { it.name.equals(raw, ignoreCase = true) } },
    isRead = isRead,
    isOutgoing = isOutgoing,
    firstUnreadAtMs = firstUnreadAtMs,
    remindCount = remindCount,
    lastRemindAtMs = lastRemindAtMs,
)

private const val MINUTES_PER_DAY = 1_440
