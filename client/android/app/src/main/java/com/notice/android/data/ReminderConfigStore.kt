package com.notice.android.data

import android.content.Context
import android.content.SharedPreferences
import com.notice.android.service.reminder.ReminderConfig

/**
 * 提醒参数的持久化(prefs `notice_reminder_cfg`,非敏感)。
 *
 * 为什么不塞进 [NoticeConfigStore]:那是**连接配置**(含加密 token),职责不同。
 *
 * ⚠️ AOSP `SharedPreferences.getXxx` 遇类型不符会**抛 ClassCastException**(不是返回默认值),
 * 故每个读都先 `contains` 再 `runCatching`(与 [PrefsFreezeStats] 同一策略):
 * **损坏一律回落默认,绝不抛** —— 提醒参数坏掉不该让 App 起不来。
 */
class ReminderConfigStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): ReminderConfig {
        val d = ReminderConfig.defaults()
        return ReminderConfig(
            enabled = read(KEY_ENABLED, d.enabled) { getBoolean(KEY_ENABLED, d.enabled) },
            priorityThreshold = read(KEY_THRESHOLD, d.priorityThreshold) {
                Priority.values().firstOrNull { it.name.equals(getString(KEY_THRESHOLD, null), ignoreCase = true) }
                    ?: d.priorityThreshold
            },
            firstDelayMs = read(KEY_FIRST_DELAY, d.firstDelayMs) { getLong(KEY_FIRST_DELAY, d.firstDelayMs) },
            repeatIntervalMs = read(KEY_REPEAT, d.repeatIntervalMs) { getLong(KEY_REPEAT, d.repeatIntervalMs) },
            maxReminders = read(KEY_MAX, d.maxReminders) { getInt(KEY_MAX, d.maxReminders) },
            quietStartMin = read(KEY_QUIET_START, d.quietStartMin) { getInt(KEY_QUIET_START, d.quietStartMin) },
            quietEndMin = read(KEY_QUIET_END, d.quietEndMin) { getInt(KEY_QUIET_END, d.quietEndMin) },
        )
    }

    fun save(c: ReminderConfig) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, c.enabled)
            .putString(KEY_THRESHOLD, c.priorityThreshold.name)
            .putLong(KEY_FIRST_DELAY, c.firstDelayMs)
            .putLong(KEY_REPEAT, c.repeatIntervalMs)
            .putInt(KEY_MAX, c.maxReminders)
            .putInt(KEY_QUIET_START, c.quietStartMin)
            .putInt(KEY_QUIET_END, c.quietEndMin)
            .apply()
    }

    /** 键不存在 ⇒ 用默认值;键存在但类型/取值非法(抛异常或解析不出)⇒ 同样回落默认值。 */
    private inline fun <T> read(key: String, fallback: T, block: SharedPreferences.() -> T): T {
        if (!prefs.contains(key)) return fallback
        return runCatching { prefs.block() }.getOrDefault(fallback)
    }

    private companion object {
        const val PREFS = "notice_reminder_cfg"
        const val KEY_ENABLED = "enabled"
        const val KEY_THRESHOLD = "threshold"
        const val KEY_FIRST_DELAY = "first_delay_ms"
        const val KEY_REPEAT = "repeat_ms"
        const val KEY_MAX = "max_reminders"
        const val KEY_QUIET_START = "quiet_start_min"
        const val KEY_QUIET_END = "quiet_end_min"
    }
}
