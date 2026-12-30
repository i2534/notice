package com.notice.android.service.reminder

import com.notice.android.data.Priority

/**
 * 重要消息再提醒的参数(spec §3.6)。
 *
 * - 免打扰**没有**独立的 enabled 字段:`quietStartMin < 0 || quietEndMin < 0` 即"未启用"
 *   (spec §3.3 的 -1 约定,**唯一事实来源**);
 * - `maxReminders = 0` 表示**不限次数** —— 所有 SQL 与判定都必须按这个编码写,
 *   直接写 `remindCount < maxReminders` 会让"不限"静默变成"永不提醒"。
 */
data class ReminderConfig(
    val enabled: Boolean,
    val priorityThreshold: Priority,
    val firstDelayMs: Long,
    val repeatIntervalMs: Long,
    val maxReminders: Int,
    val quietStartMin: Int,
    val quietEndMin: Int,
) {
    companion object {
        /** 默认值(spec §3.6):开 / 门槛「重要」/ 15 分钟 / 30 分钟 / 3 次 / 免打扰关。 */
        fun defaults(): ReminderConfig = ReminderConfig(
            enabled = true,
            priorityThreshold = Priority.IMPORTANT,
            firstDelayMs = 15 * 60_000L,
            repeatIntervalMs = 30 * 60_000L,
            maxReminders = 3,
            quietStartMin = -1,
            quietEndMin = -1,
        )
    }
}
